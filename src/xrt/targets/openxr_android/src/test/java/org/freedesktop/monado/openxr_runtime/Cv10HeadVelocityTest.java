// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.openxr_runtime;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

public class Cv10HeadVelocityTest {
    private static final long MS = 1_000_000L;

    @Test
    public void velocityOverTheWindow() {
        Cv10KitTrackingService.HeadVelocity head = new Cv10KitTrackingService.HeadVelocity();
        float[] velocity = null;
        // 0.5 m/s along x, sampled every 8 ms, for longer than the ring holds.
        for (int i = 0; i < 40; i++) velocity = head.add(i * 8 * MS, i * 0.004f, 0, 0);
        assertArrayEquals(new float[] {0.5f, 0, 0}, velocity, 1e-4f);
    }

    @Test
    public void unknownWithoutHistoryAfterAGapOrOnAJump() {
        Cv10KitTrackingService.HeadVelocity head = new Cv10KitTrackingService.HeadVelocity();
        assertNull(head.add(0, 0, 0, 0));
        assertNull(head.add(8 * MS, 0.004f, 0, 0));
        assertNull(head.add(500 * MS, 0.01f, 0, 0));
        assertNull(head.add(532 * MS, 1f, 0, 0));
    }
}
