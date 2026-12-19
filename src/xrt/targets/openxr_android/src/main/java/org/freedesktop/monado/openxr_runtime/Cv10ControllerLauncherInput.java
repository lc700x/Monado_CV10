// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import org.freedesktop.monado.auxiliary.Cv10ControllerRoles;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import androidx.core.content.ContextCompat;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** CF20 connection and launcher gestures outside the Khronos Simple Controller profile. */
final class Cv10ControllerLauncherInput {
    private static native void nativeRequestViewRecenter(long timeNs);

    /** Direct view recenter for the phone pad Home long-press (no launcher broadcast). */
    static void requestViewRecenterNow() {
        nativeRequestViewRecenter(System.nanoTime());
    }
    static final String EVENT = "org.freedesktop.monado.cv10.LAUNCHER_CONTROLLER_EVENT";
    private static final String REQUEST = "org.freedesktop.monado.cv10.LAUNCHER_CONTROLLER_REQUEST";
    static final String BATTERY_EVENT = "org.freedesktop.monado.cv10.BATTERY_STATUS";
    static final String BATTERY_KIT_LEFT = "kit_left";
    static final String BATTERY_KIT_RIGHT = "kit_right";
    static final String BATTERY_CF20 = "cf20";
    static final String KIND = "kind";
    static final String START_TIME = "start_time";
    static final int CONNECTED = 1;
    static final int DISCONNECTED = 2;
    static final int HOME = 3;
    static final int RECENTER = 4;
    static final int SWIPE_LEFT = 5;
    static final int SWIPE_RIGHT = 6;
    static final long HOME_HOLD_MILLIS = 1000;
    private static final long DOUBLE_HOME_MILLIS = 350;
    private static final long HOME_PULSE_GAP_MILLIS = 100;

    private final Context context;
    private final BooleanSupplier doubleHomeEnabled;
    private final Consumer<Cv10ControllerLink.Sample> doubleHome;
    private final Runnable homeAction;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final BroadcastReceiver request = new BroadcastReceiver() {
        @Override
        public void onReceive(Context ignored, Intent intent) {
            // A launcher opened after the runtime can recover the current subscription state.
            send(ready ? CONNECTED : DISCONNECTED, 0);
        }
    };
    private boolean ready;
    volatile int connectionGeneration;
    volatile int recenterGeneration;
    private boolean receivedReport;
    private long lastBatteryPublish;
    private boolean homeDown;
    private long homeStart;
    private long pendingHome;
    private long pendingHomeUntil;
    private boolean secondHome;
    private long touchStart;
    private int touchStartX, touchStartY, touchX, touchY;
    private final Runnable finishHomePress = () -> {
        if (ready && homeStart != 0) {
            finishHold();
        }
    };
    private final Runnable sendPendingHome = () -> {
        send(HOME, pendingHome);
        pendingHome = 0;
    };

    Cv10ControllerLauncherInput(Context context, BooleanSupplier doubleHomeEnabled,
                                Consumer<Cv10ControllerLink.Sample> doubleHome, Runnable homeAction) {
        this.context = context.getApplicationContext();
        this.doubleHomeEnabled = doubleHomeEnabled;
        this.doubleHome = doubleHome;
        this.homeAction = homeAction;
        ContextCompat.registerReceiver(this.context, request, new IntentFilter(REQUEST),
                ContextCompat.RECEIVER_NOT_EXPORTED);
    }

    static void requestState(Context context) {
        context.sendBroadcast(new Intent(REQUEST).setPackage(context.getPackageName()));
    }

    /** Publishes kit-controller battery levels to the spatial launcher process. */
    static void publishKitBattery(Context context, int left, int right) {
        Intent event = new Intent(BATTERY_EVENT).setPackage(context.getPackageName())
                .putExtra(BATTERY_KIT_LEFT, left)
                .putExtra(BATTERY_KIT_RIGHT, right);
        context.sendBroadcast(event);
    }

    /** Publishes the active CF20 battery level to the spatial launcher process. */
    static void publishCf20Battery(Context context, int battery) {
        Intent event = new Intent(BATTERY_EVENT).setPackage(context.getPackageName())
                .putExtra(BATTERY_CF20, battery);
        context.sendBroadcast(event);
    }

    static void openSpatialHome(Context context) {
        Context app = context.getApplicationContext();
        Intent intent = new Intent(app, Cv10SpatialLauncherActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP |
                        Intent.FLAG_ACTIVITY_SINGLE_TOP);
        new Handler(Looper.getMainLooper()).post(() -> {
            try {
                app.startActivity(intent);
            } catch (RuntimeException error) {
                android.util.Log.w("Cv10ControllerLauncherInput", "Cannot open 3D Home", error);
            }
        });
    }

    void onReady(boolean ready) {
        this.ready = ready;
        if (ready) {
            recenterGeneration = 0;
            connectionGeneration++;
        }
        receivedReport = false;
        homeDown = false;
        homeStart = 0;
        touchStart = 0;
        handler.removeCallbacks(finishHomePress);
        clearPendingHome();
        send(ready ? CONNECTED : DISCONNECTED, 0);
    }

    void onInput(Cv10ControllerLink.Sample sample, boolean pressed) {
        Cv10ControllerReport report = sample.report;
        if (receivedReport && pressed != homeDown) {
            if (pressed) {
                homeStart = SystemClock.uptimeMillis();
                if (pendingHome != 0 && homeStart >= pendingHomeUntil) {
                    handler.removeCallbacks(sendPendingHome);
                    sendPendingHome.run();
                }
                secondHome = pendingHome != 0;
                if (secondHome) handler.removeCallbacks(sendPendingHome);
                handler.postDelayed(finishHomePress, HOME_HOLD_MILLIS);
            } else if (homeStart != 0) {
                handler.removeCallbacks(finishHomePress);
                long duration = SystemClock.uptimeMillis() - homeStart;
                if (duration >= HOME_HOLD_MILLIS) {
                    finishHold();
                } else if (secondHome && duration <= DOUBLE_HOME_MILLIS && doubleHomeEnabled.getAsBoolean()) {
                    clearPendingHome();
                    doubleHome.accept(sample);
                } else {
                    if (pendingHome != 0) {
                        send(HOME, pendingHome);
                        clearPendingHome();
                        queueHome(homeStart, HOME_PULSE_GAP_MILLIS);
                    } else {
                        queueHome(homeStart, DOUBLE_HOME_MILLIS);
                    }
                }
                homeStart = 0;
            }
        }
        homeDown = pressed;
        receivedReport = true;
        long batteryNow = SystemClock.elapsedRealtime();
        if (batteryNow - lastBatteryPublish >= 2_000L) {
            lastBatteryPublish = batteryNow;
            publishCf20Battery(context, report.battery);
        }

        if (report.isTouched()) {
            if (touchStart == 0) {
                touchStart = SystemClock.uptimeMillis();
                touchStartX = report.touchX;
                touchStartY = report.touchY;
            }
            touchX = report.touchX;
            touchY = report.touchY;
        } else if (touchStart != 0) {
            float dx = (touchX - touchStartX) / 255f;
            float dy = (touchY - touchStartY) / 255f;
            if (dx * dx + dy * dy >= 0.04f && Math.abs(dx) > Math.abs(dy)) {
                send(dx < 0 ? SWIPE_LEFT : SWIPE_RIGHT, touchStart);
            }
            touchStart = 0;
        }
    }

    private void clearPendingHome() {
        handler.removeCallbacks(sendPendingHome);
        pendingHome = 0;
        secondHome = false;
    }

    void cancelMappedHome() {
        handler.removeCallbacks(finishHomePress);
        homeStart = 0;
        clearPendingHome();
    }

    private void queueHome(long started, long delay) {
        pendingHome = started;
        pendingHomeUntil = SystemClock.uptimeMillis() + delay;
        handler.postDelayed(sendPendingHome, delay);
    }

    private void finishHold() {
        long started = homeStart;
        boolean controllerOnly = secondHome;
        homeStart = 0;
        clearPendingHome();
        if (!ready || !Cv10ControllerRoles.cf20Active(context)) return;
        // Every long-press Home resets the phone laser together with the view.
        Cv10PhoneControllerService.requestSharedRecenter();
        if (controllerOnly) {
            recenterGeneration++;
        } else {
            send(RECENTER, started);
        }
    }

    void close() {
        // Serialize receiver teardown with GATT's final onReady(false).
        handler.post(() -> context.unregisterReceiver(request));
    }

    private void send(int kind, long started) {
        Intent event = new Intent(EVENT).setPackage(context.getPackageName())
                .putExtra(KIND, kind).putExtra(START_TIME, started);
        if (kind != RECENTER) {
            if (kind == HOME) handler.post(homeAction);
            context.sendBroadcast(event);
            return;
        }
        int link = connectionGeneration;
        // A focused spatial launcher handles view recentering itself.
        context.sendOrderedBroadcast(event, null, new BroadcastReceiver() {
            @Override public void onReceive(Context ignored, Intent received) {
                if (getResultCode() != Activity.RESULT_OK && ready && connectionGeneration == link &&
                        Cv10ControllerRoles.cf20Active(context)) {
                    nativeRequestViewRecenter(System.nanoTime());
                }
            }
        }, handler, Activity.RESULT_CANCELED, null, null);
    }
}
