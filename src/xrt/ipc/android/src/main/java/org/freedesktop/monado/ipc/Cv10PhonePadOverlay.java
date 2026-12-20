// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.ipc;

import android.content.Context;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.view.ContextThemeWrapper;
import android.view.Display;
import android.view.WindowManager;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import org.freedesktop.monado.auxiliary.Cv10ControllerRoles;
import org.freedesktop.monado.auxiliary.Cv10PhonePadHost;
import org.freedesktop.monado.auxiliary.Cv10VrRecording;

/** Gives NativeActivity clients a phone input window owned by the runtime. */
final class Cv10PhonePadOverlay {
    private static final String TAG = "Cv10PhonePadOverlay";
    private final Context context;
    private final Cv10PhonePadHost host;
    private final Cv10PhonePadConnection owner;
    private final Runnable dismiss;
    private final Predicate<Boolean> suspend;
    private final BooleanSupplier suspended;
    private final Runnable screenshot;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private WindowManager windowManager;
    private Cv10PhonePadView view;
    private Display display;
    private boolean wanted;
    private final Runnable refresh = this::refreshLayout;

    private Cv10PhonePadLayout currentLayout() {
        return Cv10PhonePadLayout.read(context, Cv10ControllerRoles.phoneIsRight(context));
    }

    private void refreshLayout() {
        if (!wanted) {
            if (view != null) remove();
            return;
        }
        if (view == null && display != null) attach(display);
        if (view != null) {
            view.setControlLayout(currentLayout());
            view.setPhoneAvailable(Cv10ControllerRoles.phonePadAvailable(context));
        }
        ui.postDelayed(refresh, 350);
    }

    Cv10PhonePadOverlay(
            Context context,
            Cv10PhonePadHost host,
            Cv10PhonePadConnection owner,
            Runnable dismiss,
            Predicate<Boolean> suspend,
            BooleanSupplier suspended,
            Runnable screenshot) {
        this.context = context;
        this.host = host;
        this.owner = owner;
        this.dismiss = dismiss;
        this.suspend = suspend;
        this.suspended = suspended;
        this.screenshot = screenshot;
    }

    boolean show() {
        if (Build.VERSION.SDK_INT < 30 || !Settings.canDrawOverlays(context)) return false;
        this.display =
                context.getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
        if (display == null) return false;
        wanted = true;
        ui.removeCallbacks(refresh);
        ui.post(refresh);
        return true;
    }

    void hide() {
        wanted = false;
        ui.post(
                () -> {
                    // A show() that arrived after this hide() (for example when the host
                    // activity regains focus after a transient orientation change) sets
                    // wanted back to true; in that case keep the overlay and its refresh
                    // loop alive instead of removing the freshly attached view.
                    if (wanted) return;
                    ui.removeCallbacks(refresh);
                    remove();
                });
    }

    private void attach(Display display) {
        if (view != null) return;
        int type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;
        try {
            Context windowContext =
                    context.createDisplayContext(display).createWindowContext(type, null);
            WindowManager manager = windowContext.getSystemService(WindowManager.class);
            Cv10PhonePadView panel =
                    new Cv10PhonePadView(
                            new ContextThemeWrapper(
                                    windowContext, android.R.style.Theme_Material_NoActionBar),
                            context,
                            currentLayout(),
                            new Cv10PhonePadView.Input() {
                                private int held;

                                @Override
                                public boolean paired() {
                                    return owner.hasPairedPc();
                                }

                                @Override
                                public void gamepad(int mode, int[] report) {
                                    owner.updateGamepad(mode, report);
                                }

                                @Override
                                public void button(int bit, boolean down) {
                                    held = down ? held | bit : held & ~bit;
                                    host.buttons(owner, held);
                                }

                                @Override
                                public void touch(boolean active, float x, float y, boolean edge) {
                                    host.touch(owner, active, x, y);
                                }

                                @Override
                                public void recenter() {
                                    host.recenter(owner);
                                }

                                @Override
                                public void swapHands() {
                                    Cv10ControllerRoles.swapHands(context);
                                    Log.i(
                                            TAG,
                                            "Phone controller hands swapped, phoneIsRight="
                                                    + Cv10ControllerRoles.phoneIsRight(context));
                                }

                                @Override
                                public boolean canSwitchPhone() {
                                    return true;
                                }

                                @Override
                                public void switchPhone(int hand) {
                                    owner.switchPhone(hand);
                                    if (view != null) {
                                        view.setPhoneAvailable(
                                                Cv10ControllerRoles.phonePadAvailable(context));
                                    }
                                }

                                @Override
                                public int currentPhoneHand() {
                                    if (!Cv10ControllerRoles.enabled(context)
                                            || !Cv10ControllerRoles.phonePadAvailable(context)) {
                                        return Cv10ControllerRoles.PHONE_OFF;
                                    }
                                    return Cv10ControllerRoles.phoneIsRight(context)
                                            ? Cv10ControllerRoles.PHONE_RIGHT
                                            : Cv10ControllerRoles.PHONE_LEFT;
                                }

                                @Override
                                public boolean canScreenOff() {
                                    return true;
                                }

                                @Override
                                public void setScreenOff(boolean off) {
                                    if (view == null || windowManager == null) return;
                                    ui.post(
                                            () -> {
                                                try {
                                                    WindowManager.LayoutParams lp =
                                                            (WindowManager.LayoutParams)
                                                                    view.getLayoutParams();
                                                    lp.screenBrightness =
                                                            off
                                                                    ? 0f
                                                                    : Cv10PhonePadBrightness
                                                                            .PAD_BRIGHTNESS;
                                                    windowManager.updateViewLayout(view, lp);
                                                } catch (RuntimeException e) {
                                                    Log.w(TAG, "Cannot set screen brightness", e);
                                                }
                                            });
                                }

                                @Override
                                public boolean canExitApp() {
                                    return true;
                                }

                                @Override
                                public void exitApp() {
                                    owner.exitAppFromPad();
                                }

                                @Override
                                public void screenshot() {
                                    screenshot.run();
                                }

                                @Override
                                public int recordingLabel() {
                                    return Cv10VrRecording.buttonEnabled()
                                            ? Cv10VrRecording.buttonLabel()
                                            : 0;
                                }

                                @Override
                                public void toggleRecording() {
                                    owner.toggleRecordingFromPad();
                                }

                                @Override
                                public void volume(float fraction) {
                                    host.setVolume(owner, fraction);
                                }

                                @Override
                                public void suspend(boolean value) {
                                    if (view != null && suspend.test(value)) {
                                        held = 0;
                                        view.setSuspended(value);
                                    }
                                }
                            });
            WindowManager.LayoutParams layout =
                    new WindowManager.LayoutParams(
                            WindowManager.LayoutParams.MATCH_PARENT,
                            WindowManager.LayoutParams.MATCH_PARENT,
                            type,
                            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                                    | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                                    | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                                    | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                            PixelFormat.OPAQUE);
            layout.setTitle("Monado CV10 phone controller");
            layout.screenBrightness = Cv10PhonePadBrightness.PAD_BRIGHTNESS;
            manager.addView(panel, layout);
            windowManager = manager;
            view = panel;
            panel.restoreMode(owner.currentMode());
            panel.setPhoneAvailable(Cv10ControllerRoles.phonePadAvailable(context));
            panel.setSuspended(suspended.getAsBoolean());
            ui.postDelayed(refresh, 350);
            Log.i(TAG, "Controller added to the phone display");
        } catch (IllegalStateException
                | IllegalArgumentException
                | SecurityException
                | WindowManager.BadTokenException
                | WindowManager.InvalidDisplayException e) {
            Log.w(TAG, "Could not show the phone controller", e);
            dismiss.run();
        }
    }

    private void remove() {
        if (view == null) return;
        windowManager.removeViewImmediate(view);
        view = null;
        windowManager = null;
    }
}
