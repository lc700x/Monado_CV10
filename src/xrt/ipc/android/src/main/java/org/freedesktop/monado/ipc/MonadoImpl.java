// Copyright 2020, Collabora, Ltd.
// SPDX-License-Identifier: BSL-1.0
/*!
 * @file
 * @brief  Implementation of the Monado AIDL server
 * @author Rylie Pavlik <rylie.pavlik@collabora.com>
 * @ingroup ipc_android
 */

package org.freedesktop.monado.ipc;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.ParcelFileDescriptor;
import android.os.Binder;
import android.os.IBinder;
import android.os.Handler;
import android.os.Looper;
import android.os.RemoteException;
import android.provider.Settings;
import android.util.Log;
import android.view.Surface;
import androidx.annotation.Keep;
import androidx.annotation.NonNull;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.LinkedHashMap;
import java.util.Map;
import org.freedesktop.monado.auxiliary.Cv10AudioRouting;
import org.freedesktop.monado.auxiliary.Cv10IpdSettings;
import org.freedesktop.monado.auxiliary.Cv10RenderSettings;
import org.freedesktop.monado.auxiliary.Cv10PhonePadHost;
import org.freedesktop.monado.auxiliary.Cv10VrRecording;
import org.freedesktop.monado.auxiliary.MonadoView;

/**
 * Java implementation of the IMonado IPC interface.
 *
 * <p>(This is the server-side code.)
 *
 * <p>All this does is delegate calls to native JNI implementations. The warning suppression is
 * because Android Studio tends to have a hard time finding the (very real) implementations of these
 * in service-lib.
 */
@Keep
public class MonadoImpl extends IMonado.Stub {

    private static final String TAG = "MonadoImpl";
    private static final int PRIMARY_SESSION_BUSY = -1;

    public static native void fillCv10CalibrationPreview(int[] offsets, ByteBuffer vertices);

    static {
        // Load the shared library with the native parts of this class
        // This is the service-lib target.
        System.loadLibrary(BuildConfig.SERVICE_LIB_NAME);
    }

    private final Context context;

    @Override
    public ParcelFileDescriptor getCv10ControllerModel() {
        return org.freedesktop.monado.auxiliary.Cv10ModelStore.openReadOnly(context);
    }

    private final Runnable onAccepted;
    private final Cv10PhonePadHost phonePadHost;
    private final Cv10AudioRouting audioRouting;
    private final Handler main = new Handler(Looper.getMainLooper());
    private record AudioClient(int uid, IBinder lifetime) {}
    private final Map<Integer, AudioClient> audioClients = new LinkedHashMap<>();
    private final Runnable audioPoll = this::pollAudioClients;
    private int audioUid = -1;
    private boolean closed;
    private final SharedPreferences cv10Optics;
    private final SharedPreferences.OnSharedPreferenceChangeListener cv10OpticsListener =
            (preferences, key) -> {
                if (key == null || Cv10IpdSettings.IPD_MM.equals(key)) {
                    nativeSetCv10IpdMm(Cv10IpdSettings.readOverride(preferences));
                }
                if (key == null
                        || Cv10RenderSettings.SUPERSAMPLING_EYE_SIZE.equals(key)
                        || Cv10RenderSettings.FPS_CAP.equals(key)) {
                    updateRenderSettings(preferences);
                }
            };

    public MonadoImpl(@NonNull Context context, Runnable onAccepted, Cv10PhonePadHost phonePadHost) {
        this.onAccepted = onAccepted;
        this.phonePadHost = phonePadHost;
        this.context = context.getApplicationContext();
        audioRouting = Cv10AudioRouting.get(this.context);
        cv10Optics = Cv10IpdSettings.preferences(this.context);
        cv10Optics.registerOnSharedPreferenceChangeListener(cv10OpticsListener);
        nativeSetCv10IpdMm(Cv10IpdSettings.readOverride(cv10Optics));
        updateRenderSettings(cv10Optics);
        // Resume runtime log recording if it was left on (e.g. to reproduce
        // a black screen on this system); no-op when the pref is off.
        org.freedesktop.monado.auxiliary.Cv10RuntimeLog.startIfEnabled(this.context);
        nativeStartServer(this.context);
    }

    private static void updateRenderSettings(SharedPreferences preferences) {
        nativeSetCv10RenderSettings(
                Cv10RenderSettings.readSupersamplingEyeSize(preferences),
                false,
                Cv10RenderSettings.readFpsCap(preferences));
    }

    @Override
    public void connect(@NonNull ParcelFileDescriptor parcelFileDescriptor) throws RemoteException {
        connectClient(parcelFileDescriptor, null);
    }

    private void connectClient(ParcelFileDescriptor parcelFileDescriptor, IBinder lifetime) {
        int fd = parcelFileDescriptor.getFd();
        Log.i(TAG, "connect: given fd " + fd);
        if (nativeAddClient(fd) != 0) {
            Log.e(TAG, "Failed to transfer client fd ownership!");
            try {
                parcelFileDescriptor.close();
            } catch (IOException e) {
                // do nothing, probably already closed.
            }

            // throw an exception so that client can gracefully fail
            throw new IllegalStateException("server not available");
        } else {
            Log.i(TAG, "connect: fd ownership transferred");
            onAccepted.run();
            int pid = Binder.getCallingPid(), uid = Binder.getCallingUid();
            main.post(() -> {
                if (closed) return;
                audioClients.put(pid, new AudioClient(uid, lifetime));
                main.removeCallbacks(audioPoll);
                pollAudioClients();
            });
            try {
                parcelFileDescriptor.close();
            } catch (IOException e) {
                Log.e(TAG, "connect: close FileDescriptor fail!");
            }
        }
    }

    @Override
    public ICv10PhonePad connectWithPhonePad(ParcelFileDescriptor fd, IBinder clientLife) throws RemoteException {
        connectClient(fd, clientLife);
        return connectPhonePad(clientLife);
    }

    @Override
    public ICv10PhonePad connectPhonePad(IBinder clientLife) throws RemoteException {
        // Even with the phone assigned to neither hand a connection is
        // returned: the overlay attaches in its closed form (buttons hidden)
        // so long-press can switch the phone back in. Host activation and
        // input forwarding are gated on phonePadAvailable() instead.
        // Standard OpenXR Loader clients manage their own activity lifecycle. Their
        // runtime is loaded in-process, so the IPC server cannot always identify
        // them as the focused legacy client; the per-process connection is scoped
        // to the caller and activate/hide follows that activity's resume/pause.
        return new Cv10PhonePadConnection(context, clientLife, phonePadHost, () -> true);
    }

    private static native boolean nativePrimarySession(int pid);
    private static native int nativeTryPrimarySessionPid();

    private void pollAudioClients() {
        audioClients.values().removeIf(client -> client.lifetime() != null && !client.lifetime().isBinderAlive());
        if (audioClients.isEmpty()) {
            updateAudioClient(-1);
            return;
        }
        // The compositor can need this looper to create its external presentation while IPC is busy.
        int pid = nativeTryPrimarySessionPid();
        if (pid != PRIMARY_SESSION_BUSY) {
            AudioClient primary = audioClients.get(pid);
            updateAudioClient(primary == null ? -1 : primary.uid());
        }
        main.postDelayed(audioPoll, 200);
    }

    private void updateAudioClient(int uid) {
        if (audioUid == uid) return;
        audioUid = uid;
        audioRouting.setSession(uid);
        Cv10VrRecording.activeClient(context, uid);
    }

    void clearAudioClients() {
        main.removeCallbacks(audioPoll);
        audioClients.clear();
        updateAudioClient(-1);
    }

    @Override
    public void passAppSurface(Surface surface) {
        Log.i(TAG, "passAppSurface");
        if (surface == null) {
            Log.e(TAG, "Received a null Surface from the client!");
            return;
        }
        nativeAppSurface(surface);
    }

    @Override
    public boolean canDrawOverOtherApps() {
        Log.i(TAG, "canDrawOverOtherApps");
        // The client supplies its own surface only if the runtime cannot create the display window.
        return MonadoView.canPresentOnCv10(context) || Settings.canDrawOverlays(context);
    }

    public void shutdown() {
        Log.i(TAG, "shutdown");
        closed = true;
        clearAudioClients();
        cv10Optics.unregisterOnSharedPreferenceChangeListener(cv10OpticsListener);
        nativeShutdownServer();
    }

    @SuppressWarnings("JavaJniMissingFunction")
    private static native void nativeSetCv10IpdMm(int ipdMm);

    @SuppressWarnings("JavaJniMissingFunction")
    private static native void nativeSetCv10RenderSettings(
            int renderEyeSize, boolean enhancedRenderMode, int fpsCap);

    /**
     * Native method that starts server.
     *
     * <p>This is essentially the entry point for the monado service on Android.
     *
     * <p>
     *
     * @param context Context object.
     */
    @SuppressWarnings("JavaJniMissingFunction")
    private native void nativeStartServer(@NonNull Context context);

    /**
     * Native handling of receiving a surface: should convert it to an ANativeWindow then do stuff
     * with it.
     *
     * <p>Ignore warnings that this function is missing: it is not, it is just in a different
     * module. See `src/xrt/targets/service-lib/service_target.cpp` for the implementation.
     *
     * @param surface The surface to pass to native code
     * @todo figure out a good way to have a client ID
     */
    @SuppressWarnings("JavaJniMissingFunction")
    private native void nativeAppSurface(@NonNull Surface surface);

    /**
     * Native handling of receiving an FD for a new client: the FD should be used to start up the
     * rest of the native IPC code on that socket.
     *
     * <p>Ignore warnings that this function is missing: it is not, it is just in a different
     * module. See `src/xrt/targets/service-lib/service_target.cpp` for the implementation.
     *
     * @param fd The incoming file descriptor: ownership is transferred to native code here.
     * @return 0 on success, anything else means the fd wasn't sent and ownership not transferred.
     * @todo figure out a good way to have a client ID
     */
    @SuppressWarnings("JavaJniMissingFunction")
    private native int nativeAddClient(int fd);

    /**
     * Native method that handles shutdown server.
     *
     * @return 0 on success; -1 means that server didn't start.
     */
    @SuppressWarnings("JavaJniMissingFunction")
    private native int nativeShutdownServer();
}
