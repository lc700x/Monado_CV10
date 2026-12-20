// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.openxr_runtime

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import org.freedesktop.monado.auxiliary.Cv10ControllerActions as Action
import org.freedesktop.monado.auxiliary.Cv10ControllerRoles
import org.freedesktop.monado.auxiliary.Cv10PhonePadHost
import org.freedesktop.monado.ipc.Cv10PhonePadLayout

/** The Monado runtime owns the phone IMU; the focused app supplies only pad button transitions. */
@Singleton
class Cv10PhoneControllerService @Inject constructor(@ApplicationContext private val context: Context) :
    Cv10PhonePadHost, SensorEventListener {
    private val simulation = Cv10SimulationSettings.preferences(context)
    private val sensors = context.getSystemService(SensorManager::class.java)
    private val rotationSensor = sensors.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
        ?: sensors.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
    private var sensorThread: HandlerThread? = null
    private var logSensorTiming = false
    private var firstSensorNs = 0L
    private var sensorSamples = 0
    private var worstDeliveryNs = 0L
    private val orientation = Cv10PhoneOrientation()
    private var owner: Any? = null
    private var rotation = 0
    private var heading = 0f
    private var centerEpoch = 0
    private var alignedInitial = false
    private var homeSinceNs = 0L
    private var homeResetFired = false
    private var homePulseUntilNs = 0L
    private var homeHeldMask = 0
    private var homePulseMask = 0
    @Volatile private var pose: Pose? = null
    private var uiHeld = 0
    private val hardware = IntArray(2)
    private var held = 0
    private var latched = 0
    private var pulsing = 0
    private val pulseUntil = LongArray(30)
    private var right = true
    private var nextLayoutCheck = 0L
    private var oppositeButtons = false
    private data class Touch(val x: Float, val y: Float)
    @Volatile private var contact: Touch? = null

    @Synchronized override fun activate(client: Any, portraitRotation: Int): Boolean {
        if (portraitRotation !in Surface.ROTATION_0..Surface.ROTATION_270 ||
            !Cv10ControllerRoles.enabled(context) || rotationSensor == null) return false
        if (owner === client && rotation == portraitRotation) return true
        if (owner == null) {
            val thread = HandlerThread("Cv10PhoneImu", Process.THREAD_PRIORITY_DISPLAY)
            thread.start()
            // Request up to 200 Hz with no batching. The sensor HAL chooses the actual rate.
            if (!sensors.registerListener(this, rotationSensor, 5_000, 0, Handler(thread.looper))) {
                thread.quitSafely()
                return false
            }
            sensorThread = thread
        }
        owner = client
        logSensorTiming = Log.isLoggable("Cv10PhoneImu", Log.DEBUG)
        firstSensorNs = 0L
        sensorSamples = 0
        worstDeliveryNs = 0L
        rotation = portraitRotation
        heading = 0f
        resetButtons()
        right = Cv10ControllerRoles.phoneIsRight(context)
        nextLayoutCheck = 0
        contact = null
        pose = null
        alignedInitial = false
        orientation.reset()
        current = this
        return true
    }

    @Synchronized override fun release(client: Any) {
        if (owner !== client) return
        owner = null
        current = null
        sensors.unregisterListener(this)
        sensorThread?.quitSafely()
        sensorThread = null
        pose = null
        resetButtons()
        contact = null
        alignedInitial = false
        orientation.reset()
    }

    @Synchronized override fun buttons(client: Any, buttons: Int) {
        if (owner !== client) return
        uiHeld = buttons
        mergeButtons()
    }

    private fun resetButtons() {
        uiHeld = 0
        hardware.fill(0)
        held = 0
        latched = 0
        pulsing = 0
        homeSinceNs = 0L
        homeResetFired = false
        homePulseUntilNs = 0L
        homeHeldMask = 0
        homePulseMask = 0
    }

    private fun mergeButtons() {
        val next = uiHeld or hardware[0] or hardware[1]
        var rising = next and held.inv()
        val until = System.nanoTime() + 64_000_000L
        while (rising != 0) {
            val bit = Integer.lowestOneBit(rising)
            if (Integer.numberOfTrailingZeros(bit) % Action.LEFT_SHIFT == 9) {
                latched = latched xor (bit ushr 2)
            } else {
                pulsing = pulsing or bit
                pulseUntil[Integer.numberOfTrailingZeros(bit)] = until
            }
            rising = rising xor bit
        }
        held = next
    }

    private fun refreshHand(now: Long) {
        val currentRight = Cv10ControllerRoles.phoneIsRight(context)
        if (right != currentRight) {
            right = currentRight
            resetButtons()
            contact = null
            nextLayoutCheck = 0
        }
        if (now >= nextLayoutCheck) {
            oppositeButtons = Cv10PhonePadLayout.hasOppositeButtons(context, right)
            nextLayoutCheck = now + 250_000_000L
        }
    }

    private fun buttonsAt(now: Long): Int {
        var active = pulsing
        while (active != 0) {
            val bit = Integer.lowestOneBit(active)
            if (now >= pulseUntil[Integer.numberOfTrailingZeros(bit)]) pulsing = pulsing xor bit
            active = active xor bit
        }
        return held or latched or pulsing
    }

    @Synchronized private fun onVolume(index: Int, pressed: Boolean): Boolean {
        if (owner == null) return false
        refreshHand(System.nanoTime())
        if (!pressed) {
            hardware[index] = 0
        } else {
            val binding = Cv10PhonePadLayout.volumeBinding(context, right, index)
            if (binding == 0) return false
            hardware[index] = binding
        }
        mergeButtons()
        return true
    }

    @Synchronized override fun setVolume(client: Any, fraction: Float) {
        if (owner !== client) return
        val audio = context.getSystemService(AudioManager::class.java) ?: return
        val stream = AudioManager.STREAM_MUSIC
        val min = if (android.os.Build.VERSION.SDK_INT >= 28) audio.getStreamMinVolume(stream) else 0
        val max = audio.getStreamMaxVolume(stream)
        val level = min + kotlin.math.round(fraction.coerceIn(0f, 1f) * (max - min)).toInt()
        try {
            if (audio.getStreamVolume(stream) != level) audio.setStreamVolume(stream, level, 0)
        } catch (e: SecurityException) {
            Log.w("Cv10PhoneController", "Media volume change unavailable", e)
        }
    }

    @Synchronized override fun touch(client: Any, active: Boolean, x: Float, y: Float) {
        if (owner !== client) return
        contact = if (active) Touch(x, y) else null
    }

    @Synchronized override fun recenter(client: Any) {
        if (owner !== client) return
        // Same effect as a long-press Home: reset the laser pose and the
        // view direction together (swipe-up-hold on the pad touchpad).
        center()
        sharedCenterTime = System.nanoTime()
        Cv10ControllerLauncherInput.requestViewRecenterNow()
    }

    @Synchronized private fun center() {
        centerEpoch = (centerEpoch + 1) and 0xffff
        val head = Cv10SimulationSettings.head
        if (head != null && System.nanoTime() - head.ns in 0..500_000_000L && head.hasHeading()) {
            heading = head.yaw()
        }
        if (orientation.hasSample) {
            orientation.center(heading)
            publish()
        }
    }

    /** Reset requested by another controller's long-press Home: laser only here, view is handled by the caller. */
    @Synchronized fun recenterFromHome() {
        center()
        sharedCenterTime = System.nanoTime()
    }

    /** First sample after activation: align the laser to the view forward, same as a Home recenter. */
    @Synchronized private fun alignInitial() {
        center()
        Log.i("Cv10PhoneController", "Initial laser aligned forward heading=" + heading)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    @Synchronized override fun onSensorChanged(event: SensorEvent) {
        if (owner == null) return
        val elapsed = SystemClock.elapsedRealtimeNanos()
        val monotonic = System.nanoTime()
        val sampleTime = (event.timestamp - elapsed + monotonic).coerceAtMost(monotonic)
        if (logSensorTiming) {
            if (firstSensorNs == 0L) firstSensorNs = event.timestamp
            val spanNs = event.timestamp - firstSensorNs
            worstDeliveryNs = maxOf(worstDeliveryNs, elapsed - event.timestamp)
            if (spanNs >= 2_000_000_000L) {
                Log.d("Cv10PhoneImu", "callbacks/s=" + sensorSamples * 1e9 / spanNs +
                        " maxDeliveryMs=" + worstDeliveryNs * 1e-6)
                firstSensorNs = event.timestamp
                sensorSamples = 0
                worstDeliveryNs = 0L
            }
            sensorSamples++
        }
        if (orientation.update(event.values, rotation)) {
            if (!alignedInitial) {
                alignedInitial = true
                alignInitial()
            } else {
                center()
            }
        }
        else if (sampleTime > (pose?.time ?: 0L)) publish(sampleTime)
    }

    private fun publish(sampleTime: Long = System.nanoTime()) {
        val device = orientation.deviceRotation()
        pose = Pose(sampleTime, orientation.aim(device), orientation.grip(device), centerEpoch,
                    orientation.armUsesTopEdge)
    }

    private data class Pose(val time: Long, val aim: Cv10PhoneRotation, val grip: Cv10PhoneRotation,
                            val centerEpoch: Int, val armUsesTopEdge: Boolean)

    @Synchronized private fun readReport(values: FloatArray): Long {
        val pose = pose ?: return 0
        val now = System.nanoTime()
        if (now - pose.time > 500_000_000L) return 0
        refreshHand(now)
        val buttons = buttonsAt(now)
        val primary = Action.forHand(buttons, right, true) and Action.BUTTON_MASK
        // Long-press the virtual pad Home button: reset the laser pose and the
        // view direction together, like Quest. The bit is withheld while held
        // so a long press can never reach the client as a short-press Home;
        // short presses pulse on release, long presses fire the reset and
        // emit nothing. The Menu button keeps its original menu action.
        var primaryOut = primary
        val systemMask = primary and Action.HOME
        if (systemMask != 0) {
            if (homeSinceNs == 0L) {
                homeSinceNs = now
                homeHeldMask = systemMask
            } else {
                homeHeldMask = homeHeldMask or systemMask
                if (!homeResetFired && now - homeSinceNs >= HOME_HOLD_NS) {
                    homeResetFired = true
                    center()
                    sharedCenterTime = System.nanoTime()
                    Cv10ControllerLauncherInput.requestViewRecenterNow()
                    Log.i("Cv10PhoneController", "Home long-press: laser and view recenter")
                }
            }
            primaryOut = primary and Action.HOME.inv()
        } else {
            if (homeSinceNs != 0L && !homeResetFired) {
                homePulseUntilNs = now + HOME_PULSE_NS
                homePulseMask = homeHeldMask
            }
            homeSinceNs = 0L
            homeResetFired = false
            homeHeldMask = 0
            primaryOut = if (now < homePulseUntilNs) primary or homePulseMask
                         else primary and Action.HOME.inv()
        }
        values[0] = pose.aim.x; values[1] = pose.aim.y; values[2] = pose.aim.z; values[3] = pose.aim.w
        values[4] = 1f
        values[5] = if (primaryOut and Action.TRIGGER != 0) 1f else 0f
        values[6] = if (primaryOut and (Action.MENU or Action.B or Action.HOME) != 0) 1f else 0f
        values[7] = 1f
        if (values.size > 14) {
            values[8] = pose.grip.x; values[9] = pose.grip.y; values[10] = pose.grip.z; values[11] = pose.grip.w
            values[12] = if (pose.armUsesTopEdge) 1f else 0f
            values[14] = pose.centerEpoch.toFloat()
        }
        if (values.size >= 18) {
            val touch = contact
            values[15] = if (touch == null) 0f else 1f
            values[16] = touch?.x ?: 0f
            values[17] = touch?.y ?: 0f
        }
        if (values.size >= 19) values[18] = if (primaryOut and Action.STICK != 0) 1f else 0f
        // The role mode mirrors the hand the phone serves: SWAPPED puts the
        // phone on the right, AUTO on the left.
        if (values.size > 19) values[19] = if (right) {
            Cv10ControllerRoles.SWAPPED.toFloat()
        } else {
            Cv10ControllerRoles.AUTO.toFloat()
        }
        if (values.size >= 23) {
            values[20] = primaryOut.toFloat()
            values[21] = Action.forHand(buttons, false, false).and(Action.BUTTON_MASK).toFloat()
            values[22] = if (right && oppositeButtons) 1f else 0f
        }
        org.freedesktop.monado.auxiliary.Cv10GamepadState.hand(values,right,true)
        Cv10SimulationSettings.writeAimPitch(simulation, Cv10SimulationSettings.PHONE_AIM_PITCH, values)
        return pose.time
    }

    @Synchronized private fun buttonsForOtherHand(targetRight: Boolean): Int {
        val now = System.nanoTime()
        refreshHand(now)
        if (targetRight == right) return 0
        return Action.forHand(buttonsAt(now), targetRight, false) and Action.BUTTON_MASK
    }

    companion object {
        private const val HOME_HOLD_NS = 1_000_000_000L
        private const val HOME_PULSE_NS = 64_000_000L
        @Volatile private var current: Cv10PhoneControllerService? = null
        @Volatile private var sharedCenterTime = 0L
        @JvmStatic fun isRunning() = current != null
        @JvmStatic fun sharedCenterRequestTime() = sharedCenterTime
        /** CF20 long-press Home resets the phone laser alongside its own view reset. */
        @JvmStatic fun requestSharedRecenter() { current?.recenterFromHome() }
        @JvmStatic fun read(values: FloatArray) = current?.readReport(values) ?: 0L
        @JvmStatic fun extraButtons(right: Boolean) = current?.buttonsForOtherHand(right) ?: 0
        @JvmStatic fun volumeKey(index: Int, pressed: Boolean) = current?.onVolume(index, pressed) ?: false
        @JvmStatic fun releaseVolumeKeys() { current?.let { it.onVolume(0, false); it.onVolume(1, false) } }
    }
}
