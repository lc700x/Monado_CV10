package org.freedesktop.monado.openxr_runtime;

import org.freedesktop.monado.openxr_runtime.GyroPose.Rotation;

/** One HID stream per controller. No position is measured here. */
final class HandPointer {
    record Sample(Rotation orientation, int epoch) {}
    private final double lateral;
    private Rotation sensor, neutral, displayed, worldOffset;
    private long last, heldSince, lastAlignNs;
    private int epoch;
    private double bx, by, bz, still;
    private double lastUpX, lastUpY, lastUpZ;
    private double anchoredYaw;
    private long nowNs;
    private boolean centered;
    private boolean absolute;

    HandPointer(boolean right) {
        // Y700 pitch-up capture: the left sensor rotates around -Y and the right around +Y.
        lateral = right ? 1 : -1;
    }

    Sample update(Cv10KitReport.Hand hand) {
        return step(hand.deviceNs, hand.ax, hand.ay, hand.az, hand.gx, hand.gy, hand.gz,
                (hand.buttons & Cv10KitReport.Hand.STICK_CLICK) != 0);
    }

    synchronized Sample step(long time, double ax, double ay, double az, double gx, double gy, double gz, boolean pressed) {
        double dt = (time - last) * 1e-9;
        last = time;
        nowNs = time;
        double g = Math.sqrt(ax * ax + ay * ay + az * az);
        boolean gravity = g > 8.7 && g < 10.9;
        if (gravity) { lastUpX = ax / g; lastUpY = ay / g; lastUpZ = az / g; }
        if (sensor == null || dt <= 0 || dt > 0.1) {
            heldSince = 0;
            centered = false;
            still = 0;
            sensor = null;
            if (!gravity) return null;
            center(ax / g, ay / g, az / g);
            dt = 0;
        }

        // Estimate zero-rate offset only during sustained stillness.
        double speed2 = gx * gx + gy * gy + gz * gz;
        if (Math.abs(g - 9.81) < 0.45 && speed2 < 0.025 * 0.025) {
            still += dt;
            if (still > 0.25) {
                double weight = -Math.expm1(-dt / 0.6);
                bx += weight * (gx - bx);
                by += weight * (gy - by);
                bz += weight * (gz - bz);
            }
        } else still = 0;
        Rotation delta = Rotation.fromVector((gx - bx) * dt, (gy - by) * dt, (gz - bz) * dt);
        sensor = sensor.multiply(delta).normalized();
        if (gravity && speed2 < 4) {
            Rotation up = sensor.multiply(new Rotation(ax / g, ay / g, az / g, 0)).multiply(sensor.inverse());
            double gain = dt * (1 - Math.abs(g - 9.81) / 1.2);
            // Measured up cross world up. Gravity cannot correct yaw.
            sensor = Rotation.fromVector(-up.z() * gain, 0, up.x() * gain).multiply(sensor).normalized();
        }

        if (!pressed) {
            heldSince = 0;
            centered = false;
        } else if (heldSince == 0) {
            heldSince = time;
        } else if (!absolute && !centered && time - heldSince >= 700_000_000L && gravity && speed2 < 0.16) {
            center(ax / g, ay / g, az / g);
            centered = true;
        }
        Rotation relative = sensor.multiply(neutral.inverse()).normalized();
        // Filter only the displayed ray. Keep integration, bias and recenter independent.
        if (displayed != null && speed2 < .25 * .25) {
            double motion = Math.min(1, displayed.errorDegrees(relative) / .45);
            double weight = 1 - Math.exp(-dt / .052) * (1 - motion * motion);
            displayed = displayed.interpolate(relative, weight);
        } else {
            displayed = relative;
        }
        return new Sample(orientation(), epoch);
    }

    /** Current world-aligned orientation, or the local ray before the first optical anchor. */
    synchronized Rotation orientation() {
        Rotation local = displayed == null ? new Rotation(0, 0, 0, 1) : displayed;
        Rotation world = worldOffset == null ? local : worldOffset.multiply(local).normalized();
        // Optical lost: the IMU cannot observe yaw, so integrating it makes the
        // controller spin in place. Keep the last optically anchored yaw and let
        // pitch/roll keep following the IMU.
        if (lastAlignNs != 0 && System.nanoTime() - lastAlignNs > 250_000_000L) {
            world = holdYaw(world, anchoredYaw);
        }
        return world;
    }

    /** 3DoF IMU orientation (gravity aligned, own yaw frame), xyzw. */
    synchronized Rotation localOrientation() {
        return displayed == null ? new Rotation(0, 0, 0, 1) : displayed;
    }

    /**
     * Latch the fixed mounting rotation from the 3DoF sensor frame into the HMD
     * world frame at the first valid optical lock, then keep it. Later optical
     * samples only refresh the timestamp and anchored yaw; snapping the frame
     * every sample would fight PostureFusion's Euler-offset blend.
     */
    synchronized Rotation anchorToOptical(Rotation optical) {
        if (optical == null || displayed == null) return orientation();
        if (worldOffset == null) {
            worldOffset = optical.multiply(displayed.inverse()).normalized();
        }
        lastAlignNs = System.nanoTime();
        anchoredYaw = yawOf(orientation());
        return orientation();
    }

    private static double[] rotate(Rotation q, double x, double y, double z) {
        double qx = q.x(), qy = q.y(), qz = q.z(), qw = q.w();
        double tx = 2 * (qy * z - qz * y);
        double ty = 2 * (qz * x - qx * z);
        double tz = 2 * (qx * y - qy * x);
        return new double[] {x + qw * tx + qy * tz - qz * ty,
                y + qw * ty + qz * tx - qx * tz,
                z + qw * tz + qx * ty - qy * tx};
    }

    private static double yawOf(Rotation q) {
        double[] forward = rotate(q, 0, 0, -1);
        return Math.atan2(-forward[0], -forward[2]);
    }

    private static Rotation holdYaw(Rotation q, double target) {
        double delta = target - yawOf(q);
        while (delta > Math.PI) delta -= 2 * Math.PI;
        while (delta < -Math.PI) delta += 2 * Math.PI;
        return Rotation.fromVector(0, delta, 0).multiply(q);
    }

    /** 6DoF supplies an absolute orientation, so HOME recenter must leave it untouched. */
    synchronized void setAbsolute(boolean value) {
        absolute = value;
    }

    /** Recenter on the latest gravity observation (HOME long-press path). */
    synchronized void recenter() {
        if (absolute || sensor == null || neutral == null) return;
        if (lastUpX == 0 && lastUpY == 0 && lastUpZ == 0) return;
        center(lastUpX, lastUpY, lastUpZ);
    }

    private void center(double x, double y, double z) {
        // Project the mirrored lateral sensor axis onto the plane normal to gravity.
        double dot = lateral * y;
        double a = -dot * x, b = lateral - dot * y, c = -dot * z;
        double n = Math.sqrt(a * a + b * b + c * c);
        if (n < 0.15) {
            a = 1 - x * x; b = -x * y; c = -x * z;
            n = Math.sqrt(a * a + b * b + c * c);
        }
        a /= n; b /= n; c /= n;
        neutral = Rotation.fromBasis(new double[] {
                a, b, c, 0, x, y, z, 0, b*z-c*y, c*x-a*z, a*y-b*x, 0}).normalized();
        sensor = neutral;
        displayed = null;
        worldOffset = null;
        lastAlignNs = 0;
        epoch = (epoch + 1) & 0xffff;
    }
}
