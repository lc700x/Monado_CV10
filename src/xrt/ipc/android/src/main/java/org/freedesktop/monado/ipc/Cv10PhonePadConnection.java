// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.ipc;

import android.content.Context;
import android.content.Intent;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.util.Log;
import java.util.function.BooleanSupplier;
import org.freedesktop.monado.auxiliary.Cv10ControllerActions;
import org.freedesktop.monado.auxiliary.Cv10ControllerRoles;
import org.freedesktop.monado.auxiliary.Cv10PhonePadHost;
import org.freedesktop.monado.auxiliary.Cv10VrRecording;
import org.freedesktop.monado.auxiliary.MonadoView;

/** The capability belongs to one accepted XR connection. No exported touch receivers. */
final class Cv10PhonePadConnection extends ICv10PhonePad.Stub implements IBinder.DeathRecipient {
    private static final String TAG = "Cv10PhonePadConnection";
    private final int uid = Binder.getCallingUid(), pid = Binder.getCallingPid();
    private final IBinder life;
    private final Context context;
    private final Cv10PhonePadHost host;
    private final BooleanSupplier foreground;
    private final Cv10PhonePadOverlay overlay;
    private boolean closed, visible, suspended;
    private int portraitRotation, gameMode;
    private final boolean alvr;
    private final Cv10GamepadOutput output;

    Cv10PhonePadConnection(
            Context context, IBinder life, Cv10PhonePadHost host, BooleanSupplier foreground)
            throws RemoteException {
        this.life = life;
        this.context = context;
        this.output = new Cv10GamepadOutput(context, this);
        String[] packages = context.getPackageManager().getPackagesForUid(uid);
        this.alvr =
                packages != null
                        && java.util.Arrays.asList(packages).contains("alvr.client.stable");
        this.host = host;
        this.foreground = foreground;
        this.overlay =
                new Cv10PhonePadOverlay(
                        context,
                        host,
                        this,
                        this::hidePad,
                        this::setPadSuspended,
                        this::padSuspended,
                        this::capturePad);
        life.linkToDeath(this, 0);
    }

    private boolean allowed() {
        return !closed && Binder.getCallingUid() == uid && Binder.getCallingPid() == pid;
    }

    @Override
    public boolean activate(int rotation) {
        return activateForWindow(rotation, false) == DECOR;
    }

    @Override
    public synchronized int activateForWindow(int rotation, boolean preferOverlay) {
        Log.i(
                TAG,
                "activateForWindow rotation="
                        + rotation
                        + " preferOverlay="
                        + preferOverlay
                        + " available="
                        + Cv10ControllerRoles.phonePadAvailable(context)
                        + " suspended="
                        + suspended
                        + " visible="
                        + visible);
        if (!allowed() || !foreground.getAsBoolean()) return INACTIVE;
        if (!Cv10ControllerRoles.phonePadAvailable(context)) {
            // Phone assigned to neither hand (other controller mappings
            // exist): attach the pad surface in its dock-only form (bottom
            // volume/long-press row) so switching back stays reachable by
            // long-press. The sensor service stays off meanwhile.
            visible = true;
            portraitRotation = rotation;
            return overlay.show() ? OVERLAY : INACTIVE;
        }
        if (!suspended && !host.activate(this, rotation)) return INACTIVE;
        if (!visible && !suspended && gameMode != 0) output.submit(gameMode, alvr, new int[7]);
        visible = true;
        portraitRotation = rotation;
        if (preferOverlay && overlay.show()) return OVERLAY;
        return DECOR;
    }

    /** Long-press switch menu target: Cv10ControllerRoles.PHONE_OFF/LEFT/RIGHT. */
    @Override
    public synchronized void switchPhone(int hand) {
        if (closed) return;
        Cv10ControllerRoles.setPhoneHand(context, hand);
        boolean available = Cv10ControllerRoles.phonePadAvailable(context);
        if (available && !suspended) {
            if (host.activate(this, portraitRotation)) {
                host.buttons(this, 0);
                host.touch(this, false, 0, 0);
                if (gameMode != 0) output.submit(gameMode, alvr, new int[7]);
            }
        } else {
            host.buttons(this, 0);
            host.touch(this, false, 0, 0);
            output.release();
            host.release(this);
        }
    }

    @Override
    public synchronized void buttons(int buttons) {
        if (allowed()
                && visible
                && !suspended
                && gameMode == 0
                && Cv10ControllerRoles.phonePadAvailable(context))
            host.buttons(this, buttons & Cv10ControllerActions.WIRE_MASK);
    }

    @Override
    public synchronized void touch(boolean active, float x, float y) {
        if (allowed()
                && visible
                && !suspended
                && gameMode == 0
                && Cv10ControllerRoles.phonePadAvailable(context)
                && Float.isFinite(x)
                && Float.isFinite(y)) {
            host.touch(
                    this, active, Math.max(-1f, Math.min(x, 1f)), Math.max(-1f, Math.min(y, 1f)));
        }
    }

    @Override
    public synchronized void recenter() {
        if (allowed() && visible) host.recenter(this);
    }

    @Override
    public synchronized void swapHands() {
        if (allowed() && visible) Cv10ControllerRoles.swapHands(context);
    }

    @Override
    public synchronized int currentPhoneHand() {
        if (!allowed() || !visible) return Cv10ControllerRoles.PHONE_OFF;
        return Cv10ControllerRoles.phoneIsRight(context)
                ? Cv10ControllerRoles.PHONE_RIGHT
                : Cv10ControllerRoles.PHONE_LEFT;
    }

    @Override
    public synchronized void screenshot() {
        if (allowed()) capturePad();
    }

    private synchronized void capturePad() {
        if (!closed && visible && !suspended && foreground.getAsBoolean()) {
            MonadoView.captureCv10Screenshot(context);
        }
    }

    synchronized void toggleRecordingFromPad() {
        if (!closed && visible && !suspended && foreground.getAsBoolean()) {
            Cv10VrRecording.toggle(context, false);
        }
    }

    synchronized boolean hasPairedPc() {
        return Cv10GamepadOutput.paired(context);
    }

    synchronized int currentMode() {
        return gameMode;
    }

    @Override
    public synchronized boolean pairedPc() {
        return allowed() && hasPairedPc();
    }

    @Override
    public synchronized int gamepadMode() {
        return allowed() ? gameMode : 0;
    }

    @Override
    public synchronized void gamepad(int mode, int[] report) {
        if (allowed()) updateGamepad(mode, report);
    }

    synchronized void updateGamepad(int mode, int[] report) {
        if (closed
                || !visible
                || suspended
                || !Cv10ControllerRoles.phonePadAvailable(context)
                || !foreground.getAsBoolean()
                || mode < 0
                || mode > 2
                || report == null
                || report.length != 7
                || (mode == 2 && !hasPairedPc())) return;
        if (gameMode != mode) {
            output.release();
            host.buttons(this, 0);
            host.touch(this, false, 0, 0);
        }
        gameMode = mode;
        if (mode != 0) output.submit(mode, alvr, report);
    }

    @Override
    public synchronized int[] getLayout() {
        return allowed() && visible
                ? Cv10PhonePadLayout.read(context, Cv10ControllerRoles.phoneIsRight(context))
                        .toWire()
                : null;
    }

    @Override
    public synchronized void setVolume(float fraction) {
        if (allowed() && visible && Float.isFinite(fraction)) host.setVolume(this, fraction);
    }

    @Override
    public synchronized boolean setSuspended(boolean value) {
        return allowed() && setPadSuspended(value);
    }

    @Override
    public synchronized boolean isSuspended() {
        return allowed() && suspended;
    }

    private synchronized boolean padSuspended() {
        return suspended;
    }

    private synchronized boolean setPadSuspended(boolean value) {
        if (closed || !visible || !foreground.getAsBoolean()) return false;
        if (suspended == value) return true;
        if (value) {
            output.release();
            host.release(this);
        } else if (!host.activate(this, portraitRotation)) return false;
        suspended = value;
        if (!value && gameMode != 0) output.submit(gameMode, alvr, new int[7]);
        return true;
    }

    @Override
    public synchronized void hide() {
        if (allowed()) hidePad();
    }

    @Override
    public synchronized void close() {
        if (!allowed()) return;
        life.unlinkToDeath(this, 0);
        binderDied();
    }

    synchronized void exitAppFromPad() {
        if (closed || !visible) return;
        hidePad();
        Parcel data = Parcel.obtain();
        try {
            if (!life.transact(
                    Cv10PhonePadHost.EXIT_CURRENT_APP_TRANSACTION,
                    data,
                    null,
                    IBinder.FLAG_ONEWAY)) {
                returnToAndroidHome();
            }
        } catch (RemoteException | RuntimeException failure) {
            Log.w(TAG, "Could not close the client activity", failure);
            returnToAndroidHome();
        } finally {
            data.recycle();
        }
    }

    private void returnToAndroidHome() {
        Intent home =
                new Intent(Intent.ACTION_MAIN)
                        .addCategory(Intent.CATEGORY_HOME)
                        .addFlags(
                                Intent.FLAG_ACTIVITY_NEW_TASK
                                        | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        context.startActivity(home);
    }

    @Override
    public synchronized void binderDied() {
        closed = true;
        hidePad();
    }

    private synchronized void hidePad() {
        output.release();
        visible = false;
        overlay.hide();
        host.release(this);
    }
}
