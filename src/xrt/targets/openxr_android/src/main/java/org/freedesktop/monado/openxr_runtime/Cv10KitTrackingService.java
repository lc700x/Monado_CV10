// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.freedesktop.monado.auxiliary.Cv10ControllerRoles;

/** User-started official Huawei SLAM and HandSDK tracking for the CV10 locator kit. */
public final class Cv10KitTrackingService extends Service {
    private static final String CHANNEL = "cv10_locator_tracking";
    private static final String STOP = "cv10.locator.STOP";
    private static final int NOTIFICATION = 610;
    private static final long STALE_NS = 250_000_000L;
    private static final long HEAD_POSE_STALE_NS = 1_000_000_000L;
    private static final long HEAD_POSE_HOLD_NS = 30_000_000_000L;
    private static final long SLAM_POSE_REOPEN_NS = 3_000_000_000L;
    private static final long FIRST_STEREO_FRAME_TIMEOUT_NS = 6_000_000_000L;
    private static final long INITIAL_SLAM_POSE_TIMEOUT_NS = 20_000_000_000L;
    private static final long KIT_POSITION_HOLD_NS = 60_000_000_000L;
    private static final long INPUT_TIMEOUT_NS = 5_000_000_000L;
    private static final long MAX_CAMERA_LAG_NS = 1_000_000_000L;
    private static final long MAX_CAMERA_LEAD_NS = 250_000_000L;
    private static final float DEFAULT_EYE_HEIGHT_M = 1.50f;
    private static final float STICK_DEADZONE = 0.15f;
    private static final AtomicLong LAST_KIT_HAND_READ_LEFT_NS = new AtomicLong();
    private static final AtomicLong LAST_KIT_HAND_READ_RIGHT_NS = new AtomicLong();
    private static final AtomicLong HAND_SPACE_LOGS = new AtomicLong();
    private static final AtomicLong LEFT_FUSION_LOGS = new AtomicLong();
    private static final AtomicLong RIGHT_FUSION_LOGS = new AtomicLong();
    private static final AtomicLong THREE_DOF_STATUS_LOGS = new AtomicLong();
    private static volatile Cv10KitThreeDof activeThreeDof;
    private static volatile long lastThreeDofLogNs;
    private static volatile double[] leftThreeDofQ, rightThreeDofQ;
    private static volatile long leftThreeDofNs, rightThreeDofNs;
    private static volatile int leftThreeDofState = 255, rightThreeDofState = 255;
    private static final AtomicLong HAND_POSE_QUERIES = new AtomicLong();
    private static final AtomicLong HAND_POSE_RESULTS = new AtomicLong();
    private static final AtomicLong HAND_OPTICAL_FRAME_SEQUENCE = new AtomicLong();
    private static final AtomicLong HAND_OPTICAL_FRAME_HOST_NS = new AtomicLong();
    private static final AtomicLong[] HAND_LAST_POSE_FRAME_SEQUENCE = {
        new AtomicLong(), new AtomicLong()
    };
    private static final AtomicLong[] HAND_LAST_POSE_HOST_NS = {new AtomicLong(), new AtomicLong()};
    private static final AtomicLong[] HAND_MAX_POSE_GAP_NS = {new AtomicLong(), new AtomicLong()};
    private static final AtomicLong HAND_RAW_LOGS = new AtomicLong();
    private static final AtomicLong HAND_POSE_STATUS_LOGS = new AtomicLong();
    private static volatile long lastHandPoseLogNs;

    private static volatile Thread trackingWorker;
    private static volatile Context applicationContext;
    private static volatile String status = "OpenXR locator tracking is stopped.";
    private static volatile TimedPose latest;
    private static volatile Cv10KitReport.HmdPose latestRawHead;
    private static volatile Cv10KitReport.HmdPose sessionHeadAnchor;
    private static volatile Cv10KitReport.HmdPose.Transform sessionTransform =
            Cv10KitReport.HmdPose.Transform.IDENTITY;
    private static volatile boolean sessionRebasePending;
    private static volatile float headImuX, headImuY, headImuZ, headImuW = 1;
    private static final AtomicLong HEAD_ORIENTATION_LOGS = new AtomicLong();
    private static volatile HandPointer liveLeftPointer, liveRightPointer;
    private static volatile boolean handSdkRequested;
    private static volatile boolean hand6DofRequested;
    private static volatile boolean pure3DofRequested;
    private static volatile float eyeHeight = DEFAULT_EYE_HEIGHT_M;

    /** HOME long-press also recenters both pointer headings (epoch bump). */
    static void recenterPointers() {
        HandPointer left = liveLeftPointer, right = liveRightPointer;
        if (left != null) left.recenter();
        if (right != null) right.recenter();
    }

    private static volatile HandInput leftInput, rightInput;
    private static volatile TimedPose leftPose, rightPose;
    private static volatile TimedPose leftHeldPose, rightHeldPose;
    // Raw HandSDK pose state per hand (1 predicted, 2 optical PnP, 255 lost) and
    // its host timestamp. Official PostureFusion locks only on state 2.
    private static volatile int leftOpticalState = 255, rightOpticalState = 255;
    private static volatile long leftOpticalStateNs, rightOpticalStateNs;

    private static String fmt2(double v) {
        return String.format(java.util.Locale.US, "%.2f", v);
    }

    private static String fmt3(double x, double y, double z) {
        return String.format(java.util.Locale.US, "%.3f,%.3f,%.3f", x, y, z);
    }

    private static String fmt4(double x, double y, double z, double w) {
        return String.format(java.util.Locale.US, "%.4f,%.4f,%.4f,%.4f", x, y, z, w);
    }

    // Official runtime behavior: the HandSDK HandlerPose is already the fused
    // 6DoF pose (PoseSmooth/StateEstimation/PosePredict to the query timestamp).
    // Pass it straight through with no outlier gate, blend, reacquire delay or
    // extra velocity extrapolation. Only the last valid position is kept for
    // state 255 gaps so the controller model does not vanish.
    private static final class HandPositionFilter {
        private final String side;
        boolean have;
        boolean tracked;
        long timeNs;
        long lastPositionHostNs;
        long lastEventLogNs;
        String lastEventKey = "";
        double x, y, z;

        HandPositionFilter(String side) {
            this.side = side;
        }

        private void event(String key, String message, long now) {
            if (key.equals(lastEventKey) && now - lastEventLogNs < 250_000_000L) return;
            lastEventKey = key;
            lastEventLogNs = now;
            Log.i("Cv10HandEvent", side + " pos " + message);
        }

        synchronized boolean isTracked(long now) {
            return tracked;
        }

        synchronized boolean hasPosition(long now) {
            return have
                    && lastPositionHostNs != 0
                    && now - lastPositionHostNs <= KIT_POSITION_HOLD_NS;
        }

        synchronized boolean isBlending(long now) {
            return false;
        }

        synchronized String trackingState(long now) {
            if (tracked) return "tracked";
            return hasPosition(now) ? "held" : "empty";
        }

        synchronized void update(
                Cv10KitReport.HmdPose p,
                long sampleNs,
                long opticalFrameSequence,
                int handState,
                long now,
                boolean allowMotion) {
            if (p == null || sampleNs <= 0 || (handState != 1 && handState != 2)) {
                if (tracked) event("lose", "lose state=" + handState, now);
                tracked = false;
                return;
            }
            if (!tracked) {
                event(
                        have ? "resume" : "first",
                        (have ? "resume state=" : "first state=")
                                + handState
                                + " raw="
                                + fmt3(p.x, p.y, p.z),
                        now);
            }
            x = p.x;
            y = p.y;
            z = p.z;
            have = true;
            tracked = true;
            timeNs = sampleNs;
            lastPositionHostNs = now;
        }

        synchronized void predict(long now, float[] out) {
            out[0] = (float) x;
            out[1] = (float) y;
            out[2] = (float) z;
        }

        synchronized void velocity(float[] out, int offset) {
            out[offset] = 0f;
            out[offset + 1] = 0f;
            out[offset + 2] = 0f;
        }

        synchronized void hold(long now) {
            // Position is held automatically; nothing to advance.
        }

        synchronized void reset() {
            have = false;
            tracked = false;
            timeNs = 0;
            lastPositionHostNs = 0;
            lastEventLogNs = 0;
            lastEventKey = "";
            x = y = z = 0;
        }
    }

    /** Freezes optical corrections while the HID IMU shows the controller at rest. */
    private static final class HandMotionGate {
        private final String side;
        private long lastDeviceNs = Long.MIN_VALUE;
        private long quietSinceNs;
        private int loudStreak;
        private boolean still;

        HandMotionGate(String side) {
            this.side = side;
        }

        synchronized boolean update(Cv10KitReport.Hand data, long nowNs) {
            if (data == null || data.deviceNs == lastDeviceNs) return still;
            lastDeviceNs = data.deviceNs;
            double gyro = Math.sqrt(data.gx * data.gx + data.gy * data.gy + data.gz * data.gz);
            double accel = Math.sqrt(data.ax * data.ax + data.ay * data.ay + data.az * data.az);
            double accelDev = Math.abs(accel - 9.81);
            // The OEM IMU has a small non-zero gyro bias at rest. Use hysteresis and a
            // short streak debounce so bias/noise cannot repeatedly release the hold.
            boolean quiet = gyro < 0.085 && accelDev < 0.40;
            boolean moving = gyro > 0.14 || accelDev > 0.65;
            boolean spike = gyro > 0.35 || accelDev > 2.0;
            if (quiet) {
                loudStreak = 0;
                if (quietSinceNs == 0) quietSinceNs = nowNs;
                if (!still && nowNs - quietSinceNs >= 450_000_000L) {
                    still = true;
                    Log.i(
                            "Cv10HandEvent",
                            side + " motion still=true gyro=" + fmt2(gyro) + " acc=" + fmt2(accel));
                }
            } else if (moving || spike) {
                loudStreak = spike ? 4 : loudStreak + 1;
                if (still && loudStreak >= 4) {
                    still = false;
                    quietSinceNs = 0;
                    loudStreak = 0;
                    Log.i(
                            "Cv10HandEvent",
                            side
                                    + " motion still=false gyro="
                                    + fmt2(gyro)
                                    + " acc="
                                    + fmt2(accel));
                } else if (!still && loudStreak >= 4) {
                    quietSinceNs = 0;
                    loudStreak = 0;
                }
            }
            return still;
        }

        synchronized void reset() {
            lastDeviceNs = Long.MIN_VALUE;
            quietSinceNs = 0;
            loudStreak = 0;
            still = false;
        }
    }

    private static final HandPositionFilter leftPositionFilter = new HandPositionFilter("L");
    private static final HandPositionFilter rightPositionFilter = new HandPositionFilter("R");
    private static final HandMotionGate leftMotionGate = new HandMotionGate("L");
    private static final HandMotionGate rightMotionGate = new HandMotionGate("R");
    private static final PostureFusion postureFusion = new PostureFusion();
    private static final float[] positionScratch = new float[3];
    private static long lastHeadRawLogNs;
    // HTP PnP state 2 arrives intermittently while state 1 carries the SDK's
    // visual-inertial pose. Keep the position lock alive through normal gaps
    // while accepted state 1/2 samples keep arriving.
    private static final long POSITION_LOCK_LEASE_NS = 700_000_000L;
    private static final AtomicLong LEFT_TRACE_LOGS_NS = new AtomicLong();
    private static final AtomicLong RIGHT_TRACE_LOGS_NS = new AtomicLong();

    private final Handler main = new Handler(Looper.getMainLooper());
    private Thread worker;
    private volatile String videoFailure;

    private static final class TimedPose {
        final long timeNs;
        final Cv10KitReport.HmdPose pose;
        final int state;
        final long opticalFrameSequence;
        /** Head linear velocity in m/s, or null. Set before the sample is published. */
        float[] velocity;

        TimedPose(long timeNs, Cv10KitReport.HmdPose pose) {
            this(timeNs, pose, 2, 0);
        }

        TimedPose(long timeNs, Cv10KitReport.HmdPose pose, int state) {
            this(timeNs, pose, state, 0);
        }

        TimedPose(long timeNs, Cv10KitReport.HmdPose pose, int state, long opticalFrameSequence) {
            this.timeNs = timeNs;
            this.pose = pose;
            this.state = state;
            this.opticalFrameSequence = opticalFrameSequence;
        }
    }

    /** Head velocity from recent positions, for the runtime to predict ahead with. */
    static final class HeadVelocity {
        private static final long WINDOW_NS = 30_000_000L;
        private static final long MAX_GAP_NS = 100_000_000L;
        private static final float MAX_SPEED = 2f;
        private final long[] times = new long[16];
        private final float[] positions = new float[16 * 3];
        private int count;

        /** Records a sample and returns its velocity, or null when unknown or implausible. */
        float[] add(long timeNs, float x, float y, float z) {
            float[] velocity = null;
            for (int back = 1; back <= Math.min(count, times.length); back++) {
                int i = (count - back) % times.length;
                long dt = timeNs - times[i];
                if (dt < WINDOW_NS) continue;
                if (dt <= MAX_GAP_NS) {
                    float s = 1e9f / dt;
                    float vx = (x - positions[3 * i]) * s;
                    float vy = (y - positions[3 * i + 1]) * s;
                    float vz = (z - positions[3 * i + 2]) * s;
                    // Anything faster is a tracker jump, not a head.
                    if (vx * vx + vy * vy + vz * vz <= MAX_SPEED * MAX_SPEED) {
                        velocity = new float[] {vx, vy, vz};
                    }
                }
                break;
            }
            int i = count++ % times.length;
            times[i] = timeNs;
            positions[3 * i] = x;
            positions[3 * i + 1] = y;
            positions[3 * i + 2] = z;
            return velocity;
        }
    }

    private static final class HandInput {
        final long arrivalNs;
        final Cv10KitReport.Hand data;
        final HandPointer.Sample pointer;

        HandInput(long arrivalNs, Cv10KitReport.Hand data, HandPointer.Sample pointer) {
            this.pointer = pointer;
            this.arrivalNs = arrivalNs;
            this.data = data;
        }
    }

    private static final class SlamPoseTimeoutException extends IOException {
        SlamPoseTimeoutException(String message) {
            super(message);
        }
    }

    private static final class HandCalibrationAwakeException extends IOException {
        HandCalibrationAwakeException() {
            super("Controllers woke up; loading HandSDK 6DoF calibration.");
        }
    }

    static boolean available(Context context) {
        try {
            context.getPackageManager()
                    .getServiceInfo(new ComponentName(context, Cv10KitTrackingService.class), 0);
            return true;
        } catch (PackageManager.NameNotFoundException ignored) {
            return false;
        }
    }

    static void request3DHome() {
        Context context = applicationContext;
        if (context != null) Cv10ControllerLauncherInput.openSpatialHome(context);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        applicationContext = getApplicationContext();
    }

    // The OpenXR service and this service both use the application process.
    static boolean trackingRequested() {
        Thread job = trackingWorker;
        return job != null && !job.isInterrupted();
    }

    static boolean busy() {
        return trackingWorker != null;
    }

    static boolean cinemaRequested() {
        // Fixed-view cinema is not part of the official Huawei tracking routes.
        return false;
    }

    /**
     * Whether the head stays on the USB-IMU 3DoF fallback. The native driver asks this reflectively
     * when it creates the OpenXR device, so the merged head 6DoF switch decides the tracking path
     * there without any native change.
     */
    static boolean pure3DofRequested(Context context) {
        return context != null && !Cv10ControllerRoles.headSixDofEnabled(context);
    }

    /** The merged switches decide the route; the kit page only writes them. */
    static void selectRoute(Context context, String mode) {
        Cv10ControllerRoles.setTrackingRoute(
                context,
                "pure3dof".equals(mode)
                        ? Cv10ControllerRoles.ROUTE_PURE_3DOF
                        : "hand3dof".equals(mode)
                                ? Cv10ControllerRoles.ROUTE_HAND_3DOF
                                : Cv10ControllerRoles.ROUTE_HAND_6DOF);
    }

    static boolean kitConnected(Context context) {
        UsbManager usb = context.getSystemService(UsbManager.class);
        if (usb == null) return false;
        for (UsbDevice device : usb.getDeviceList().values()) {
            if (device.getVendorId() == Cv10KitReport.VENDOR_ID
                    && device.getProductId() == Cv10KitReport.PRODUCT_ID) return true;
        }
        return false;
    }

    private static long lastUsbPermRequestNs;

    /**
     * Ask the system for access to the 6DoF kit. Android revokes USB device permissions when the
     * APK is reinstalled; without it the kit is indistinguishable from absent. Rate-limited against
     * dialog spam.
     */
    private static void requestUsbPermission(Context context, UsbManager usb, UsbDevice device) {
        long now = System.nanoTime();
        if (lastUsbPermRequestNs != 0L && now - lastUsbPermRequestNs < 10_000_000_000L) return;
        lastUsbPermRequestNs = now;
        try {
            Intent callback =
                    new Intent(context.getPackageName() + ".KIT_USB_PERMISSION")
                            .setPackage(context.getPackageName());
            PendingIntent pending =
                    PendingIntent.getBroadcast(
                            context,
                            0,
                            callback,
                            PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            usb.requestPermission(device, pending);
            Log.i(
                    "CV10_6DOF_PROBE",
                    "usb permission requested vid="
                            + device.getVendorId()
                            + " pid="
                            + device.getProductId());
        } catch (Throwable t) {
            Log.i("CV10_6DOF_PROBE", "usb permission request failed: " + t);
        }
    }

    /**
     * Seamless-connect entry used by the home activity, the application start hook and the USB
     * receiver: when the kit is attached, start spatial optical tracking. A missing USB permission
     * triggers the system dialog instead of silently staying without controllers. No-op when a
     * worker is already running.
     */
    static void autoStart(Context context) {
        if (context == null || trackingRequested()) return;
        // The merged switches decide the route. The kit is only worth starting
        // when the head wants its SLAM, or when a hand is served by the kit
        // controllers; otherwise the locator contributes nothing.
        if (!Cv10ControllerRoles.kitTrackingUseful(context)) {
            Log.i(
                    "CV10_6DOF_PROBE",
                    "autoStart skipped: head 6DoF is off and the kit controllers are excluded");
            return;
        }
        int route = Cv10ControllerRoles.trackingRoute(context);
        boolean pure3Dof = route == Cv10ControllerRoles.ROUTE_PURE_3DOF;
        boolean kitExcluded = Cv10ControllerRoles.kitControllersExcluded(context);
        boolean useOemHandSdk = !kitExcluded && Cv10KitHands.configured(context);
        if (!kitExcluded && !pure3Dof && !useOemHandSdk) {
            Log.e(
                    "CV10_6DOF_PROBE",
                    "OEM HandSDK is unavailable; check the bundled SNPE model and HIAI adapter");
        }
        UsbManager usb = (UsbManager) context.getSystemService(Context.USB_SERVICE);
        if (usb == null) return;
        for (UsbDevice device : usb.getDeviceList().values()) {
            if (device.getVendorId() != Cv10KitReport.VENDOR_ID
                    || device.getProductId() != Cv10KitReport.PRODUCT_ID) continue;
            if (!usb.hasPermission(device)) {
                requestUsbPermission(context, usb, device);
                return;
            }
            try {
                Log.i("CV10_6DOF_PROBE", "autoStart requesting official Huawei tracking worker");
                context.startForegroundService(
                        new Intent(context, Cv10KitTrackingService.class)
                                .putExtra(UsbManager.EXTRA_DEVICE, device));
            } catch (RuntimeException failure) {
                Log.i("Cv10KitAutoStart", "autoStart failed: " + failure.getMessage());
            }
            return;
        }
    }

    /**
     * Capability probe called reflectively by the native side at OpenXR session start: camera
     * permission granted and the kit attached with USB permission (requested when missing). Starts
     * the spatial optical worker so a session opened without the UI button still receives 6DoF
     * data.
     */
    static boolean sixDofCapable(Context context) {
        UsbManager usb = (UsbManager) context.getSystemService(Context.USB_SERVICE);
        if (usb == null) return false;
        for (UsbDevice device : usb.getDeviceList().values()) {
            if (device.getVendorId() != Cv10KitReport.VENDOR_ID
                    || device.getProductId() != Cv10KitReport.PRODUCT_ID) continue;
            if (!usb.hasPermission(device)) {
                requestUsbPermission(context, usb, device);
                return false;
            }
            if (!trackingRequested() && !Cv10ControllerRoles.kitTrackingUseful(context)) {
                Log.i("CV10_6DOF_PROBE", "head 6DoF is off and the kit controllers are excluded");
                return false;
            }
            if (!trackingRequested()) autoStart(context);
            return true;
        }
        return false;
    }

    static String status() {
        if (!trackingRequested()) return status;
        long now = System.nanoTime();
        String route =
                pure3DofRequested
                        ? "纯 3DoF（无 SLAM / 无摄像头）"
                        : !handSdkRequested
                                ? "官方头部 6DoF"
                                : hand6DofRequested
                                        ? "官方头部 6DoF + 官方手柄 6DoF"
                                        : "官方头部 6DoF + 官方手柄 3DoF · 模拟手臂";
        return status
                + "\n"
                + route
                + "\n定位器 HID：左手 "
                + (fresh(leftInput, now) ? "收到数据" : "等待数据")
                + "　右手 "
                + (fresh(rightInput, now) ? "收到数据" : "等待数据");
    }

    static float fallbackEyeHeight() {
        return eyeHeight;
    }

    private static boolean fresh(TimedPose sample, long now) {
        // handQueryNs can run a few ms ahead of the host clock when the controller
        // IMU timestamp leads the head clock; the official runtime accepts that
        // pose directly instead of dropping it until the host clock catches up.
        return sample != null
                && sample.timeNs <= now + 20_000_000L
                && now - sample.timeNs <= STALE_NS;
    }

    private static boolean freshHead(TimedPose sample, long now) {
        return sample != null && sample.timeNs <= now && now - sample.timeNs <= HEAD_POSE_STALE_NS;
    }

    private static boolean fresh(HandInput sample, long now) {
        return sample != null && now - sample.arrivalNs <= STALE_NS;
    }

    private static int batteryOf(HandInput sample, long now) {
        if (!fresh(sample, now)) return -1;
        int battery = sample.data.batteryField;
        return battery >= 0 && battery <= 100 ? battery : -1;
    }

    /** Receives the high-rate USB-IMU orientation forwarded by the native kit worker. */
    static void setHeadOrientation(float x, float y, float z, float w) {
        float norm = (float) Math.sqrt(x * x + y * y + z * z + w * w);
        if (!Float.isFinite(norm) || norm < 1e-6f) return;
        headImuX = x / norm;
        headImuY = y / norm;
        headImuZ = z / norm;
        headImuW = w / norm;
        if (HEAD_ORIENTATION_LOGS.getAndIncrement() < 2) {
            Log.i(
                    "Cv10KitSlamProbe",
                    "IMU head orientation "
                            + headImuX
                            + ","
                            + headImuY
                            + ","
                            + headImuZ
                            + ","
                            + headImuW);
        }
    }

    static long readPose(float[] out) {
        if (!trackingRequested()) return 0;
        TimedPose sample = latest;
        long now = System.nanoTime();
        if (sample == null || sample.timeNs > now || now - sample.timeNs > HEAD_POSE_HOLD_NS)
            return 0;
        Cv10KitReport.HmdPose pose = sample.pose;
        out[0] = pose.x;
        out[1] = pose.y;
        out[2] = pose.z;
        out[3] = pose.qx;
        out[4] = pose.qy;
        out[5] = pose.qz;
        out[6] = pose.qw;
        for (int i = 7; i < out.length; i++) out[i] = 0;
        float[] velocity = sample.velocity;
        if (velocity != null && out.length >= 13) System.arraycopy(velocity, 0, out, 10, 3);
        return sample.timeNs;
    }

    static long readHand(boolean right, float[] out, long[] poseTimestamp) {
        HandInput input = right ? rightInput : leftInput;
        long now = System.nanoTime();
        boolean requested = trackingRequested();
        boolean inputFresh = fresh(input, now);
        TimedPose sample = right ? rightPose : leftPose;
        HandPositionFilter positionFilter = right ? rightPositionFilter : leftPositionFilter;
        boolean sampleFresh = sample != null && sample.pose != null && fresh(sample, now);
        long opticalFrameHostNs = HAND_OPTICAL_FRAME_HOST_NS.get();
        boolean cameraFresh =
                opticalFrameHostNs > 0
                        && now >= opticalFrameHostNs
                        && now - opticalFrameHostNs <= POSITION_LOCK_LEASE_NS;
        long stateTimeNs = right ? rightOpticalStateNs : leftOpticalStateNs;
        int reportedState = right ? rightOpticalState : leftOpticalState;
        boolean stateFresh = hand6DofRequested && stateTimeNs != 0 && now - stateTimeNs <= STALE_NS;
        int handState = stateFresh ? reportedState : 255;
        // Official PostureFusion::Fusion locks orientation on HandSDK state == 2 (PnP).
        // On this device the SDK reports state == 1 (its visual-inertial prediction)
        // between PnP frames, alternating 2/1 every ~10-20 ms during fast motion.
        // State 1 tracks continuously (measured within ~3 deg of the next state 2
        // pose), so both 1 and 2 are valid 6DoF poses; only 255/stale is invalid.
        boolean opticalValid = (handState == 2 || handState == 1) && sampleFresh && cameraFresh;
        boolean positionValid = opticalValid;
        Cv10KitReport.HmdPose samplePose = sampleFresh ? sessionTransform.apply(sample.pose) : null;
        AtomicLong lastLog = right ? LAST_KIT_HAND_READ_RIGHT_NS : LAST_KIT_HAND_READ_LEFT_NS;
        long previousLog = lastLog.get();
        if (now - previousLog >= TimeUnit.SECONDS.toNanos(2)
                && lastLog.compareAndSet(previousLog, now)) {
            Log.i(
                    "Cv10KitInputProbe",
                    "readHand side="
                            + (right ? "R" : "L")
                            + " requested="
                            + requested
                            + " hidFresh="
                            + inputFresh
                            + " opticalValid="
                            + opticalValid
                            + " handState="
                            + handState
                            + " hand6Dof="
                            + hand6DofRequested
                            + " position="
                            + positionFilter.trackingState(now)
                            + " opticalAgeMs="
                            + (sample == null ? -1 : (now - sample.timeNs) / 1_000_000L));
        }
        if (!requested || !inputFresh) return 0;
        out[4] = 0;
        poseTimestamp[0] = 0;
        out[5] =
                (input.data.buttons & Cv10KitReport.Hand.CONFIRM) != 0 || input.data.trigger > 0
                        ? 1
                        : 0;
        out[6] = (input.data.buttons & Cv10KitReport.Hand.BACK) != 0 ? 1 : 0;
        if (out.length >= 17) {
            out[10] = Math.max(0, Math.min(1, input.data.trigger / 100));
            out[11] = Math.max(0, Math.min(1, input.data.grip / 100));
            // Vendor stick: X is right-positive, Y is stored with the screen convention
            // (1 - raw, down-positive), so publish it as OpenXR/Oculus Touch expect:
            // +1 right, +1 up.
            float x = 2 * input.data.stickX - 1;
            float y = 1 - 2 * input.data.stickY;
            float radius = (float) Math.hypot(x, y);
            float weight =
                    radius <= STICK_DEADZONE
                            ? 0
                            : (Math.min(1, radius) - STICK_DEADZONE)
                                    / ((1 - STICK_DEADZONE) * radius);
            out[12] = weight * x;
            out[13] = weight * y;
            out[14] = (input.data.buttons & Cv10KitReport.Hand.STICK_CLICK) != 0 ? 1 : 0;
            out[15] =
                    HomeGesture.update(
                                    right, (input.data.buttons & Cv10KitReport.Hand.HOME) != 0, now)
                            ? 1
                            : 0;
            out[16] = (input.data.buttons & Cv10KitReport.Hand.CONFIRM) != 0 ? 1 : 0;
        }
        if (poseTimestamp.length > 1) poseTimestamp[1] = 0;
        HandMotionGate motionGate = right ? rightMotionGate : leftMotionGate;
        boolean still = motionGate.update(input.data, now);
        boolean opticalUpdate = opticalValid && samplePose != null;
        TimedPose position =
                hand6DofRequested
                        ? (positionValid ? sample : (right ? rightHeldPose : leftHeldPose))
                        : null;
        Cv10KitReport.HmdPose displayPosition =
                position == sample
                        ? samplePose
                        : position != null && position.pose != null
                                ? sessionTransform.apply(position.pose)
                                : null;
        if (hand6DofRequested) {
            long opticalSequence = sample == null ? 0 : sample.opticalFrameSequence;
            positionFilter.update(
                    samplePose,
                    sample == null ? 0 : sample.timeNs,
                    opticalSequence,
                    handState,
                    now,
                    !still || !positionFilter.isTracked(now));
        } else if (still && positionFilter.have) {
            positionFilter.hold(now);
        }
        double[] traceQ3 = null;
        if (input.pointer != null) {
            HandPointer pointer = right ? liveRightPointer : liveLeftPointer;
            double[] fusedQ = null;
            if (hand6DofRequested && pointer != null) {
                // Prefer the official libctrl3dof.so AHRS output; PostureFusion's
                // correction quaternion maps it into the optical HMD frame. Fall
                // back to the HID IMU integrator only while the module is stale.
                double[] official = right ? rightThreeDofQ : leftThreeDofQ;
                long officialNs = right ? rightThreeDofNs : leftThreeDofNs;
                double[] q3e;
                if (official != null && now - officialNs < 500_000_000L) {
                    q3e = official;
                } else {
                    GyroPose.Rotation q3 = pointer.localOrientation();
                    q3e = new double[] {q3.x(), q3.y(), q3.z(), q3.w()};
                }
                traceQ3 = q3e;
                boolean opticalLock = opticalValid && samplePose != null;
                double[] q6 =
                        opticalLock
                                ? new double[] {
                                    samplePose.qx, samplePose.qy, samplePose.qz, samplePose.qw
                                }
                                : null;
                // State 1 has no new stereo frame sequence; use its host timestamp so
                // the fusion still sees a positive, monotonic sample identity.
                long opticalSequence =
                        sample == null
                                ? 0
                                : (sample.opticalFrameSequence > 0
                                        ? sample.opticalFrameSequence
                                        : sample.timeNs);
                fusedQ =
                        postureFusion.fusion(
                                right ? 1 : 0, q3e, q6, opticalSequence, opticalLock, still, now);
                AtomicLong fusionLog = right ? RIGHT_FUSION_LOGS : LEFT_FUSION_LOGS;
                long n = fusionLog.incrementAndGet();
                if (n % 250 == 0) {
                    Log.i(
                            "Cv10KitFusion",
                            (right ? "R" : "L")
                                    + " still="
                                    + still
                                    + " opticalUpdate="
                                    + opticalUpdate
                                    + " handState="
                                    + handState
                                    + " gyro=["
                                    + input.data.gx
                                    + ","
                                    + input.data.gy
                                    + ","
                                    + input.data.gz
                                    + "]"
                                    + " accel="
                                    + Math.sqrt(
                                            input.data.ax * input.data.ax
                                                    + input.data.ay * input.data.ay
                                                    + input.data.az * input.data.az)
                                    + " q3="
                                    + q3e[0]
                                    + ","
                                    + q3e[1]
                                    + ","
                                    + q3e[2]
                                    + ","
                                    + q3e[3]
                                    + " q6="
                                    + (q6 == null
                                            ? "null"
                                            : q6[0] + "," + q6[1] + "," + q6[2] + "," + q6[3])
                                    + " out="
                                    + fusedQ[0]
                                    + ","
                                    + fusedQ[1]
                                    + ","
                                    + fusedQ[2]
                                    + ","
                                    + fusedQ[3]);
                }
            }
            if (fusedQ != null) {
                // PostureFusion returns xyzw; native cv10_controller.c reads
                // values[0..3] directly into struct xrt_quat {x, y, z, w}.
                out[0] = (float) fusedQ[0];
                out[1] = (float) fusedQ[1];
                out[2] = (float) fusedQ[2];
                out[3] = (float) fusedQ[3];
            } else {
                var q = pointer != null ? pointer.orientation() : input.pointer.orientation();
                out[0] = (float) q.x();
                out[1] = (float) q.y();
                out[2] = (float) q.z();
                out[3] = (float) q.w();
            }
        } else if (samplePose != null) {
            Cv10KitReport.HmdPose pose = samplePose;
            out[0] = pose.qx;
            out[1] = pose.qy;
            out[2] = pose.qz;
            out[3] = pose.qw;
        }
        if (hand6DofRequested && positionFilter.hasPosition(now)) {
            synchronized (positionFilter) {
                positionFilter.predict(now, positionScratch);
            }
            boolean trackedPosition = positionFilter.isTracked(now);
            out[4] = trackedPosition ? 1 : 3;
            out[7] = positionScratch[0];
            out[8] = positionScratch[1];
            out[9] = positionScratch[2];
            // The official runtime does not extrapolate the controller position to
            // display time (GetCtrlPosture ignores its display-time argument and
            // only passes the HandSDK pose through), so keep the linear velocity
            // at zero. The SDK velocity is only logged for latency diagnostics.
            if (out.length >= 20) {
                out[17] = 0f;
                out[18] = 0f;
                out[19] = 0f;
            }
            // Timestamp the relation history with the real HandSDK pose time so the
            // native display-time extrapolation only covers the actual pose age.
            poseTimestamp[0] =
                    trackedPosition && sample != null && sample.timeNs > 0 ? sample.timeNs : now;
        } else if (!hand6DofRequested
                && displayPosition != null
                && position != null
                && now - position.timeNs <= KIT_POSITION_HOLD_NS) {
            out[4] = 1;
            out[7] = displayPosition.x;
            out[8] = displayPosition.y;
            out[9] = displayPosition.z;
            poseTimestamp[0] = now;
        } else if (input.pointer != null) {
            out[4] = hand6DofRequested ? 0 : 2;
            out[7] = input.pointer.epoch();
            out[8] = HandHeight.meters();
            poseTimestamp[0] = now;
        } else {
            out[4] = 0;
            poseTimestamp[0] = now;
        }
        maybeLogHandTrace(
                right,
                input,
                sample,
                samplePose,
                handState,
                opticalValid,
                still,
                traceQ3,
                out,
                now,
                positionFilter);
        return input.arrivalNs;
    }

    private static void maybeLogHandTrace(
            boolean right,
            HandInput input,
            TimedPose sample,
            Cv10KitReport.HmdPose samplePose,
            int handState,
            boolean opticalValid,
            boolean still,
            double[] q3,
            float[] out,
            long now,
            HandPositionFilter filter) {
        AtomicLong last = right ? RIGHT_TRACE_LOGS_NS : LEFT_TRACE_LOGS_NS;
        long previous = last.get();
        if (now - previous < 250_000_000L) return;
        if (!last.compareAndSet(previous, now)) return;
        double gyro =
                Math.sqrt(
                        input.data.gx * input.data.gx
                                + input.data.gy * input.data.gy
                                + input.data.gz * input.data.gz);
        double accel =
                Math.sqrt(
                        input.data.ax * input.data.ax
                                + input.data.ay * input.data.ay
                                + input.data.az * input.data.az);
        StringBuilder sb = new StringBuilder(240);
        sb.append(right ? "R" : "L")
                .append(" hs=")
                .append(handState)
                .append(" opt=")
                .append(opticalValid)
                .append(" pos=")
                .append(filter.trackingState(now))
                .append(" still=")
                .append(still)
                .append(" gyro=")
                .append(fmt2(gyro))
                .append(" acc=")
                .append(fmt2(accel))
                .append(" rawAgeMs=")
                .append(sample == null ? -1 : (now - sample.timeNs) / 1_000_000L)
                .append(" rawState=")
                .append(sample == null ? -1 : sample.state)
                .append(" rawSeq=")
                .append(sample == null ? 0 : sample.opticalFrameSequence)
                .append(" rawP=")
                .append(
                        samplePose == null
                                ? "null"
                                : fmt3(samplePose.x, samplePose.y, samplePose.z))
                .append(" rawQ=")
                .append(
                        samplePose == null
                                ? "null"
                                : fmt4(samplePose.qx, samplePose.qy, samplePose.qz, samplePose.qw))
                .append(" outQ=")
                .append(fmt4(out[0], out[1], out[2], out[3]))
                .append(" flag=")
                .append((int) out[4])
                .append(" outP=")
                .append(fmt3(out[7], out[8], out[9]));
        if (out.length >= 20) sb.append(" vel=").append(fmt3(out[17], out[18], out[19]));
        if (q3 != null) sb.append(" q3=").append(fmt4(q3[0], q3[1], q3[2], q3[3]));
        Log.i("Cv10HandTrace", sb.toString());
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || STOP.equals(intent.getAction())) {
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        if (worker != null) return START_NOT_STICKY;
        sessionHeadAnchor = null;
        sessionTransform = Cv10KitReport.HmdPose.Transform.IDENTITY;
        sessionRebasePending = false;
        HandHeight.load(this);
        try {
            if (trackingWorker != null)
                throw new IOException("Wait for the previous locator session to close.");
            UsbDevice device = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
            UsbManager usb = getSystemService(UsbManager.class);
            if (usb != null && device == null) {
                for (UsbDevice candidate : usb.getDeviceList().values()) {
                    if (candidate.getVendorId() == Cv10KitReport.VENDOR_ID
                            && candidate.getProductId() == Cv10KitReport.PRODUCT_ID) {
                        device = candidate;
                        break;
                    }
                }
            }
            if (device == null
                    || usb == null
                    || device.getVendorId() != Cv10KitReport.VENDOR_ID
                    || device.getProductId() != Cv10KitReport.PRODUCT_ID
                    || !usb.hasPermission(device)) {
                throw new IOException("Android USB permission is required for the locator.");
            }
            final UsbDevice kit = device;
            status = "Starting Huawei tracking…";
            // The merged switches are the single source of truth: the kit page
            // and the launcher dialog both write them, and the native driver
            // reads the same value through pure3DofRequested().
            boolean pure3Dof = !Cv10ControllerRoles.headSixDofEnabled(this);
            boolean kitExcluded = Cv10ControllerRoles.kitControllersExcluded(this);
            // The optical hand template needs physical hand controllers, so a
            // hand served by the kit keeps the official 6DoF path only while
            // the controller mode says so.
            boolean hands = !kitExcluded && Cv10KitHands.configured(this);
            boolean hand6Dof = hands && !pure3Dof && Cv10ControllerRoles.kitHandSixDofEnabled(this);
            eyeHeight =
                    getSharedPreferences("cv10_simulation", MODE_PRIVATE)
                            .getFloat("height", DEFAULT_EYE_HEIGHT_M);
            if (eyeHeight < 0.50f || eyeHeight > 2.50f) eyeHeight = DEFAULT_EYE_HEIGHT_M;
            pure3DofRequested = pure3Dof;
            handSdkRequested = hands && !pure3Dof;
            hand6DofRequested = hand6Dof;
            showNotification();
            worker =
                    new Thread(
                            () -> runTracking(usb, kit, hands, hand6Dof, pure3Dof),
                            "CV10 official tracking");
            trackingWorker = worker;
            worker.start();
        } catch (IOException | RuntimeException failure) {
            status = "OpenXR locator tracking failed: " + failure.getMessage();
            stopSelf(startId);
        }
        return START_NOT_STICKY;
    }

    private void showNotification() {
        NotificationManager notifications = getSystemService(NotificationManager.class);
        notifications.createNotificationChannel(
                new NotificationChannel(
                        CHANNEL, "CV10 6DoF locator", NotificationManager.IMPORTANCE_LOW));
        PendingIntent stop =
                PendingIntent.getService(
                        this,
                        0,
                        new Intent(this, Cv10KitTrackingService.class).setAction(STOP),
                        PendingIntent.FLAG_IMMUTABLE);
        Notification notification =
                new Notification.Builder(this, CHANNEL)
                        .setSmallIcon(getApplicationInfo().icon)
                        .setContentTitle("CV10 6DoF locator")
                        .setContentText("Official Huawei SLAM and HandSDK tracking is active.")
                        .setOngoing(true)
                        .addAction(new Notification.Action.Builder(null, "Stop", stop).build())
                        .build();
        if (Build.VERSION.SDK_INT >= 30) {
            startForeground(
                    NOTIFICATION,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        } else {
            startForeground(NOTIFICATION, notification);
        }
    }

    private static UsbDevice findLocator(UsbManager usb) {
        if (usb == null) return null;
        for (UsbDevice candidate : usb.getDeviceList().values()) {
            if (candidate.getVendorId() == Cv10KitReport.VENDOR_ID
                    && candidate.getProductId() == Cv10KitReport.PRODUCT_ID) return candidate;
        }
        return null;
    }

    private void runTracking(
            UsbManager usb,
            UsbDevice device,
            boolean useHands,
            boolean hand6Dof,
            boolean pure3Dof) {
        Thread job = Thread.currentThread();
        Log.i(
                "CV10_6DOF_PROBE",
                "tracking route: pure3Dof="
                        + pure3Dof
                        + " officialHuawei="
                        + !pure3Dof
                        + " handSdk="
                        + (useHands && !pure3Dof)
                        + " hand6Dof="
                        + hand6Dof
                        + " parallax=false");
        try {
            if (pure3Dof) {
                status = "纯 3DoF · 头部与手柄均使用官方 IMU";
                runPure3DofTracking(job, usb, device);
                return;
            }
            status =
                    useHands
                            ? (hand6Dof
                                    ? "官方 Huawei SDK 正在启动头部与手柄 6DoF…"
                                    : "官方 Huawei SDK 正在启动头部 6DoF 与手柄 3DoF…")
                            : "官方 Huawei SDK 正在启动头部 6DoF…";
            boolean requestedUseHands = useHands;
            boolean requestedHand6Dof = hand6Dof;
            int reopenAttempts = 0;
            long lastHandWakeUpgradeNs = 0;
            while (!job.isInterrupted()) {
                // After a replug the UsbDevice object captured at start is stale
                // and openDevice() returns null. Always resolve the current
                // enumeration before reopening the locator.
                UsbDevice current = findLocator(usb);
                if (current == null) {
                    // Unplugged: opening the stale handle can only fail, so just wait.
                    status = "等待定位器重新接入…";
                    if (sessionHeadAnchor == null) {
                        latest = null;
                        clearHands();
                    }
                    Thread.sleep(1_000);
                    continue;
                }
                device = current;
                try {
                    runHuaweiTracking(
                            job,
                            usb,
                            device,
                            useHands,
                            hand6Dof,
                            requestedUseHands,
                            lastHandWakeUpgradeNs);
                    break;
                } catch (HandCalibrationAwakeException awake) {
                    lastHandWakeUpgradeNs = System.nanoTime();
                    handSdkRequested = requestedUseHands;
                    hand6DofRequested = requestedHand6Dof;
                    useHands = requestedUseHands;
                    hand6Dof = requestedHand6Dof;
                    Log.i(
                            "CV10_6DOF_PROBE",
                            "Controllers awake on HID; reopening tracking session to load HandSDK"
                                    + " 6DoF");
                } catch (SlamPoseTimeoutException timeout) {
                    reopenAttempts++;
                    long backoffMs = Math.min(5_000L, 500L * reopenAttempts);
                    status = "官方 SLAM 连续无有效位姿，正在重开会话 " + reopenAttempts;
                    Log.w("Cv10KitSlamProbe", status);
                    useHands = requestedUseHands;
                    hand6Dof = requestedHand6Dof;
                    handSdkRequested = requestedUseHands;
                    hand6DofRequested = requestedHand6Dof;
                    Thread.sleep(backoffMs);
                } catch (IOException failure) {
                    if (job.isInterrupted()) break;
                    reopenAttempts++;
                    long backoffMs = Math.min(5_000L, 500L * reopenAttempts);
                    status = "Official tracking input interrupted; retrying " + reopenAttempts;
                    Log.w("CV10_6DOF_PROBE", status + ": " + failure.getMessage());
                    // Retry controller calibration on reconnects when originally requested.
                    useHands = requestedUseHands;
                    hand6Dof = requestedHand6Dof;
                    handSdkRequested = requestedUseHands;
                    hand6DofRequested = requestedHand6Dof;
                    UsbDevice fresh = findLocator(usb);
                    if (fresh == null) continue;
                    if (!usb.hasPermission(fresh)) {
                        requestUsbPermission(Cv10KitTrackingService.this, usb, fresh);
                        status = "等待 USB 权限确认…";
                        Thread.sleep(1_000);
                        continue;
                    }
                    device = fresh;
                    Thread.sleep(backoffMs);
                }
            }
        } catch (InterruptedException stopped) {
            job.interrupt();
        } catch (IOException | RuntimeException | LinkageError failure) {
            if (!job.isInterrupted()) {
                status = "Official Huawei tracking failed: " + failure.getMessage();
                Log.e("CV10_6DOF_PROBE", "tracking failed: " + failure.getMessage(), failure);
            }
        } finally {
            liveLeftPointer = null;
            liveRightPointer = null;
            latest = null;
            latestRawHead = null;
            pure3DofRequested = false;
            clearHands();
            main.post(
                    () -> {
                        if (trackingWorker == job) trackingWorker = null;
                        if (worker == job) {
                            worker = null;
                            stopSelf();
                        }
                    });
        }
    }

    private void runPure3DofTracking(Thread job, UsbManager usb, UsbDevice device)
            throws IOException, InterruptedException {
        HandPointer leftPointer = new HandPointer(false);
        HandPointer rightPointer = new HandPointer(true);
        liveLeftPointer = leftPointer;
        liveRightPointer = rightPointer;
        latest = null;
        clearHands();
        long lastHidArrival = System.nanoTime();
        long nextStatus = lastHidArrival;
        long rawReportCount = 0, leftTickCount = 0, rightTickCount = 0;
        String rawLeft = "none", rawRight = "none";
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY);
        Thread cameraKeepAlive =
                new Thread(
                        () -> {
                            try {
                                // The locator firmware only clocks the controller IMUs while its
                                // UVC
                                // stream is committed. Keep that stream powered but discard every
                                // frame: no SLAM, no camera pose, no 6DoF tracking is performed
                                // here.
                                Cv10KitStereoSource.stream(usb, device, frame -> {}, ns -> true);
                            } catch (IOException | RuntimeException failure) {
                                Log.w(
                                        "CV10_6DOF_PROBE",
                                        "pure 3DoF camera keepalive failed: "
                                                + failure.getMessage());
                            }
                        },
                        "CV10 pure 3DoF camera keepalive");
        cameraKeepAlive.start();
        try (Cv10KitHid hid = Cv10KitHid.open(usb, device)) {
            try {
                // Keep the HID locator stream in its normal 15/30 fps schedule. The
                // UVC keepalive above supplies the sensor clock for controller IMU.
                hid.setCameraMode(0);
            } catch (IOException modeFailure) {
                Log.w(
                        "CV10_6DOF_PROBE",
                        "pure 3DoF locator mode init skipped: " + modeFailure.getMessage());
            }
            try {
                hid.startAsyncRing();
            } catch (IOException ringFailure) {
                Log.w(
                        "Cv10KitHid",
                        "async interrupt ring unavailable, using UsbRequest: "
                                + ringFailure.getMessage());
            }
            while (!job.isInterrupted()) {
                byte[] report = hid.read(50);
                long arrival = System.nanoTime();
                if (report != null) {
                    leftInput = handInput(report, false, arrival, leftInput, leftPointer);
                    rightInput = handInput(report, true, arrival, rightInput, rightPointer);
                    lastHidArrival = arrival;
                    Cv10KitReport.Hand left = Cv10KitReport.hand(report, false);
                    Cv10KitReport.Hand right = Cv10KitReport.hand(report, true);
                    rawLeft = handSummary(left);
                    rawRight = handSummary(right);
                    rawReportCount++;
                    if (left != null) leftTickCount++;
                    if (right != null) rightTickCount++;
                }
                if (arrival - lastHidArrival > INPUT_TIMEOUT_NS) {
                    throw new IOException("Timed out waiting for locator HID input.");
                }
                if (arrival >= nextStatus) {
                    nextStatus = arrival + TimeUnit.SECONDS.toNanos(2);
                    Cv10ControllerLauncherInput.publishKitBattery(
                            this, batteryOf(leftInput, arrival), batteryOf(rightInput, arrival));
                    status = "纯 3DoF · 头部与手柄 IMU（不处理摄像头 / 无 SLAM）";
                    Log.i(
                            "Cv10HandSdkProbe",
                            "pure 3DoF HID left="
                                    + fresh(leftInput, arrival)
                                    + " right="
                                    + fresh(rightInput, arrival)
                                    + " rawL="
                                    + rawLeft
                                    + " rawR="
                                    + rawRight
                                    + " reports="
                                    + rawReportCount
                                    + " ticksL="
                                    + leftTickCount
                                    + " ticksR="
                                    + rightTickCount
                                    + " batteryL="
                                    + batteryOf(leftInput, arrival)
                                    + " batteryR="
                                    + batteryOf(rightInput, arrival));
                }
            }
        } finally {
            cameraKeepAlive.interrupt();
            try {
                cameraKeepAlive.join(1000);
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static String handSummary(Cv10KitReport.Hand hand) {
        return hand == null
                ? "invalid"
                : "ticks="
                        + hand.clockTicks
                        + ",buttons=0x"
                        + Integer.toHexString(hand.buttons)
                        + ",battery="
                        + hand.batteryField;
    }

    private void runHuaweiTracking(
            Thread job,
            UsbManager usb,
            UsbDevice device,
            boolean useHands,
            boolean hand6Dof,
            boolean wantHandsOnWake,
            long lastHandWakeUpgradeNs)
            throws IOException, InterruptedException {
        // Preserve the last world pose while an automatic SLAM reopen is in progress.
        // The native head driver holds this pose and continues applying live IMU rotation.
        if (sessionHeadAnchor == null) {
            latest = null;
            clearHands();
        }
        sessionTransform = Cv10KitReport.HmdPose.Transform.IDENTITY;
        sessionRebasePending = sessionHeadAnchor != null;
        try (Cv10KitHid hid = Cv10KitHid.open(usb, device)) {
            try {
                // Ensure OV580 camera exposure schedule is ABB (0: 15 fps SLAM + 30 fps controller)
                // and controller IR tracking LEDs are enabled (SetHandleLight(1)).
                hid.setCameraMode(0);
                hid.setHandleLight(useHands ? 1 : 0);
            } catch (IOException modeFailure) {
                Log.w("CV10_6DOF_PROBE", "locator mode init skipped: " + modeFailure.getMessage());
            }
            Cv10KitCalibration.Calibration locator =
                    Cv10KitCalibration.read(hid, Cv10KitCalibration.Component.LOCATOR);
            if (locator == null)
                throw new IOException("The locator did not supply SLAM calibration.");
            Cv10KitCalibration.CameraCalibration[] cameras =
                    Cv10KitCalibration.locatorCameras(locator.data);
            Cv10KitCalibration.ImuCalibration imu = Cv10KitCalibration.locatorImu(locator.data);
            for (int i = 0; i < cameras.length; i++) {
                Cv10KitCalibration.CameraCalibration c = cameras[i];
                Log.i(
                        "Cv10Calibration",
                        "camera"
                                + i
                                + " "
                                + c.width
                                + "x"
                                + c.height
                                + " fps="
                                + c.framesPerSecond
                                + " roll="
                                + c.rollingMode
                                + " readout="
                                + c.readoutSeconds
                                + " exposureShift="
                                + c.exposureShiftSeconds
                                + " camToImuDelay="
                                + c.cameraToImuDelaySeconds
                                + " intrinsics="
                                + java.util.Arrays.toString(c.intrinsics)
                                + " distortionMode="
                                + c.distortionMode
                                + " distortion="
                                + java.util.Arrays.toString(c.distortion)
                                + " autofocusComp="
                                + java.util.Arrays.toString(c.autofocusCompensation)
                                + " undistortionMode="
                                + c.undistortionMode
                                + " tbc="
                                + java.util.Arrays.toString(c.tbc)
                                + " tcm="
                                + java.util.Arrays.toString(c.tcm));
            }
            Log.i(
                    "Cv10Calibration",
                    "locatorImu gyroHz="
                            + imu.gyroHz
                            + " accelHz="
                            + imu.accelHz
                            + " compensation="
                            + imu.needsCompensation);
            byte[] parameters = Cv10KitSlamParameters.encode(cameras, imu);
            byte[] handsParameters = null;
            Cv10KitCalibration.HandCalibration leftCalibration = null, rightCalibration = null;
            if (useHands) {
                byte[] template = Cv10KitHands.template(this);
                File cacheDir = Cv10KitHands.directory(this);
                IOException unavailableHandCalibration = null;
                for (int attempt = 1; attempt <= 3 && handsParameters == null; attempt++) {
                    try {
                        Cv10KitCalibration.HandCalibration left =
                                readHandCalibration(
                                        hid,
                                        cacheDir,
                                        Cv10KitCalibration.Component.LEFT,
                                        attempt == 3);
                        Cv10KitCalibration.HandCalibration right =
                                readHandCalibration(
                                        hid,
                                        cacheDir,
                                        Cv10KitCalibration.Component.RIGHT,
                                        attempt == 3);
                        // Validate the encoded parameters inside the retry loop: a flaky
                        // multi-chunk reply can parse but contain non-finite values, and
                        // that must not permanently downgrade the session to 3DoF.
                        byte[] candidate =
                                Cv10KitHandParameters.encode(
                                        template, parameters, cameras[0], imu, left, right);
                        logHandCalibration("left", left);
                        logHandCalibration("right", right);
                        handsParameters = candidate;
                        leftCalibration = left;
                        rightCalibration = right;
                    } catch (IOException failure) {
                        unavailableHandCalibration = failure;
                        Log.w(
                                "CV10_6DOF_PROBE",
                                "hand calibration attempt "
                                        + attempt
                                        + " failed: "
                                        + failure.getMessage());
                        Thread.sleep(100);
                    }
                }
                if (handsParameters == null) {
                    // A sleeping/unavailable hand must not block head SLAM or locator HID input.
                    Log.w(
                            "CV10_6DOF_PROBE",
                            "HandSDK calibration unavailable; keeping head SLAM and HID hands: "
                                    + (unavailableHandCalibration == null
                                            ? "unknown"
                                            : unavailableHandCalibration.getMessage()));
                    useHands = false;
                    hand6Dof = false;
                    handSdkRequested = false;
                    hand6DofRequested = false;
                }
            }
            try (Cv10KitSlam slam = new Cv10KitSlam(this, parameters);
                    Cv10KitHands hands = useHands ? new Cv10KitHands(this, handsParameters) : null;
                    Cv10KitThreeDof threeDof = openThreeDof(leftCalibration, rightCalibration)) {
                status =
                        hands == null
                                ? "官方 SLAM 已加载 · 等待头部 6DoF"
                                : hand6Dof
                                        ? "官方 SLAM 与 HandSDK 已加载 · 等待手柄 6DoF"
                                        : "官方 SLAM 与 HandSDK 已加载 · 手柄先使用 3DoF 模拟手臂";
                if (hands == null) status += "\n手柄休眠中（按键唤醒后自动启用 6DoF）";
                if (threeDof != null) status += "\n官方 libctrl3dof.so 3DoF 已加载";
                activeThreeDof = threeDof;
                try {
                    track(
                            hid,
                            slam,
                            hands,
                            hand6Dof,
                            wantHandsOnWake && hands == null,
                            lastHandWakeUpgradeNs,
                            usb,
                            device);
                } finally {
                    activeThreeDof = null;
                }
            }
        }
    }

    private Cv10KitThreeDof openThreeDof(
            Cv10KitCalibration.HandCalibration left, Cv10KitCalibration.HandCalibration right) {
        File library = new File(Cv10KitHands.directory(this), "libctrl3dof.so");
        if (!library.isFile()) {
            Log.w("Cv10Kit3Dof", "libctrl3dof.so not installed: " + library.getAbsolutePath());
            return null;
        }
        try {
            byte[] config = Cv10KitHandParameters.encodeThreeDof(left, right);
            Cv10KitThreeDof threeDof = new Cv10KitThreeDof(library, config);
            Log.i("Cv10Kit3Dof", "official libctrl3dof.so opened cal=" + (left != null));
            return threeDof;
        } catch (IOException failure) {
            Log.w("Cv10Kit3Dof", "open failed: " + failure.getMessage());
            return null;
        }
    }

    private static Cv10KitCalibration.HandCalibration readHandCalibration(
            Cv10KitHid hid,
            File cacheDir,
            Cv10KitCalibration.Component side,
            boolean allowCachedFallback)
            throws IOException, InterruptedException {
        Cv10KitCalibration.Calibration data = Cv10KitCalibration.read(hid, side);
        if (data != null) {
            Cv10KitCalibration.HandCalibration parsed = Cv10KitCalibration.hand(data.data);
            Cv10KitCalibration.saveCached(cacheDir, side, data);
            return parsed;
        }
        if (allowCachedFallback) {
            Cv10KitCalibration.Calibration cached = Cv10KitCalibration.loadCached(cacheDir, side);
            if (cached != null) {
                Cv10KitCalibration.HandCalibration parsed = Cv10KitCalibration.hand(cached.data);
                Log.i(
                        "Cv10Calibration",
                        "loaded cached calibration for sleeping " + side.filename + " controller");
                return parsed;
            }
        }
        throw new IOException("Calibration unavailable for the " + side.filename + " controller.");
    }

    private static void logHandCalibration(String side, Cv10KitCalibration.HandCalibration hand) {
        StringBuilder leds = new StringBuilder();
        for (double[] led : hand.ledPositions) {
            if (leds.length() > 0) leds.append(';');
            leds.append(led[0]).append(',').append(led[1]).append(',').append(led[2]);
        }
        Log.i(
                "Cv10Calibration",
                side
                        + " imuToHandle="
                        + java.util.Arrays.toString(hand.imuToHandle)
                        + " camToImuDelay="
                        + hand.cameraToImuDelaySeconds
                        + " gyroHz="
                        + hand.imu.gyroHz
                        + " accelHz="
                        + hand.imu.accelHz
                        + " leds="
                        + leds);
    }

    private void track(
            Cv10KitHid hid,
            Cv10KitSlam slam,
            Cv10KitHands hands,
            boolean hand6Dof,
            boolean upgradeOnControllerWake,
            long lastHandWakeUpgradeNs,
            UsbManager usb,
            UsbDevice device)
            throws IOException {
        long lastHidArrival = System.nanoTime();
        long trackStartNs = lastHidArrival;
        long lastImu = 0, offset = 0, lastPoseTime = 0, lastPosePoll = 0;
        long lastHandInput = 0;
        long lastThreeDofQueryHost = 0;
        long nextStatus = lastHidArrival;
        long lastPerfNs = lastHidArrival;
        long lastPerfVideoFrames = 0;
        long lastPerfPoseQueries = HAND_POSE_QUERIES.get();
        long lastPerfPoseResults = HAND_POSE_RESULTS.get();
        long lastPerfOpticalFrames = HAND_OPTICAL_FRAME_SEQUENCE.get();
        // Start the initial SLAM timeout at the first stereo frame actually pushed
        // to SLAM, not at track() start: HandSDK calibration/SNPE load and UVC
        // capture startup can take well over the old 8 s window.
        AtomicLong firstSlamFrameNs = new AtomicLong();
        AtomicLong lastHandInputClock = new AtomicLong();
        AtomicLong clockOffset = new AtomicLong();
        AtomicReference<Throwable> workerError = new AtomicReference<>();
        long lastValidPoseNs = 0;
        int rawHandDiagnostics = 0;
        byte[] poseBuffer = new byte[Cv10KitReport.HeadPose.BYTES];
        HeadVelocity headVelocity = new HeadVelocity();
        ByteBuffer handOutput =
                hands == null
                        ? null
                        : ByteBuffer.allocate(2 * Cv10KitReport.HAND_POSE_BYTES)
                                .order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer threeDofOutput =
                activeThreeDof == null
                        ? null
                        : ByteBuffer.allocate(2 * Cv10KitReport.HAND_POSE_BYTES)
                                .order(ByteOrder.LITTLE_ENDIAN);
        // Pre-allocate a fixed pool of StereoFrame buffers (~3.6 MB total) so 45 fps
        // UVC stereo ingest creates zero 614 KB Large Object Space allocations and never
        // triggers 40-110 ms ART concurrent mark-compact GC pauses during rendering.
        ArrayBlockingQueue<Cv10KitReport.StereoFrame> stereoPool = new ArrayBlockingQueue<>(6);
        for (int i = 0; i < 6; i++) stereoPool.add(new Cv10KitReport.StereoFrame(stereoPool));
        ArrayBlockingQueue<Cv10KitReport.StereoFrame> slamFrames = new ArrayBlockingQueue<>(2);
        ArrayBlockingQueue<Cv10KitReport.StereoFrame> handFrames =
                hands != null && hand6Dof ? new ArrayBlockingQueue<>(2) : null;
        AtomicLong imuClock = new AtomicLong();
        AtomicLong imuArrival = new AtomicLong(lastHidArrival);
        AtomicLong videoFrames = new AtomicLong();
        AtomicLong lastStereoDeviceNs = new AtomicLong();
        AtomicLong maximumStereoGapNs = new AtomicLong();
        AtomicLong lastClockRejectLog = new AtomicLong();
        AtomicReference<Throwable> videoError = new AtomicReference<>();
        HandPointer leftPointer = new HandPointer(false);
        HandPointer rightPointer = new HandPointer(true);
        leftPointer.setAbsolute(hand6Dof);
        rightPointer.setAbsolute(hand6Dof);
        liveLeftPointer = leftPointer;
        liveRightPointer = rightPointer;
        videoFailure = null;

        // Keep the 1000 Hz HID IMU thread strictly free of 614 KB stereo copies and
        // HandSDK queries so neither head SLAM nor HandSDK ever loses IMU samples.
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY);
        try {
            hid.startAsyncRing();
        } catch (IOException ringFailure) {
            Log.w(
                    "Cv10KitHid",
                    "async interrupt ring unavailable, using UsbRequest: "
                            + ringFailure.getMessage());
        }

        Thread slamConsumer =
                new Thread(
                        () -> {
                            android.os.Process.setThreadPriority(
                                    android.os.Process.THREAD_PRIORITY_DISPLAY);
                            try {
                                while (!Thread.currentThread().isInterrupted()) {
                                    Cv10KitReport.StereoFrame frame = slamFrames.take();
                                    try {
                                        slam.push(frame);
                                        firstSlamFrameNs.compareAndSet(0, System.nanoTime());
                                    } finally {
                                        frame.release();
                                    }
                                }
                            } catch (InterruptedException ignored) {
                                Thread.currentThread().interrupt();
                            } catch (Throwable failure) {
                                workerError.compareAndSet(null, failure);
                            }
                        },
                        "CV10 SLAM frames");
        slamConsumer.start();

        Thread handConsumer =
                (hands == null || handFrames == null)
                        ? null
                        : new Thread(
                                () -> {
                                    android.os.Process.setThreadPriority(
                                            android.os.Process.THREAD_PRIORITY_DISPLAY);
                                    long lastPollNs = 0;
                                    long lastQueryHostNs = 0;
                                    try {
                                        while (!Thread.currentThread().isInterrupted()) {
                                            Cv10KitReport.StereoFrame frame =
                                                    handFrames.poll(5, TimeUnit.MILLISECONDS);
                                            if (frame != null) {
                                                // Drain to newest if another arrived, pushing each
                                                // in order while keeping latency low.
                                                try {
                                                    if (hands.push(frame)) {
                                                        HAND_OPTICAL_FRAME_SEQUENCE
                                                                .incrementAndGet();
                                                        HAND_OPTICAL_FRAME_HOST_NS.set(
                                                                System.nanoTime());
                                                    }
                                                } finally {
                                                    frame.release();
                                                }
                                                while ((frame = handFrames.poll()) != null) {
                                                    try {
                                                        if (hands.push(frame)) {
                                                            HAND_OPTICAL_FRAME_SEQUENCE
                                                                    .incrementAndGet();
                                                            HAND_OPTICAL_FRAME_HOST_NS.set(
                                                                    System.nanoTime());
                                                        }
                                                    } finally {
                                                        frame.release();
                                                    }
                                                }
                                            }
                                            long imuNs = imuClock.get();
                                            if (imuNs != 0) {
                                                long now = System.nanoTime();
                                                // Match OEM VCtrlThread::GetPosture: query with the
                                                // latest controller/head
                                                // device timestamp at display cadence (~180 Hz max,
                                                // 5 ms spacing) so
                                                // libVR6Dof's IMU-predicted display pose updates
                                                // smoothly between 30 Hz frames.
                                                long handQueryNs =
                                                        Math.max(imuNs, lastHandInputClock.get());
                                                if (handQueryNs > lastPollNs
                                                        && now - lastQueryHostNs >= 5_000_000L) {
                                                    lastQueryHostNs = now;
                                                    long currentOffset = clockOffset.get();
                                                    HAND_POSE_QUERIES.incrementAndGet();
                                                    boolean queried =
                                                            readHandFrame(
                                                                    hands,
                                                                    handOutput,
                                                                    handQueryNs,
                                                                    currentOffset);
                                                    if (!queried && handQueryNs != imuNs) {
                                                        HAND_POSE_QUERIES.incrementAndGet();
                                                        readHandFrame(
                                                                hands,
                                                                handOutput,
                                                                imuNs,
                                                                currentOffset);
                                                    }
                                                    lastPollNs = handQueryNs;
                                                }
                                            }
                                        }
                                    } catch (InterruptedException ignored) {
                                        Thread.currentThread().interrupt();
                                    } catch (Throwable failure) {
                                        workerError.compareAndSet(null, failure);
                                    }
                                },
                                "CV10 Hand frames");
        if (handConsumer != null) handConsumer.start();

        Thread video =
                new Thread(
                        () -> {
                            android.os.Process.setThreadPriority(
                                    android.os.Process.THREAD_PRIORITY_URGENT_AUDIO);
                            try {
                                Cv10KitStereoSource.stream(
                                        usb,
                                        device,
                                        bytes -> {
                                            // Reuse a pooled StereoFrame and split planes once via
                                            // arraycopy so
                                            // steady-state 45 fps stereo ingest allocates zero heap
                                            // buffers.
                                            Cv10KitReport.StereoFrame pooled = stereoPool.poll();
                                            if (pooled == null) {
                                                // Drop oldest queued frames to reclaim a pooled
                                                // buffer rather than allocating LOS.
                                                if (handFrames != null) {
                                                    Cv10KitReport.StereoFrame evicted =
                                                            handFrames.poll();
                                                    if (evicted != null) evicted.release();
                                                }
                                                pooled = stereoPool.poll();
                                                if (pooled == null) {
                                                    Cv10KitReport.StereoFrame evicted =
                                                            slamFrames.poll();
                                                    if (evicted != null) evicted.release();
                                                    pooled = stereoPool.poll();
                                                }
                                                if (pooled == null) return;
                                            }
                                            Cv10KitReport.StereoFrame frame =
                                                    Cv10KitReport.stereoInto(bytes, pooled);
                                            if (frame == null) {
                                                stereoPool.offer(pooled);
                                                return;
                                            }
                                            boolean sendHand = hands != null && handFrames != null;
                                            boolean sendSlam = frame.frame.frameMarker == 0;
                                            int refCount = (sendHand ? 1 : 0) + (sendSlam ? 1 : 0);
                                            if (refCount == 0) {
                                                stereoPool.offer(pooled);
                                                return;
                                            }
                                            frame.resetRefs(refCount);
                                            if (sendHand) {
                                                if (!handFrames.offer(frame)) {
                                                    Cv10KitReport.StereoFrame evicted =
                                                            handFrames.poll();
                                                    if (evicted != null) evicted.release();
                                                    if (!handFrames.offer(frame)) frame.release();
                                                }
                                            }
                                            if (sendSlam) {
                                                videoFrames.incrementAndGet();
                                                long previousFrameNs =
                                                        lastStereoDeviceNs.getAndSet(
                                                                frame.frame.deviceNs);
                                                long frameGapNs =
                                                        frame.frame.deviceNs - previousFrameNs;
                                                if (previousFrameNs > 0 && frameGapNs > 0) {
                                                    long maximum;
                                                    do {
                                                        maximum = maximumStereoGapNs.get();
                                                        if (frameGapNs <= maximum) break;
                                                    } while (!maximumStereoGapNs.compareAndSet(
                                                            maximum, frameGapNs));
                                                }
                                                if (!slamFrames.offer(frame)) {
                                                    Cv10KitReport.StereoFrame evicted =
                                                            slamFrames.poll();
                                                    if (evicted != null) evicted.release();
                                                    if (!slamFrames.offer(frame)) frame.release();
                                                }
                                            }
                                        },
                                        timestamp -> {
                                            long imu = imuClock.get();
                                            boolean accepted =
                                                    imu != 0
                                                            && timestamp >= imu - MAX_CAMERA_LAG_NS
                                                            && timestamp
                                                                    <= imu + MAX_CAMERA_LEAD_NS;
                                            if (!accepted) {
                                                long nowLog = System.nanoTime();
                                                long previousLog = lastClockRejectLog.get();
                                                if (nowLog - previousLog >= 2_000_000_000L
                                                        && lastClockRejectLog.compareAndSet(
                                                                previousLog, nowLog)) {
                                                    Log.i(
                                                            "Cv10KitStereo",
                                                            "clock reject cam_ns="
                                                                    + timestamp
                                                                    + " imu_ns="
                                                                    + imu
                                                                    + " delta_ms="
                                                                    + ((timestamp - imu)
                                                                            / 1_000_000L));
                                                }
                                            }
                                            return accepted;
                                        });
                            } catch (Throwable failure) {
                                videoError.compareAndSet(null, failure);
                                videoFailure =
                                        failure.getMessage() == null
                                                ? failure.toString()
                                                : failure.getMessage();
                                Log.w(
                                        "CV10_6DOF_PROBE",
                                        "official UVC stream stopped: " + videoFailure);
                            }
                        },
                        "CV10 official UVC");
        video.start();

        try {
            while (!Thread.currentThread().isInterrupted()) {
                Throwable videoFailure = videoError.get();
                if (videoFailure != null) {
                    throw new IOException(
                            "Official CV10 stereo stream failed: " + videoFailure.getMessage(),
                            videoFailure);
                }
                Throwable consumerFailure = workerError.get();
                if (consumerFailure != null) {
                    throw new IOException(
                            "Official CV10 frame consumer failed: " + consumerFailure.getMessage(),
                            consumerFailure);
                }

                byte[] report = hid.read(50);
                long arrival = System.nanoTime();
                boolean handSampleUpdated = false;
                if (report != null) {
                    HandInput prevLeft = leftInput;
                    HandInput prevRight = rightInput;
                    leftInput = updateHand(hands, report, false, arrival, leftInput, leftPointer);
                    rightInput = updateHand(hands, report, true, arrival, rightInput, rightPointer);
                    handSampleUpdated = (leftInput != prevLeft) || (rightInput != prevRight);
                    if (leftInput != null)
                        lastHandInput = Math.max(lastHandInput, leftInput.data.deviceNs);
                    if (rightInput != null)
                        lastHandInput = Math.max(lastHandInput, rightInput.data.deviceNs);
                    if (lastHandInput != 0) lastHandInputClock.set(lastHandInput);
                    if (upgradeOnControllerWake
                            && fresh(leftInput, arrival)
                            && fresh(rightInput, arrival)
                            && (lastHandWakeUpgradeNs == 0
                                    || arrival - lastHandWakeUpgradeNs
                                            >= TimeUnit.SECONDS.toNanos(10))) {
                        throw new HandCalibrationAwakeException();
                    }
                    if (hands == null && rawHandDiagnostics < 8) {
                        Log.i(
                                "Cv10KitInputProbe",
                                "HID 3DoF fallback bytes="
                                        + report.length
                                        + " left="
                                        + handSummary(Cv10KitReport.hand(report, false))
                                        + " right="
                                        + handSummary(Cv10KitReport.hand(report, true)));
                        rawHandDiagnostics++;
                    }
                }

                Cv10KitReport.Head head = report == null ? null : Cv10KitReport.head(report);
                if (head != null && head.deviceNs > lastImu) {
                    long observed = arrival - head.deviceNs;
                    offset =
                            lastImu == 0
                                    ? observed
                                    : Math.min(observed, offset + (head.deviceNs - lastImu) / 1000);
                    clockOffset.set(offset);
                    slam.push(head);
                    lastImu = head.deviceNs;
                    imuClock.set(lastImu);
                    imuArrival.set(arrival);
                    lastHidArrival = arrival;
                } else if (head != null && lastImu - head.deviceNs > STALE_NS) {
                    throw new IOException("Locator IMU clock restarted. Start tracking again.");
                }

                Cv10KitThreeDof threeDof = activeThreeDof;
                if (threeDof != null && threeDofOutput != null && lastImu != 0) {
                    long now = System.nanoTime();
                    // Query libctrl3dof immediately when new controller IMU data arrives
                    // (capped at 4 ms min interval) instead of an unaligned 8 ms timer.
                    if ((handSampleUpdated && now - lastThreeDofQueryHost >= 4_000_000L)
                            || now - lastThreeDofQueryHost >= 8_000_000L) {
                        lastThreeDofQueryHost = now;
                        readThreeDofFrame(
                                threeDof, threeDofOutput, Math.max(lastImu, lastHandInput), now);
                    }
                }

                long now = System.nanoTime();
                if (now - lastPosePoll >= 8_000_000L) {
                    lastPosePoll = now;
                    Cv10KitReport.HeadPose headPose = slam.readPose(poseBuffer);
                    if (headPose != null) {
                        long mapped = (long) (headPose.deviceSeconds * 1e9) + offset;
                        if (mapped > lastPoseTime
                                && mapped <= now
                                && now - mapped <= HEAD_POSE_STALE_NS) {
                            Cv10KitReport.HmdPose raw = headPose.toHmd();
                            if (raw != null) {
                                latestRawHead = raw;
                                if (sessionRebasePending && sessionHeadAnchor != null) {
                                    // Guard against a runaway/diverged prior SLAM pose poisoning
                                    // the
                                    // reopened world coordinate frame (e.g. headset sat
                                    // upside-down).
                                    float anchorDistSq =
                                            sessionHeadAnchor.x * sessionHeadAnchor.x
                                                    + sessionHeadAnchor.y * sessionHeadAnchor.y
                                                    + sessionHeadAnchor.z * sessionHeadAnchor.z;
                                    if (anchorDistSq > 16f) {
                                        sessionTransform = Cv10KitReport.HmdPose.Transform.IDENTITY;
                                        sessionHeadAnchor = null;
                                        Log.w(
                                                "Cv10KitSlamProbe",
                                                "discarded diverged SLAM anchor before reopen");
                                    } else {
                                        sessionTransform =
                                                Cv10KitReport.HmdPose.Transform.align(
                                                        raw, sessionHeadAnchor);
                                        Log.i(
                                                "Cv10KitSlamProbe",
                                                "reopened SLAM pose aligned to prior world"
                                                        + " reference");
                                    }
                                    sessionRebasePending = false;
                                }
                                Cv10KitReport.HmdPose world = sessionTransform.apply(raw);
                                TimedPose sample = new TimedPose(mapped, world);
                                sample.velocity = headVelocity.add(mapped, world.x, world.y, world.z);
                                latest = sample;
                                float worldDistSq =
                                        world.x * world.x + world.y * world.y + world.z * world.z;
                                if (worldDistSq <= 16f) {
                                    sessionHeadAnchor = world;
                                }
                                lastPoseTime = mapped;
                                lastValidPoseNs = now;
                                if (now - lastHeadRawLogNs >= 500_000_000L) {
                                    lastHeadRawLogNs = now;
                                    Log.i(
                                            "Cv10HeadRaw",
                                            "p="
                                                    + raw.x
                                                    + ","
                                                    + raw.y
                                                    + ","
                                                    + raw.z
                                                    + " q="
                                                    + raw.qx
                                                    + ","
                                                    + raw.qy
                                                    + ","
                                                    + raw.qz
                                                    + ","
                                                    + raw.qw
                                                    + " world="
                                                    + world.x
                                                    + ","
                                                    + world.y
                                                    + ","
                                                    + world.z
                                                    + " mapped_ns="
                                                    + mapped
                                                    + " now_ns="
                                                    + now);
                                }
                            }
                        }
                    }
                }

                long firstSlam = firstSlamFrameNs.get();
                if (firstSlam == 0 && now - trackStartNs >= FIRST_STEREO_FRAME_TIMEOUT_NS) {
                    throw new IOException(
                            "No stereo frames delivered within "
                                    + TimeUnit.NANOSECONDS.toSeconds(now - trackStartNs)
                                    + "s of UVC start.");
                }
                long poseAgeNs =
                        lastValidPoseNs == 0
                                ? (firstSlam == 0 ? 0 : now - firstSlam)
                                : now - lastValidPoseNs;
                long poseTimeoutNs =
                        lastValidPoseNs == 0 ? INITIAL_SLAM_POSE_TIMEOUT_NS : SLAM_POSE_REOPEN_NS;
                if (firstSlam != 0 && poseAgeNs >= poseTimeoutNs) {
                    throw new SlamPoseTimeoutException(
                            "No valid head pose for "
                                    + TimeUnit.NANOSECONDS.toSeconds(poseAgeNs)
                                    + "s while stereo frames continue.");
                }

                if (arrival - lastHidArrival > INPUT_TIMEOUT_NS) {
                    throw new IOException("Timed out waiting for locator HID input.");
                }
                if (now >= nextStatus) {
                    Cv10ControllerLauncherInput.publishKitBattery(
                            this, batteryOf(leftInput, now), batteryOf(rightInput, now));
                    boolean headReady = freshHead(latest, now);
                    status = headReady ? "官方头部 6DoF 正常" : "官方 SLAM 初始化 · 等待头部 6DoF";
                    long perfIntervalNs = Math.max(1, now - lastPerfNs);
                    long currentVideoFrames = videoFrames.get();
                    long currentPoseQueries = HAND_POSE_QUERIES.get();
                    long currentPoseResults = HAND_POSE_RESULTS.get();
                    long currentOpticalFrames = HAND_OPTICAL_FRAME_SEQUENCE.get();
                    Log.i(
                            "Cv10TrackingPerf",
                            "stereo_hz="
                                    + (currentVideoFrames - lastPerfVideoFrames)
                                            * 1e9
                                            / perfIntervalNs
                                    + " stereo_max_gap_ms="
                                    + maximumStereoGapNs.getAndSet(0) / 1_000_000.0
                                    + " hand_stereo_hz="
                                    + (currentOpticalFrames - lastPerfOpticalFrames)
                                            * 1e9
                                            / perfIntervalNs
                                    + " hand_query_hz="
                                    + (currentPoseQueries - lastPerfPoseQueries)
                                            * 1e9
                                            / perfIntervalNs
                                    + " hand_result_hz="
                                    + (currentPoseResults - lastPerfPoseResults)
                                            * 1e9
                                            / perfIntervalNs
                                    + " hand_pose_gap_L_ms="
                                    + HAND_MAX_POSE_GAP_NS[0].getAndSet(0) / 1_000_000.0
                                    + " hand_pose_gap_R_ms="
                                    + HAND_MAX_POSE_GAP_NS[1].getAndSet(0) / 1_000_000.0
                                    + " hand_state_L="
                                    + leftOpticalState
                                    + " hand_state_R="
                                    + rightOpticalState
                                    + " position_L="
                                    + leftPositionFilter.trackingState(now)
                                    + " position_R="
                                    + rightPositionFilter.trackingState(now));
                    lastPerfNs = now;
                    lastPerfVideoFrames = currentVideoFrames;
                    lastPerfOpticalFrames = currentOpticalFrames;
                    lastPerfPoseQueries = currentPoseQueries;
                    lastPerfPoseResults = currentPoseResults;
                    if (hands != null) {
                        status +=
                                "\n官方手柄 "
                                        + (hand6Dof ? "6DoF" : "3DoF 模拟手臂")
                                        + " · 左 "
                                        + (fresh(leftPose, now) ? "测得" : "IMU")
                                        + " · 右 "
                                        + (fresh(rightPose, now) ? "测得" : "IMU");
                        Log.i(
                                "Cv10HandSdkProbe",
                                "official hand pose queries="
                                        + HAND_POSE_QUERIES.get()
                                        + " results="
                                        + HAND_POSE_RESULTS.get()
                                        + " left="
                                        + (fresh(leftPose, now) ? "tracked" : "imu")
                                        + " right="
                                        + (fresh(rightPose, now) ? "tracked" : "imu")
                                        + " hidL="
                                        + fresh(leftInput, now)
                                        + " hidR="
                                        + fresh(rightInput, now)
                                        + " batteryL="
                                        + batteryOf(leftInput, now)
                                        + " batteryR="
                                        + batteryOf(rightInput, now)
                                        + " frames="
                                        + videoFrames.get());
                    } else {
                        status +=
                                "\nHID 3DoF controls left="
                                        + fresh(leftInput, now)
                                        + " right="
                                        + fresh(rightInput, now);
                        Log.i(
                                "Cv10KitInputProbe",
                                "HID 3DoF fallback left="
                                        + fresh(leftInput, now)
                                        + " right="
                                        + fresh(rightInput, now));
                    }
                    nextStatus = now + TimeUnit.SECONDS.toNanos(2);
                }
            }
        } finally {
            hid.stopAsyncRing();
            video.interrupt();
            slamConsumer.interrupt();
            if (handConsumer != null) handConsumer.interrupt();
            // Do not let an outer interrupt abort this wait: the UVC connection and
            // frame consumers must stop before the SLAM/HandSDK sessions close.
            boolean interrupted = false;
            Thread[] helpers =
                    handConsumer != null
                            ? new Thread[] {video, slamConsumer, handConsumer}
                            : new Thread[] {video, slamConsumer};
            long joinDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            for (Thread helper : helpers) {
                while (helper.isAlive() && System.nanoTime() < joinDeadline) {
                    try {
                        helper.join(200);
                    } catch (InterruptedException stopped) {
                        interrupted = true;
                    }
                }
                if (helper.isAlive()) {
                    Log.w(
                            "CV10_6DOF_PROBE",
                            helper.getName() + " still alive after 3s; session close may race");
                }
            }
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private static HandInput updateHand(
            Cv10KitHands hands,
            byte[] report,
            boolean right,
            long arrival,
            HandInput previous,
            HandPointer pointer)
            throws IOException {
        HandInput sample = handInput(report, right, arrival, previous, pointer);
        if (hands != null && sample != previous) hands.push(sample.data, right);
        Cv10KitThreeDof threeDof = activeThreeDof;
        if (threeDof != null && sample != previous) {
            int result = threeDof.push(sample.data, right);
            if (result != 0 && THREE_DOF_STATUS_LOGS.getAndIncrement() < 16) {
                Log.w("Cv10Kit3Dof", "push " + (right ? "R" : "L") + " returned " + result);
            }
        }
        return sample;
    }

    private static void readThreeDofFrame(
            Cv10KitThreeDof threeDof, ByteBuffer output, long deviceNs, long nowNs) {
        int status = threeDof.poses(deviceNs, output.array());
        if (status != 0) {
            if (THREE_DOF_STATUS_LOGS.getAndIncrement() < 16) {
                Log.i("Cv10Kit3Dof", "poses status=" + status + " ns=" + deviceNs);
            }
            return;
        }
        boolean log = nowNs - lastThreeDofLogNs >= 250_000_000L;
        if (log) lastThreeDofLogNs = nowNs;
        for (int entry = 0; entry < 2; entry++) {
            int at = entry * Cv10KitReport.HAND_POSE_BYTES;
            boolean right = entry == 1;
            int state = output.getInt(at + 4);
            float qw = output.getFloat(at + 20), qx = output.getFloat(at + 24);
            float qy = output.getFloat(at + 28), qz = output.getFloat(at + 32);
            float norm = qw * qw + qx * qx + qy * qy + qz * qz;
            boolean valid =
                    Float.isFinite(qw)
                            && Float.isFinite(qx)
                            && Float.isFinite(qy)
                            && Float.isFinite(qz)
                            && norm > 0.9f
                            && norm < 1.1f;
            // libctrl3dof writes its two poses in fixed order: entry 0 left, entry 1 right.
            // Official PostureFusion::Fusion (libruntime_service_module.so @ 0xf6b34) converts
            // libctrl3dof's (qw, qx, qy, qz) into HMD-aligned VrQuaternion (x, y, z, w) as
            // (qx, -qy, qw, -qz) before fusing with GetSixDofPosture's 6DoF quaternion.
            if (right) {
                rightThreeDofState = state;
                if (valid) {
                    rightThreeDofQ = new double[] {qx, -qy, qw, -qz};
                    rightThreeDofNs = nowNs;
                }
            } else {
                leftThreeDofState = state;
                if (valid) {
                    leftThreeDofQ = new double[] {qx, -qy, qw, -qz};
                    leftThreeDofNs = nowNs;
                }
            }
            if (log) {
                Log.i(
                        "Cv10Kit3Dof",
                        "entry="
                                + entry
                                + " state="
                                + state
                                + " q(wxyz)="
                                + qw
                                + ","
                                + qx
                                + ","
                                + qy
                                + ","
                                + qz);
            }
        }
    }

    private static HandInput handInput(
            byte[] report, boolean right, long arrival, HandInput previous, HandPointer pointer) {
        Cv10KitReport.Hand current = Cv10KitReport.hand(report, right);
        if (current == null || previous != null && current.deviceNs == previous.data.deviceNs)
            return previous;
        // The u32 clock can roll over or reset if a controller reconnects.
        if (previous == null
                || current.deviceNs > previous.data.deviceNs
                || arrival - previous.arrivalNs > STALE_NS) {
            return new HandInput(
                    arrival, current, pointer == null ? null : pointer.update(current));
        }
        return previous;
    }

    static boolean readHandFrame(
            Cv10KitHands hands, ByteBuffer output, long deviceNs, long offset) {
        int status = hands.poses(deviceNs, output.array());
        if (status != 0) {
            if (HAND_POSE_STATUS_LOGS.getAndIncrement() < 24) {
                Log.i(
                        "Cv10HandSdkProbe",
                        "poses status="
                                + status
                                + " q_ns="
                                + deviceNs
                                + " head="
                                + (output.get(0) & 0xff)
                                + ","
                                + (output.get(Cv10KitReport.HAND_POSE_BYTES) & 0xff)
                                + " state="
                                + output.getInt(4)
                                + ","
                                + output.getInt(Cv10KitReport.HAND_POSE_BYTES + 4));
            }
            return false;
        }
        long hostFrameNs = deviceNs + offset;
        long rawLogCount = HAND_RAW_LOGS.get();
        long spaceLogCount = HAND_SPACE_LOGS.get();
        long nowNs = System.nanoTime();
        boolean periodicLog = rawLogCount >= 32 && nowNs - lastHandPoseLogNs >= 250_000_000L;
        if (periodicLog) lastHandPoseLogNs = nowNs;
        for (int entry = 0; entry < 2; entry++) {
            int at = entry * Cv10KitReport.HAND_POSE_BYTES;
            boolean right = output.get(at) == '1';
            if (!right && output.get(at) != '0') continue;
            int state = output.getInt(at + 4);
            long stateNow = System.nanoTime();
            if (right) {
                rightOpticalState = state;
                rightOpticalStateNs = stateNow;
            } else {
                leftOpticalState = state;
                leftOpticalStateNs = stateNow;
            }
            if (periodicLog || HAND_RAW_LOGS.getAndIncrement() < 32) {
                Log.i(
                        "Cv10HandSdkProbe",
                        "raw "
                                + (right ? 'R' : 'L')
                                + " q_ns="
                                + deviceNs
                                + " state="
                                + state
                                + " p="
                                + output.getFloat(at + 8)
                                + ","
                                + output.getFloat(at + 12)
                                + ","
                                + output.getFloat(at + 16)
                                + " v="
                                + output.getFloat(at + 0x24)
                                + ","
                                + output.getFloat(at + 0x28)
                                + ","
                                + output.getFloat(at + 0x2c)
                                + " q(wxyz)="
                                + output.getFloat(at + 20)
                                + ","
                                + output.getFloat(at + 24)
                                + ","
                                + output.getFloat(at + 28)
                                + ","
                                + output.getFloat(at + 32));
            }
            // handPose applies the official PostureFusion::GetSixDofPosture
            // controller transform (coordToHMD + fixed local axis rotation).
            Cv10KitReport.HmdPose pose = Cv10KitReport.handPose(output, at, right);
            if (pose != null) {
                Cv10KitReport.HmdPose headRef = latestRawHead;
                if (headRef != null) {
                    float dx = pose.x - headRef.x, dy = pose.y - headRef.y, dz = pose.z - headRef.z;
                    float distSq = dx * dx + dy * dy + dz * dz;
                    if (distSq > 2.5f * 2.5f) {
                        pose = null;
                    }
                }
            }
            if (pose != null && (periodicLog || HAND_SPACE_LOGS.getAndIncrement() < 16)) {
                Log.i(
                        "Cv10HandSdkProbe",
                        "hand space "
                                + (right ? 'R' : 'L')
                                + " query_ns="
                                + deviceNs
                                + " state="
                                + state
                                + " q="
                                + pose.qx
                                + ","
                                + pose.qy
                                + ","
                                + pose.qz
                                + ","
                                + pose.qw
                                + " ring_world="
                                + pose.x
                                + ","
                                + pose.y
                                + ","
                                + pose.z);
            }
            long opticalFrameSequence = state == 2 ? HAND_OPTICAL_FRAME_SEQUENCE.get() : 0;
            TimedPose sample =
                    pose == null
                            ? null
                            : new TimedPose(hostFrameNs, pose, state, opticalFrameSequence);
            // Keep the last valid optical pose until the normal freshness gate expires.
            // A single SDK state=255 result should not make a controller disappear for a frame.
            if (sample != null) {
                if (state == 2) {
                    recordHandOpticalPose(right, opticalFrameSequence, hostFrameNs);
                    HAND_POSE_RESULTS.incrementAndGet();
                }
                TimedPose previous = right ? rightPose : leftPose;
                if (previous == null || sample.timeNs >= previous.timeNs) {
                    if (right) {
                        rightPose = sample;
                        rightHeldPose = sample;
                    } else {
                        leftPose = sample;
                        leftHeldPose = sample;
                    }
                }
            }
        }
        return true;
    }

    private static void recordHandOpticalPose(boolean right, long frameSequence, long hostNs) {
        if (frameSequence <= 0) return;
        int hand = right ? 1 : 0;
        long previousSequence = HAND_LAST_POSE_FRAME_SEQUENCE[hand].getAndSet(frameSequence);
        if (frameSequence <= previousSequence) return;
        long previousNs = HAND_LAST_POSE_HOST_NS[hand].getAndSet(hostNs);
        if (previousNs <= 0 || hostNs <= previousNs) return;
        long gapNs = hostNs - previousNs;
        HAND_MAX_POSE_GAP_NS[hand].accumulateAndGet(gapNs, Math::max);
    }

    private static void clearHands() {
        leftInput = null;
        rightInput = null;
        HAND_OPTICAL_FRAME_HOST_NS.set(0);
        for (int hand = 0; hand < 2; hand++) {
            HAND_LAST_POSE_FRAME_SEQUENCE[hand].set(0);
            HAND_LAST_POSE_HOST_NS[hand].set(0);
            HAND_MAX_POSE_GAP_NS[hand].set(0);
        }
        leftPose = null;
        rightPose = null;
        leftHeldPose = null;
        rightHeldPose = null;
        leftOpticalState = rightOpticalState = 255;
        leftOpticalStateNs = rightOpticalStateNs = 0;
        leftThreeDofQ = rightThreeDofQ = null;
        leftThreeDofNs = rightThreeDofNs = 0;
        leftThreeDofState = rightThreeDofState = 255;
        leftPositionFilter.reset();
        rightPositionFilter.reset();
        leftMotionGate.reset();
        rightMotionGate.reset();
        postureFusion.reset();
    }

    @Override
    public void onDestroy() {
        applicationContext = null;
        latest = null;
        clearHands();
        if (worker != null) {
            worker.interrupt();
            status = "OpenXR locator tracking is stopped.";
        }
        super.onDestroy();
    }
}
