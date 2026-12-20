// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.auxiliary;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** The phone and the CF20 must always end up on opposite hands. */
public class Cv10ControllerRolesTest {

    private static final int AUTO = Cv10ControllerRoles.DEVICE_AUTO;
    private static final int NONE = Cv10ControllerRoles.DEVICE_NONE;
    private static final int PHONE = Cv10ControllerRoles.DEVICE_PHONE;
    private static final int CF20 = Cv10ControllerRoles.DEVICE_CF20;

    /** The effective devices for a stored assignment, as the runtime resolves them. */
    private static int[] resolve(int storedLeft, int storedRight, boolean phoneRight) {
        return Cv10ControllerRoles.resolveDevices(Cv10ControllerRoles.AUTO, true, phoneRight, storedLeft, storedRight);
    }

    /** Both hands automatic: the legacy default keeps the phone left, the CF20 right. */
    @Test
    public void defaultArrangement() {
        int[] devices = resolve(AUTO, AUTO, false);
        assertEquals(PHONE, devices[0]);
        assertEquals(CF20, devices[1]);
    }

    /** The phone pinned to the right hand: the CF20 takes the left one. */
    @Test
    public void phoneRightMovesCf20Left() {
        int[] devices = resolve(AUTO, PHONE, true);
        assertEquals(CF20, devices[0]);
        assertEquals(PHONE, devices[1]);
    }

    /** The phone pinned to the left hand: the CF20 takes the right one. */
    @Test
    public void phoneLeftMovesCf20Right() {
        int[] devices = resolve(PHONE, AUTO, false);
        assertEquals(PHONE, devices[0]);
        assertEquals(CF20, devices[1]);
    }

    /** The CF20 pinned to one hand: the phone moves to the free hand. */
    @Test
    public void pinnedCf20KeepsItsHand() {
        int[] devices = resolve(CF20, AUTO, false);
        assertEquals(CF20, devices[0]);
        assertEquals(PHONE, devices[1]);
    }

    /** The phone pinned to the other hand: the CF20 takes this one. */
    @Test
    public void pinnedPhoneKeepsItsHand() {
        int[] devices = resolve(PHONE, AUTO, false);
        assertEquals(PHONE, devices[0]);
        assertEquals(CF20, devices[1]);
    }

    /** The phone is off: the CF20 keeps its legacy side, the other hand is empty. */
    @Test
    public void phoneOffGivesTheCf20TheHand() {
        int[] devices = Cv10ControllerRoles.resolveDevices(Cv10ControllerRoles.AUTO, false, false, AUTO, AUTO);
        assertEquals(NONE, devices[0]);
        assertEquals(CF20, devices[1]);
    }

    /** The phone-only arrangements pin their hand and leave the other one empty. */
    @Test
    public void phoneOnlyArrangements() {
        int[] right = Cv10ControllerRoles.resolveDevices(
                Cv10ControllerRoles.PHONE_ONLY, true, true, AUTO, AUTO);
        assertEquals(NONE, right[0]);
        assertEquals(PHONE, right[1]);
        int[] left = Cv10ControllerRoles.resolveDevices(
                Cv10ControllerRoles.PHONE_ONLY_LEFT, true, false, AUTO, AUTO);
        assertEquals(PHONE, left[0]);
        assertEquals(NONE, left[1]);
    }

    /** The kit keeps the hand it was pinned to; the free hand takes the CF20. */
    @Test
    public void pinnedKitKeepsItsHand() {
        int[] devices = resolve(Cv10ControllerRoles.DEVICE_KIT, AUTO, false);
        assertEquals(Cv10ControllerRoles.DEVICE_KIT, devices[0]);
        assertEquals(CF20, devices[1]);
    }

    /** The two merged switches map to the three kit page routes. */
    @Test
    public void mergedSwitchesMapToRoutes() {
        assertEquals(Cv10ControllerRoles.ROUTE_HAND_6DOF,
                Cv10ControllerRoles.routeFor(true, true));
        assertEquals(Cv10ControllerRoles.ROUTE_HAND_3DOF,
                Cv10ControllerRoles.routeFor(true, false));
        assertEquals(Cv10ControllerRoles.ROUTE_PURE_3DOF,
                Cv10ControllerRoles.routeFor(false, false));
    }

    /** The head switch alone decides whether the kit SLAM drives the head. */
    @Test
    public void headSwitchAlonePicksThePure3dofRoute() {
        assertTrue(Cv10ControllerRoles.headForRoute(Cv10ControllerRoles.ROUTE_HAND_6DOF));
        assertTrue(Cv10ControllerRoles.headForRoute(Cv10ControllerRoles.ROUTE_HAND_3DOF));
        assertFalse(Cv10ControllerRoles.headForRoute(Cv10ControllerRoles.ROUTE_PURE_3DOF));
    }

    /** Only the official 6DoF route reports the kit controllers as 6DoF devices. */
    @Test
    public void handSwitchPicksTheControllerMode() {
        assertTrue(Cv10ControllerRoles.handForRoute(Cv10ControllerRoles.ROUTE_HAND_6DOF));
        assertFalse(Cv10ControllerRoles.handForRoute(Cv10ControllerRoles.ROUTE_HAND_3DOF));
        assertFalse(Cv10ControllerRoles.handForRoute(Cv10ControllerRoles.ROUTE_PURE_3DOF));
    }
}
