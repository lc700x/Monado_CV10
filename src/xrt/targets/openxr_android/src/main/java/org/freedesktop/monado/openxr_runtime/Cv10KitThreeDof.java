// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import java.io.File;
import java.io.IOException;

/** Official Huawei libctrl3dof.so 3DoF AHRS module extracted from the SDK APK. */
final class Cv10KitThreeDof implements AutoCloseable {
    private long session;
    private long leftTime, rightTime;

    Cv10KitThreeDof(File library, byte[] config) throws IOException {
        if (!library.isFile()) throw new IOException("libctrl3dof.so is missing.");
        if (config == null || config.length != Cv10KitHandParameters.THREE_DOF_SIZE) {
            throw new IOException("Invalid 3DoF configuration.");
        }
        try {
            System.loadLibrary("cv10-kit-slam");
            session = nativeOpen(library.getAbsolutePath(), config);
        } catch (UnsatisfiedLinkError failure) {
            throw new IOException(failure.getMessage(), failure);
        }
        if (session == 0) throw new IOException("Could not open the official 3DoF module.");
    }

    int push(Cv10KitReport.Hand hand, boolean right) {
        if (session == 0) return -22;
        if (hand.deviceNs == (right ? rightTime : leftTime)) return 0;
        int result = nativePush(session, right, hand.deviceNs, hand.ax, hand.ay, hand.az,
                hand.gx, hand.gy, hand.gz, hand.mx, hand.my, hand.mz);
        if (result == 0) {
            if (right) rightTime = hand.deviceNs;
            else leftTime = hand.deviceNs;
        }
        return result;
    }

    int poses(long ns, byte[] out) {
        return session == 0 ? -22 : nativePose(session, ns, out);
    }

    @Override
    public void close() {
        long handle = session;
        session = 0;
        if (handle != 0) nativeClose(handle);
    }

    static int selfTest(File library, byte[] config) {
        try {
            System.loadLibrary("cv10-kit-slam");
            return nativeSelfTest(library.getAbsolutePath(), config);
        } catch (UnsatisfiedLinkError failure) {
            return -3;
        }
    }

    private static native long nativeOpen(String library, byte[] config) throws IOException;
    private static native int nativeSelfTest(String library, byte[] config);
    private static native int nativePush(long session, boolean right, long ns,
            float ax, float ay, float az, float gx, float gy, float gz, int mx, int my, int mz);
    private static native int nativePose(long session, long ns, byte[] destination);
    private static native int nativeClose(long session);
}
