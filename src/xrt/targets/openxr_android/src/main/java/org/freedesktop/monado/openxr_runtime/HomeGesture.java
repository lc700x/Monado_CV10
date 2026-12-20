// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

/**
 * Kit HOME button gesture: a short press opens 3D Home; a long press recenters
 * the view and both calibrated controller directions.
 */
final class HomeGesture {
    private static final long LONG_PRESS_NS = 600_000_000L;
    private static final long[] sinceNs = new long[2];
    private static final boolean[] fired = new boolean[2];

    private HomeGesture() {}

    /** Returns true when the HOME bit should be emitted this sample. */
    static boolean update(boolean right, boolean pressed, long nowNs) {
        int hand = right ? 1 : 0;
        if (pressed) {
            if (sinceNs[hand] == 0) {
                sinceNs[hand] = nowNs;
            } else if (!fired[hand] && nowNs - sinceNs[hand] > LONG_PRESS_NS) {
                fired[hand] = true;
                Cv10ControllerLauncherInput.requestViewRecenterNow();
                Cv10KitTrackingService.recenterPointers();
                // Mirror the CF20 Home path: also recenter the simulated phone
                // controller so every hand agrees on the new forward direction.
                // This only notifies the phone service; Kit 6DoF tracking is untouched.
                Cv10PhoneControllerService.requestSharedRecenter();
            }
            return false;
        }
        if (sinceNs[hand] != 0 && !fired[hand]) {
            Cv10KitTrackingService.request3DHome();
        }
        sinceNs[hand] = 0;
        fired[hand] = false;
        return false;
    }

}
