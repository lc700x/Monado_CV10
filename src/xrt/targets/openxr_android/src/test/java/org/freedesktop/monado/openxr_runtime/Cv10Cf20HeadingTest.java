// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** The CF20 reads its heading from the live head pose so the first pose points forward. */
public class Cv10Cf20HeadingTest {
    private static final long NS = 1_000_000_000L;

    @Test public void initialPoseUsesTheLiveHeadHeading() {
        Cv10SimulationCalibration.Heading heading = new Cv10SimulationCalibration.Heading();
        Cv10SimulationCalibration.Orientation head = head(0.5f);
        Cv10ControllerReport hand = hand(0.2f);
        assertEquals(0.3f, heading.resolve(1, 0, Float.NaN, head, NS, hand), 1e-3f);
    }

    @Test public void initialPoseIgnoresAStoredCalibration() {
        // A stored bearing belongs to the head pose that was current when it was
        // saved, so it must not replace the live heading.
        Cv10SimulationCalibration.Heading heading = new Cv10SimulationCalibration.Heading();
        Cv10SimulationCalibration.Orientation head = head(0.5f);
        Cv10ControllerReport hand = hand(0.2f);
        assertEquals(0.3f, heading.resolve(1, 0, 1.2f, head, NS, hand), 1e-3f);
    }

    @Test public void recenterReadsTheHeadHeadingAgain() {
        Cv10SimulationCalibration.Heading heading = new Cv10SimulationCalibration.Heading();
        Cv10ControllerReport hand = hand(0.2f);
        assertEquals(0.3f, heading.resolve(1, 0, Float.NaN, head(0.5f), NS, hand), 1e-3f);
        // The head turns and the user recenters: the ray follows the new heading.
        assertEquals(0.8f, heading.resolve(1, 1, Float.NaN, head(1.0f), NS, hand), 1e-3f);
    }

    @Test public void keepsTheStoredCalibrationWithoutAHead() {
        Cv10SimulationCalibration.Heading heading = new Cv10SimulationCalibration.Heading();
        assertEquals(1.2f, heading.resolve(1, 0, 1.2f, null, NS, hand(0.2f)), 1e-4f);
    }

    @Test public void noHeadingWithoutAStoredCalibration() {
        Cv10SimulationCalibration.Heading heading = new Cv10SimulationCalibration.Heading();
        assertTrue(Float.isNaN(heading.resolve(1, 0, Float.NaN, null, NS, hand(0.2f))));
    }

    @Test public void ignoresAStaleHeadSample() {
        Cv10SimulationCalibration.Heading heading = new Cv10SimulationCalibration.Heading();
        Cv10SimulationCalibration.Orientation head = head(0.5f);
        Cv10ControllerReport hand = hand(0.2f);
        assertTrue(Float.isNaN(heading.resolve(1, 0, Float.NaN, head, NS + 500_000_000L, hand)));
        assertEquals(0.3f, heading.resolve(1, 0, Float.NaN, head, NS, hand), 1e-3f);
    }

    @Test public void keepsTheHeadingUntilTheNextRecenter() {
        Cv10SimulationCalibration.Heading heading = new Cv10SimulationCalibration.Heading();
        Cv10ControllerReport hand = hand(0.2f);
        assertEquals(0.3f, heading.resolve(1, 0, Float.NaN, head(0.5f), NS, hand), 1e-3f);
        // The head keeps turning: the ray stays where the heading was read.
        assertEquals(0.3f, heading.resolve(1, 0, Float.NaN, head(1.4f), NS, hand), 1e-3f);
    }

    @Test public void aNewConnectionReadsTheHeadingAgain() {
        Cv10SimulationCalibration.Heading heading = new Cv10SimulationCalibration.Heading();
        Cv10ControllerReport hand = hand(0.2f);
        assertEquals(0.3f, heading.resolve(1, 0, Float.NaN, head(0.5f), NS, hand), 1e-3f);
        assertEquals(0.9f, heading.resolve(2, 0, Float.NaN, head(1.1f), NS, hand), 1e-3f);
    }

    private static Cv10SimulationCalibration.Orientation head(float yaw) {
        float half = yaw * 0.5f;
        return new Cv10SimulationCalibration.Orientation(NS, 0f, (float) Math.sin(half), 0f,
                (float) Math.cos(half));
    }

    private static Cv10ControllerReport hand(float yaw) {
        byte[] data = new byte[Cv10ControllerReport.SIZE];
        int sin = (int) Math.round(Math.sin(yaw * 0.5f) * 32767f);
        int cos = (int) Math.round(Math.cos(yaw * 0.5f) * 32767f);
        // x = s16be(1), y = -s16be(3), z = s16be(7), w = -s16be(5).
        putShort(data, 3, -sin);
        putShort(data, 5, -cos);
        return Cv10ControllerReport.decode(data);
    }

    private static void putShort(byte[] data, int offset, int value) {
        data[offset] = (byte) ((value >> 8) & 0xff);
        data[offset + 1] = (byte) (value & 0xff);
    }
}
