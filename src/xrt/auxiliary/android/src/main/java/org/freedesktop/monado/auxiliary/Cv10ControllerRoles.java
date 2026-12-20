// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.auxiliary;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Runtime-private configuration; clients obtain their pad over their existing Monado connection.
 */
public final class Cv10ControllerRoles {
    public static final int AUTO = 0, PHONE_ONLY = 1, SWAPPED = 2, PHONE_ONLY_LEFT = 3;
    public static final int HAND_AUTO = 0, HAND_RIGHT = 1, HAND_LEFT = 2;

    /** Per-hand device assignments; {@code -1} stored means automatic (legacy arrangement). */
    public static final int DEVICE_AUTO = -1,
            DEVICE_NONE = 0,
            DEVICE_PHONE = 1,
            DEVICE_CF20 = 2,
            DEVICE_KIT = 3;

    /** Phone-hand targets for the pad's long-press switch menu. */
    public static final int PHONE_OFF = 0, PHONE_LEFT = 1, PHONE_RIGHT = 2;

    /** Same window the native driver uses to consider a CF20 report fresh. */
    private static final long CF20_TIMEOUT_NS = 250_000_000L;

    /** The merged head 6DoF switch shared by the launcher dialog and the kit page. */
    private static final String KEY_HEAD_6DOF = "head_6dof";

    /** Whether the kit controllers themselves report 6DoF instead of a simulated arm. */
    private static final String KEY_KIT_HAND_6DOF = "kit_hand_6dof";

    /** The tracking route the kit page stored before the switches were merged. */
    private static final String LEGACY_ROUTE_PREFS = "cv10_tracking_mode";

    private static final String LEGACY_ROUTE_KEY = "route";

    /** The old opt-in flag, kept only to seed the migration. */
    private static final String LEGACY_NO_CONTROLLERS_KEY = "sixdof_no_controllers";

    /**
     * Tracking routes the kit page offered before the switches were merged. They are still written
     * so an older build keeps a consistent route.
     */
    public static final int ROUTE_HAND_6DOF = 0;

    public static final int ROUTE_HAND_3DOF = 1;
    public static final int ROUTE_PURE_3DOF = 2;
    private static volatile long cf20ReportNs;

    private Cv10ControllerRoles() {}

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("cv10_controller_roles", Context.MODE_PRIVATE);
    }

    public static int storedMode(Context context) {
        return prefs(context).getInt("mode", AUTO);
    }

    private static boolean phoneOnly(int mode) {
        return mode == PHONE_ONLY || mode == PHONE_ONLY_LEFT;
    }

    /** True when a paired CF20 is part of the current arrangement. */
    public static boolean cf20Active(Context context) {
        return !phoneOnly(mode(context));
    }

    public static int mode(Context context) {
        int mode = storedMode(context);
        // Disabling the phone also makes a paired CF20 available after a phone-only session.
        return phoneOnly(mode) && !enabled(context) ? AUTO : mode;
    }

    public static boolean enabled(Context context) {
        return prefs(context).getBoolean("phone", true);
    }

    public static int storedHand(Context context) {
        return prefs(context).getInt("phone_hand", HAND_AUTO);
    }

    public static boolean storedPhoneIsRight(Context context) {
        int hand = storedHand(context);
        if (hand == HAND_RIGHT) return true;
        if (hand == HAND_LEFT) return false;
        int mode = storedMode(context);
        return mode != AUTO && mode != PHONE_ONLY_LEFT;
    }

    public static void noteCf20Report(long timestamp) {
        if (timestamp != 0) cf20ReportNs = timestamp;
        else if (!cf20Present()) cf20ReportNs = 0;
    }

    /** A CF20 sample arrived inside the freshness window. */
    public static boolean cf20Present() {
        long ns = cf20ReportNs;
        return ns > 0 && System.nanoTime() - ns <= CF20_TIMEOUT_NS;
    }

    /**
     * The hand the phone actually serves. An explicit choice wins; otherwise the resolved
     * arrangement decides, so the phone never contradicts the hand the runtime assigns to it.
     */
    public static boolean phoneIsRight(Context context) {
        int hand = storedHand(context);
        if (hand == HAND_RIGHT) return true;
        if (hand == HAND_LEFT) return false;
        int[] devices = resolveDevices(context);
        if (devices[1] == DEVICE_PHONE) return true;
        if (devices[0] == DEVICE_PHONE) return false;
        return storedPhoneIsRight(context);
    }

    /**
     * Resolve one automatic hand. The phone keeps the hand it was assigned and the CF20 takes the
     * other one, so the CF20 follows the phone when the phone changes hands. A device pinned to the
     * other hand is never handed out twice.
     *
     * @param right whether the hand being resolved is the right one
     * @param phoneRight the hand the phone is assigned to
     * @param phoneEnabled whether the phone takes part in the arrangement
     * @param roleMode the arrangement mode (AUTO, PHONE_ONLY, ...)
     * @param other the device pinned to the other hand
     */
    static int automaticHandFor(
            boolean right, boolean phoneRight, boolean phoneEnabled, int roleMode, int other) {
        if (roleMode == PHONE_ONLY || roleMode == PHONE_ONLY_LEFT) {
            return (right == phoneRight) ? DEVICE_PHONE : DEVICE_NONE;
        }
        if (!phoneEnabled) {
            // The phone is off: the CF20 keeps its legacy side, opposite the
            // phone's default hand, and the other hand stays empty.
            if (other == DEVICE_CF20) return DEVICE_NONE;
            return (right != phoneRight) ? DEVICE_CF20 : DEVICE_NONE;
        }
        if (right == phoneRight) {
            // The phone wants this hand; the CF20 takes it when the other hand
            // already owns the phone.
            return other == DEVICE_PHONE ? DEVICE_CF20 : DEVICE_PHONE;
        }
        // The CF20 wants this hand; the phone takes over when the other hand
        // already owns the CF20.
        return other == DEVICE_CF20 ? DEVICE_PHONE : DEVICE_CF20;
    }

    /**
     * The effective device per hand for a stored assignment. The stored pins win; an automatic hand
     * follows the arrangement, so the phone keeps the hand it was assigned and the CF20 takes the
     * other one.
     */
    static int[] resolveDevices(
            int roleMode,
            boolean phoneEnabled,
            boolean phoneRight,
            int storedLeft,
            int storedRight) {
        int left =
                storedLeft == DEVICE_AUTO
                        ? automaticHandFor(false, phoneRight, phoneEnabled, roleMode, storedRight)
                        : storedLeft;
        int right =
                storedRight == DEVICE_AUTO
                        ? automaticHandFor(true, phoneRight, phoneEnabled, roleMode, storedLeft)
                        : storedRight;
        return new int[] {left, right};
    }

    private static int[] resolveDevices(Context context) {
        return resolveDevices(
                mode(context),
                enabled(context),
                storedPhoneIsRight(context),
                storedLeftDevice(context),
                storedRightDevice(context));
    }

    public static int leftDevice(Context context) {
        return resolveDevices(context)[0];
    }

    public static int rightDevice(Context context) {
        return resolveDevices(context)[1];
    }

    /** The hand the CF20 serves: opposite the phone when both are in the arrangement. */
    public static boolean cf20IsRight(Context context) {
        int[] devices = resolveDevices(context);
        if (devices[1] == DEVICE_CF20) return true;
        if (devices[0] == DEVICE_CF20) return false;
        return true; /* The legacy default: the CF20 is the right hand. */
    }

    public static void save(Context context, boolean enabled, int mode) {
        if (mode < AUTO || mode > PHONE_ONLY_LEFT)
            throw new IllegalArgumentException("Invalid controller role");
        // The two-hand arrangement is not pinned: its phone hand follows whether
        // the CF20 is reporting. The phone-only arrangements pin theirs.
        int hand =
                mode == AUTO
                        ? HAND_AUTO
                        : mode == PHONE_ONLY || mode == SWAPPED ? HAND_RIGHT : HAND_LEFT;
        prefs(context)
                .edit()
                .putBoolean("phone", enabled)
                .putInt("mode", mode)
                .putInt("phone_hand", hand)
                .apply();
    }

    public static void saveHand(Context context, boolean enabled, boolean right) {
        int hand = right ? HAND_RIGHT : HAND_LEFT;
        // Keep the legacy role field in sync so the native CF20 role assignment
        // puts the physical controller in the opposite hand.
        int mode = right ? SWAPPED : AUTO;
        prefs(context)
                .edit()
                .putBoolean("phone", enabled)
                .putInt("phone_hand", hand)
                .putInt("mode", mode)
                .apply();
    }

    public static boolean handDevicesPinned(Context context) {
        SharedPreferences prefs = prefs(context);
        return prefs.contains("left_device") || prefs.contains("right_device");
    }

    public static int storedLeftDevice(Context context) {
        return prefs(context).getInt("left_device", DEVICE_AUTO);
    }

    public static int storedRightDevice(Context context) {
        return prefs(context).getInt("right_device", DEVICE_AUTO);
    }

    public static void saveHandDevices(Context context, boolean phoneEnabled, int left, int right) {
        SharedPreferences.Editor editor = prefs(context).edit();
        editor.putBoolean("phone", phoneEnabled);
        if (left == DEVICE_AUTO) editor.remove("left_device");
        else editor.putInt("left_device", left);
        if (right == DEVICE_AUTO) editor.remove("right_device");
        else editor.putInt("right_device", right);
        // Keep the phone service's own hand flag in sync with a pinned phone assignment.
        if (left == DEVICE_PHONE && right != DEVICE_PHONE) editor.putInt("phone_hand", HAND_LEFT);
        else if (right == DEVICE_PHONE) editor.putInt("phone_hand", HAND_RIGHT);
        else editor.putInt("phone_hand", HAND_AUTO);
        editor.apply();
    }

    /**
     * JNI bridge for the native driver's role assignment: {@code {storedLeft, storedRight,
     * effectiveLeft, effectiveRight}} with stored values {@code -1} for automatic and effective
     * values already resolved through the legacy arrangement.
     */
    public static int[] handDeviceSelection(Context context) {
        return new int[] {
            storedLeftDevice(context),
            storedRightDevice(context),
            leftDevice(context),
            rightDevice(context)
        };
    }

    /** Whether the phone can still appear as a hand (pad buttons stay live). */
    public static boolean phonePadAvailable(Context context) {
        if (!enabled(context)) return false;
        if (!handDevicesPinned(context)) return true;
        return storedLeftDevice(context) == DEVICE_PHONE
                || storedRightDevice(context) == DEVICE_PHONE
                || storedLeftDevice(context) == DEVICE_AUTO
                || storedRightDevice(context) == DEVICE_AUTO;
    }

    /** Long-press switch menu: move the phone to a hand, or exclude it from both. */
    public static void setPhoneHand(Context context, int hand) {
        int left = storedLeftDevice(context), right = storedRightDevice(context);
        if (hand == PHONE_LEFT) {
            // The phone takes the left hand. A CF20 that held that hand moves to
            // the right one, opposite the phone.
            int newRight = right == DEVICE_PHONE ? DEVICE_AUTO : right;
            if (newRight == DEVICE_AUTO && left == DEVICE_CF20) newRight = DEVICE_CF20;
            saveHandDevices(context, true, DEVICE_PHONE, newRight);
        } else if (hand == PHONE_RIGHT) {
            // The phone takes the right hand. A CF20 that held that hand moves
            // to the left one, opposite the phone.
            int newLeft = left == DEVICE_PHONE ? DEVICE_AUTO : left;
            if (newLeft == DEVICE_AUTO && right == DEVICE_CF20) newLeft = DEVICE_CF20;
            saveHandDevices(context, true, newLeft, DEVICE_PHONE);
        } else {
            int newLeft = left == DEVICE_PHONE || left == DEVICE_AUTO ? DEVICE_NONE : left;
            int newRight = right == DEVICE_PHONE || right == DEVICE_AUTO ? DEVICE_NONE : right;
            saveHandDevices(context, false, newLeft, newRight);
        }
    }

    /**
     * The single head 6DoF switch. It decides whether the 6DoF locator may drive the head pose at
     * all: on means the kit's SLAM provides the head translation, off means the head stays on the
     * USB-IMU fallback.
     *
     * <p>The 6DoF kit page and the launcher role dialog share this value, so the two can no longer
     * disagree about the tracking route.
     */
    public static boolean headSixDofEnabled(Context context) {
        SharedPreferences prefs = prefs(context);
        if (!prefs.contains(KEY_HEAD_6DOF)) migrateLegacyRoute(context, prefs);
        return prefs.getBoolean(KEY_HEAD_6DOF, true);
    }

    public static void setHeadSixDofEnabled(Context context, boolean value) {
        setSwitches(context, value, kitHandSixDofEnabled(context));
    }

    /**
     * Whether the kit's own controllers report 6DoF instead of a simulated arm. Only meaningful
     * while {@link #headSixDofEnabled} is on: a head without SLAM also means the controllers stay
     * on plain IMU. The value is kept even when the head switch is off, so re-enabling the head
     * restores the controller mode the user had picked.
     */
    public static boolean kitHandSixDofEnabled(Context context) {
        SharedPreferences prefs = prefs(context);
        if (!prefs.contains(KEY_KIT_HAND_6DOF)) migrateLegacyRoute(context, prefs);
        return prefs.getBoolean(KEY_KIT_HAND_6DOF, true);
    }

    public static void setKitHandSixDofEnabled(Context context, boolean value) {
        setSwitches(context, headSixDofEnabled(context), value);
    }

    /**
     * Store the merged switches and keep the legacy route in step, so a build that still reads the
     * old key sees the same route.
     */
    private static void setSwitches(Context context, boolean head, boolean hand) {
        prefs(context)
                .edit()
                .putBoolean(KEY_HEAD_6DOF, head)
                .putBoolean(KEY_KIT_HAND_6DOF, hand)
                .apply();
        context.getSharedPreferences(LEGACY_ROUTE_PREFS, Context.MODE_PRIVATE)
                .edit()
                .putInt(LEGACY_ROUTE_KEY, routeFor(head, hand))
                .apply();
    }

    /**
     * Apply one of the kit page routes to the merged switches. The kit page and the launcher dialog
     * therefore always describe the same route.
     *
     * <p>The pure 3DoF route only turns the head switch off; the controller mode is kept so
     * re-enabling the head restores the previous choice.
     */
    public static void setTrackingRoute(Context context, int route) {
        switch (route) {
            case ROUTE_HAND_6DOF:
                setSwitches(context, true, true);
                break;
            case ROUTE_HAND_3DOF:
                setSwitches(context, true, false);
                break;
            default:
                setSwitches(context, false, kitHandSixDofEnabled(context));
                break;
        }
    }

    /** The route the merged switches describe. */
    public static int trackingRoute(Context context) {
        return routeFor(headSixDofEnabled(context), kitHandSixDofEnabled(context));
    }

    /** The route a head switch and a hand switch describe. */
    static int routeFor(boolean head, boolean hand) {
        if (!head) return ROUTE_PURE_3DOF;
        return hand ? ROUTE_HAND_6DOF : ROUTE_HAND_3DOF;
    }

    /** Whether a route drives the head pose from the kit's SLAM. */
    static boolean headForRoute(int route) {
        return route != ROUTE_PURE_3DOF;
    }

    /** Whether a route reports the kit controllers as 6DoF devices. */
    static boolean handForRoute(int route) {
        return route == ROUTE_HAND_6DOF;
    }

    /**
     * The kit is worth starting when the head wants its SLAM, or when a hand is served by the kit
     * controllers. Otherwise the locator contributes nothing and stays closed.
     */
    public static boolean kitTrackingUseful(Context context) {
        return headSixDofEnabled(context) || !kitControllersExcluded(context);
    }

    /**
     * Fold the tracking route the 6DoF kit page used before the head 6DoF switch existed into the
     * merged switches. A pure 3DoF route keeps the head on the IMU fallback; the two official
     * routes turn it on and pick the controller mode.
     */
    private static synchronized void migrateLegacyRoute(Context context, SharedPreferences prefs) {
        if (prefs.contains(KEY_HEAD_6DOF)) {
            if (!prefs.contains(KEY_KIT_HAND_6DOF)) {
                prefs.edit().putBoolean(KEY_KIT_HAND_6DOF, true).apply();
            }
            return;
        }
        SharedPreferences legacy =
                context.getSharedPreferences(LEGACY_ROUTE_PREFS, Context.MODE_PRIVATE);
        boolean head = true;
        boolean hand = true;
        if (legacy.contains(LEGACY_ROUTE_KEY)) {
            // The kit page route wins: it also decided the controller mode.
            int route = legacy.getInt(LEGACY_ROUTE_KEY, ROUTE_HAND_6DOF);
            // The old build wrote ROUTE_PURE_3DOF back whenever the head was on
            // the 3DoF fallback, so folding that route into the head switch
            // turned a temporary fallback into a permanent one. Keep the head on
            // its 6DoF default. Only an explicit hand-3DoF route keeps the hands
            // on the simulated arm; the automatically written pure-3DoF route
            // says nothing about the controller mode.
            head = true;
            hand = route != ROUTE_HAND_3DOF;
        } else if (prefs.contains(LEGACY_NO_CONTROLLERS_KEY)) {
            // No kit page route yet: the old opt-in flag was the only signal.
            // It only mattered while the kit controllers were excluded, so it
            // maps to the head switch alone in that case.
            boolean optedIn = prefs.getBoolean(LEGACY_NO_CONTROLLERS_KEY, true);
            head = optedIn || !kitControllersExcluded(context);
            hand = head;
        }
        prefs.edit().putBoolean(KEY_HEAD_6DOF, head).putBoolean(KEY_KIT_HAND_6DOF, hand).apply();
    }

    /**
     * Both hands are pinned to explicit non-kit devices: the user excluded the 6DoF kit controllers
     * from every hand, so the kit only serves the head. Automatic sides never count as excluded
     * (they resolve to the kit while it is connected).
     */
    public static boolean kitControllersExcluded(Context context) {
        int left = storedLeftDevice(context), right = storedRightDevice(context);
        return left != DEVICE_AUTO
                && right != DEVICE_AUTO
                && left != DEVICE_KIT
                && right != DEVICE_KIT;
    }

    /** Realtime left/right swap: dual arrangements trade hands, phone-only modes flip too. */
    public static void swapHands(Context context) {
        // Pinned per-hand devices swap with the hands; automatic sides keep
        // following the legacy arrangement on the other side.
        if (storedLeftDevice(context) != DEVICE_AUTO || storedRightDevice(context) != DEVICE_AUTO) {
            saveHandDevices(
                    context,
                    enabled(context),
                    storedRightDevice(context),
                    storedLeftDevice(context));
            return;
        }
        int mode = storedMode(context);
        int swapped =
                mode == PHONE_ONLY
                        ? PHONE_ONLY_LEFT
                        : mode == PHONE_ONLY_LEFT ? PHONE_ONLY : mode == SWAPPED ? AUTO : SWAPPED;
        save(context, enabled(context), swapped);
    }
}
