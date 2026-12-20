// SPDX-License-Identifier: BSL-1.0

package org.freedesktop.monado.openxr_runtime

import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.BatteryManager
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.text.TextPaint
import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.TextView
import androidx.annotation.Keep
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.freedesktop.monado.android_common.Cv10UsbAccess
import org.freedesktop.monado.auxiliary.MonadoView
import org.freedesktop.monado.ipc.Cv10PhonePadSurface

private const val PANEL_WIDTH = 1280
private const val PANEL_HEIGHT = 720

/** An offline OpenXR app picker that runs in a separate client process. */
class Cv10SpatialLauncherActivity : Activity(), Cv10PhonePadSurface {
    private lateinit var controls: TextView
    private lateinit var input: Cv10LauncherTouch
    private var phonePad: Cv10PhonePadSurface.Input? = null
    private var apps = emptyList<Cv10AppEntry>()
    private var xrOnly = false
    private var page = 0
    private val directLaunch = Cv10DirectLaunch(this)
    private var visible = false
    private var closing = false
    private var startupFailed = false
    private var startupPromptShown = false
    private var waitingForUsbAccess = false
    private var pendingLaunch: Cv10AppEntry? = null
    private var renderState: SpatialLauncherState? = null
    private var hitTargets = emptyList<HitTarget>()
    private var cf20Connected = false
    private var resumed = false
    private var controllerInputSince = Long.MAX_VALUE
    private val batteryHandler = Handler(Looper.getMainLooper())
    private var phoneBattery = -1
    private var phoneCharging = false
    private var kitLeftBattery = -1
    private var kitRightBattery = -1
    private var cf20Battery = -1
    private val batteryRefresh = object : Runnable {
        override fun run() {
            if (!visible || isFinishing) return
            updatePanel()
            batteryHandler.postDelayed(this, BATTERY_REFRESH_MILLIS)
        }
    }
    private val phoneBatteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = readPhoneBattery(intent)
    }
    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.hasExtra(Cv10ControllerLauncherInput.BATTERY_KIT_LEFT)) {
                kitLeftBattery = intent.getIntExtra(Cv10ControllerLauncherInput.BATTERY_KIT_LEFT, -1)
            }
            if (intent.hasExtra(Cv10ControllerLauncherInput.BATTERY_KIT_RIGHT)) {
                kitRightBattery = intent.getIntExtra(Cv10ControllerLauncherInput.BATTERY_KIT_RIGHT, -1)
            }
            if (intent.hasExtra(Cv10ControllerLauncherInput.BATTERY_CF20)) {
                cf20Battery = intent.getIntExtra(Cv10ControllerLauncherInput.BATTERY_CF20, -1)
            }
            updatePanel()
        }
    }
    private val controllerReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val kind = intent.getIntExtra(Cv10ControllerLauncherInput.KIND, 0)
            val started = intent.getLongExtra(Cv10ControllerLauncherInput.START_TIME, 0)
            when (kind) {
                Cv10ControllerLauncherInput.CONNECTED, Cv10ControllerLauncherInput.DISCONNECTED -> {
                    cf20Connected = kind == Cv10ControllerLauncherInput.CONNECTED
                    updateControls()
                }
                else -> if (cf20Connected &&
                    canUseController() && started >= controllerInputSince
                ) {
                    when (kind) {
                        Cv10ControllerLauncherInput.HOME -> goHome()
                        Cv10ControllerLauncherInput.RECENTER -> renderState?.let {
                            it.recenter()
                            if (isOrderedBroadcast) resultCode = Activity.RESULT_OK
                        }
                        Cv10ControllerLauncherInput.SWIPE_LEFT -> movePage(1)
                        Cv10ControllerLauncherInput.SWIPE_RIGHT -> movePage(-1)
                        else -> Unit
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        controls = object : TextView(this) {
            private val guidePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(136, 188, 232)
                strokeCap = Paint.Cap.ROUND
                strokeWidth = 3 * resources.displayMetrics.density
            }

            override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
                invalidate()
                return super.onApplyWindowInsets(insets)
            }

            override fun onDraw(canvas: Canvas) {
                super.onDraw(canvas)
                if (!::input.isInitialized || renderState?.ready != true || phonePad == null) return
                val regions = input.gestureRegions()
                val left = regions.leftInset + 0.025f * regions.width
                val right = width - regions.rightInset - 0.025f * regions.width
                val bottom = height - regions.bottomInset - 0.05f * regions.height
                val guideHalfLength = 18 * resources.displayMetrics.density
                canvas.drawLine(left, height / 2f - guideHalfLength, left, height / 2f + guideHalfLength, guidePaint)
                canvas.drawLine(right, height / 2f - guideHalfLength, right, height / 2f + guideHalfLength, guidePaint)
                val center = (left + right) / 2
                canvas.drawLine(center - guideHalfLength, bottom, center + guideHalfLength, bottom, guidePaint)
            }
        }.apply {
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setBackgroundColor(PHONE_BACKGROUND)
            textSize = 20f
            val margin = (24 * resources.displayMetrics.density).toInt()
            setPadding(margin, margin, margin, margin)
        }
        setContentView(controls)
        input =
            Cv10LauncherTouch(
                view = controls,
                onConfirm = { phonePad?.select() },
                onBack = { close() },
                onHome = ::goHome,
                onRecenter = {
                    phonePad?.recenter()
                    renderState?.recenter()
                },
                onPage = ::movePage,
            )
        controls.setOnTouchListener { view, event ->
            canUseController() && phonePad != null && input.onTouch(view, event)
        }
        controls.setOnClickListener {
            when {
                renderState?.ready == true -> if (canUseController()) phonePad?.select() else Unit
                renderState != null -> Unit
                startupFailed -> showStartupOptions()
                else -> startRenderer(requestUsb = true)
            }
        }
        ContextCompat.registerReceiver(
            this, controllerReceiver, IntentFilter(Cv10ControllerLauncherInput.EVENT),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        ContextCompat.registerReceiver(
            this, batteryReceiver, IntentFilter(Cv10ControllerLauncherInput.BATTERY_EVENT),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        ContextCompat.registerReceiver(
            this, phoneBatteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )?.let(::readPhoneBattery)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        goHome()
    }

    override fun onStart() {
        super.onStart()
        visible = true
        apps = Cv10AppCatalog.load(this)
        xrOnly = apps.any { it.isXr }
        page = 0
        startRenderer()
        batteryHandler.removeCallbacks(batteryRefresh)
        batteryHandler.post(batteryRefresh)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        if (hasWindowFocus()) controllerInputSince = SystemClock.uptimeMillis()
        updateControls()
        Cv10ControllerLauncherInput.requestState(this)
    }

    override fun onPause() {
        directLaunch.onPause()
        resumed = false
        controllerInputSince = Long.MAX_VALUE
        input.cancelTouch()
        super.onPause()
    }

    override fun onStop() {
        directLaunch.cancel()
        batteryHandler.removeCallbacks(batteryRefresh)
        visible = false
        renderState?.stop = true
        super.onStop()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        controllerInputSince = if (hasFocus && resumed) SystemClock.uptimeMillis() else Long.MAX_VALUE
        if (!hasFocus) input.cancelTouch()
        if (!hasFocus || !visible || isFinishing) return
        directLaunch.onWindowFocused()
        if (waitingForUsbAccess) startRenderer(requestUsb = false)
        if (startupFailed && !startupPromptShown) showStartupOptions()
    }

    override fun onDestroy() {
        batteryHandler.removeCallbacks(batteryRefresh)
        unregisterReceiver(controllerReceiver)
        unregisterReceiver(batteryReceiver)
        unregisterReceiver(phoneBatteryReceiver)
        super.onDestroy()
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onBackPressed() = close()

    private fun startRenderer(requestUsb: Boolean = !waitingForUsbAccess) {
        if (renderState != null || closing) return
        startupFailed = false
        startupPromptShown = false
        if (!Cv10UsbAccess.readyForLaunch(this, requestUsb)) {
            waitingForUsbAccess = true
            controls.setText(R.string.cv10_spatial_usb_retry)
            return
        }
        waitingForUsbAccess = false
        val state =
            SpatialLauncherState(
                onReady = {
                    runOnUiThread {
                        if (renderState?.ready == true && !closing) updateControls()
                    }
                },
                onPointerClick = { x, y ->
                    runOnUiThread { if (canUseController()) confirm(x, y) }
                },
                onControllerBack = { runOnUiThread { if (canUseController()) close() } },
            )
        renderState = state
        controls.setText(R.string.cv10_spatial_opening)
        controls.postDelayed(
            {
                if (renderState === state && visible && !state.ready && !closing) {
                    controls.setText(R.string.cv10_spatial_waiting)
                }
            },
            STARTUP_NOTICE_MILLIS,
        )
        updatePanel()
        Thread(
                {
                    val failure =
                        try {
                            System.loadLibrary("cv10-spatial-launcher")
                            val manifest = Cv10BundledRuntime.manifestPath(applicationContext, "cv10-spatial-runtime.json")
                            val useBundledRuntime = MonadoView.findCv10(applicationContext) != null
                            nativeRun(applicationContext, state, manifest, useBundledRuntime)
                        } catch (error: LinkageError) {
                            Log.e(TAG, "OpenXR launcher native library unavailable", error)
                            error.message ?: error.toString()
                        }
                    state.takePanel()?.recycle()
                    runOnUiThread { rendererEnded(state, failure) }
                },
                "Cv10SpatialLauncher",
            )
            .start()
    }

    private fun rendererEnded(state: SpatialLauncherState, failure: String?) {
        if (renderState !== state) return
        renderState = null
        if (isDestroyed) return
        if (!visible) {
            closing = false
            pendingLaunch = null
            return
        }
        if (closing) {
            val app = pendingLaunch
            pendingLaunch = null
            closing = false
            if (app == null || Cv10AppCatalog.launch(this, app)) finish() else startRenderer()
        } else if (state.stop) {
            // The Activity came to the foreground while the previous session was still closing.
            startRenderer()
        } else {
            if (failure != null) Log.e(TAG, failure)
            startupFailed = true
            controls.setText(R.string.cv10_spatial_unavailable)
            if (hasWindowFocus() && !isFinishing) showStartupOptions()
        }
    }

    private fun showStartupOptions() {
        startupPromptShown = true
        AlertDialog.Builder(this)
            .setMessage(R.string.cv10_spatial_unavailable)
            .setNegativeButton(android.R.string.cancel, null)
            .setNeutralButton(R.string.cv10_spatial_retry) { _, _ -> startRenderer() }
            .setPositiveButton(R.string.cv10_spatial_open_broker) { _, _ ->
                if (!Cv10RuntimeBroker.open(this)) controls.setText(R.string.cv10_spatial_broker_missing)
            }
            .show()
    }

    private fun close(app: Cv10AppEntry? = null) {
        directLaunch.cancel()
        if (closing) return
        val state = renderState
        if (state != null) {
            if (app?.isXr == true) holdRuntimeDuringLaunch()
            closing = true
            pendingLaunch = app
            state.stop = true
        } else {
            finish()
        }
    }

    private fun holdRuntimeDuringLaunch() {
        val context = applicationContext
        val service = Intent(MONADO_CONNECT_ACTION).setPackage(packageName)
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) = Unit

            override fun onServiceDisconnected(name: ComponentName) = Unit
        }
        // Use the same binding as the XR clients so the refresh lease stays active on handoff.
        if (context.bindService(service, connection, Context.BIND_AUTO_CREATE)) {
            Handler(Looper.getMainLooper()).postDelayed(
                { context.unbindService(connection) },
                XR_APP_HANDOFF_MILLIS,
            )
        }
    }

    private fun confirm(x: Float, y: Float) {
        if (renderState?.ready != true || closing || x !in -1f..1f || y !in -1f..1f) return
        val canvasX = (x + 1f) * PANEL_WIDTH / 2f
        val canvasY = (y + 1f) * PANEL_HEIGHT / 2f
        hitTargets.firstOrNull { it.bounds.contains(canvasX, canvasY) }?.action?.invoke()
    }

    override fun setPhonePadInput(input: Cv10PhonePadSurface.Input?) {
        phonePad = input
        if (input == null) this.input.cancelTouch()
        updateControls()
    }

    private fun updateControls() {
        if (renderState?.ready != true) return
        controls.setText(
            when {
                phonePad != null -> R.string.cv10_spatial_phone_controls
                cf20Connected -> R.string.cv10_spatial_cf20_controls
                else -> R.string.cv10_spatial_controller_waiting
            },
        )
        controls.invalidate()
    }

    private fun readPhoneBattery(intent: Intent) {
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        phoneBattery = if (level >= 0 && scale > 0) level * 100 / scale else -1
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        phoneCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
        updatePanel()
    }

    private fun canUseController(): Boolean =
        resumed && hasWindowFocus() && renderState?.ready == true && !closing

    private fun goHome() {
        if (closing) return
        directLaunch.cancel()
        val defaultFilter = apps.any { it.isXr }
        if (page == 0 && xrOnly == defaultFilter) return
        page = 0
        xrOnly = defaultFilter
        updatePanel()
    }

    private fun movePage(direction: Int) {
        if (renderState?.ready != true || closing) return
        val count = if (xrOnly) apps.count { it.isXr } else apps.size
        val lastPage = ((count - 1) / PAGE_SIZE).coerceAtLeast(0)
        val target = (page + direction).coerceIn(0, lastPage)
        if (target == page) return
        directLaunch.cancel()
        page = target
        updatePanel()
    }

    private fun updatePanel() {
        val state = renderState ?: return
        val entries = if (xrOnly) apps.filter { it.isXr } else apps
        val lastPage = ((entries.size - 1) / PAGE_SIZE).coerceAtLeast(0)
        page = page.coerceIn(0, lastPage)
        val bitmap = Bitmap.createBitmap(PANEL_WIDTH, PANEL_HEIGHT, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG)
        val targets = mutableListOf<HitTarget>()

        fun rounded(rect: RectF, radius: Float, background: Int) {
            paint.color = background
            canvas.drawRoundRect(rect, radius, radius, paint)
        }

        fun label(
            value: String,
            x: Float,
            y: Float,
            maxWidth: Float,
            size: Float,
            color: Int,
            bold: Boolean = false,
            ellipsis: TextUtils.TruncateAt = TextUtils.TruncateAt.END,
        ) {
            paint.color = color
            paint.textSize = size
            paint.typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            val text = TextUtils.ellipsize(value, paint, maxWidth, ellipsis)
            canvas.drawText(text, 0, text.length, x, y - (paint.ascent() + paint.descent()) / 2, paint)
        }

        fun button(value: Int, rect: RectF, active: Boolean, action: (() -> Unit)? = null) {
            val fill = if (active) ACCENT else if (action != null) TILE else DISABLED
            rounded(rect, 17f, fill)
            label(
                getString(value),
                rect.left + 18f,
                rect.centerY(),
                rect.width() - 36f,
                28f,
                if (active) DARK_TEXT else if (action != null) Color.WHITE else MUTED,
                true,
            )
            if (action != null) targets.add(HitTarget(rect, action))
        }

        fun batteryIndicator(level: Int): Int = when {
            level < 0 -> R.drawable.ic_cv10_statusbar_indicator_unknown
            level > 75 -> R.drawable.ic_icon_statusbar_indicator
            level > 50 -> R.drawable.ic_icon_statusbar_indicator_75
            level > 25 -> R.drawable.ic_icon_statusbar_indicator_50
            level > 10 -> R.drawable.ic_icon_statusbar_indicator_25
            else -> R.drawable.ic_icon_statusbar_indicator_10
        }

        fun drawStatusDrawable(
            resId: Int,
            left: Float,
            centerY: Float,
            width: Float,
            height: Float,
            alpha: Int = 255,
        ) {
            val drawable: Drawable =
                ContextCompat.getDrawable(this@Cv10SpatialLauncherActivity, resId) ?: return
            drawable.mutate().alpha = alpha
            drawable.setBounds(
                left.toInt(),
                (centerY - height / 2f).toInt(),
                (left + width).toInt(),
                (centerY + height / 2f).toInt(),
            )
            drawable.draw(canvas)
        }

        fun statusItem(
            icon: Int,
            left: Float,
            centerY: Float,
            level: Int,
            charging: Boolean = false,
            present: Boolean = true,
        ) {
            val alpha = if (present) 255 else 96
            val iconWidth = 22f
            val iconHeight = 34f
            val indicatorWidth = 6f
            val indicatorHeight = 18f
            drawStatusDrawable(icon, left, centerY, iconWidth, iconHeight, alpha)
            drawStatusDrawable(
                batteryIndicator(level),
                left + iconWidth + 8f,
                centerY,
                indicatorWidth,
                indicatorHeight,
                alpha,
            )
            // Numeric percentage beside the gauge. Unknown (-1) shows "--".
            label(
                if (level < 0) "--" else "$level%",
                left + iconWidth + 16f,
                centerY,
                40f,
                19f,
                MUTED,
            )
            if (charging) {
                drawStatusDrawable(
                    R.drawable.ic_cv10_statusbar_charging,
                    left + iconWidth + 58f,
                    centerY,
                    12f,
                    17f,
                )
            }
        }

        canvas.drawColor(BACKGROUND)
        val statusY = 42f
        statusItem(R.drawable.ic_cv10_statusbar_phone, 760f, statusY, phoneBattery, phoneCharging)
        statusItem(
            R.drawable.ic_icon_statusbar_leftcontroller, 880f, statusY, kitLeftBattery,
            present = kitLeftBattery >= 0,
        )
        statusItem(
            R.drawable.ic_icon_statusbar_rightcontroller, 980f, statusY, kitRightBattery,
            present = kitRightBattery >= 0,
        )
        statusItem(
            R.drawable.ic_icon_statusbar_controller_generic, 1080f, statusY, cf20Battery,
            present = cf20Connected,
        )

        label(getString(R.string.cv10_spatial_title), 48f, 116f, 440f, 52f, Color.WHITE, true)
        button(R.string.cv10_spatial_xr_apps, RectF(516f, 82f, 738f, 150f), xrOnly) {
            xrOnly = true
            page = 0
            updatePanel()
        }
        button(R.string.cv10_spatial_all_apps, RectF(756f, 82f, 980f, 150f), !xrOnly) {
            xrOnly = false
            page = 0
            updatePanel()
        }
        button(R.string.cv10_spatial_close, RectF(1000f, 82f, 1232f, 150f), false) { close() }

        if (entries.isEmpty()) {
            label(getString(R.string.cv10_spatial_empty), 48f, 380f, 1184f, 38f, MUTED)
        }
        entries.drop(page * PAGE_SIZE).take(PAGE_SIZE).forEachIndexed { index, app ->
            val tileWidth = 582f
            val tileHeight = 124f
            val left = if (entries.size == 1) (PANEL_WIDTH - tileWidth) / 2f else 48f + (index % 2) * 602f
            val top = if (entries.size == 1) {
                (PANEL_HEIGHT - tileHeight) / 2f + 20f
            } else {
                190f + (index / 2) * 142f
            }
            val rect = RectF(left, top, left + tileWidth, top + tileHeight)
            rounded(rect, 20f, TILE)
            val icon = try {
                packageManager.getActivityIcon(app.component)
            } catch (_: PackageManager.NameNotFoundException) {
                packageManager.defaultActivityIcon
            }
            icon.setBounds((left + 30f).toInt(), (top + 31f).toInt(), (left + 96f).toInt(), (top + 97f).toInt())
            icon.draw(canvas)
            val textLeft = left + 122f
            val textRight = if (app.isXr) rect.right - 116f else rect.right - 26f
            if (app.isXr) {
                val badge = RectF(rect.right - 98f, top + 38f, rect.right - 28f, top + 90f)
                rounded(badge, 13f, ACCENT)
                label("XR", badge.left + 18f, badge.centerY(), 42f, 25f, DARK_TEXT, true)
            }
            label(app.label, textLeft, rect.centerY() - 16f, textRight - textLeft, 36f, Color.WHITE, true)
            label(app.component.packageName, textLeft, rect.centerY() + 24f, rect.right - 24f - textLeft, 22f, MUTED, ellipsis = TextUtils.TruncateAt.MIDDLE)
            targets.add(HitTarget(rect) {
                directLaunch.select(app) { close(app) }
            })
        }

        val previous: (() -> Unit)? = if (page > 0) ({ page--; updatePanel() }) else null
        val next: (() -> Unit)? = if (page < lastPage) ({ page++; updatePanel() }) else null
        button(R.string.cv10_spatial_previous, RectF(48f, 613f, 278f, 683f), false, previous)
        label("${page + 1} / ${lastPage + 1}", 590f, 648f, 150f, 29f, MUTED)
        button(R.string.cv10_spatial_next, RectF(1002f, 613f, 1232f, 683f), false, next)

        hitTargets = targets
        state.setPointerTargets(targets.map { it.bounds })
        state.updatePanel(bitmap)
    }

    @Keep
    private external fun nativeRun(
        context: Context,
        state: SpatialLauncherState,
        runtimeManifest: String?,
        useBundledRuntime: Boolean,
    ): String?

    private data class HitTarget(val bounds: RectF, val action: () -> Unit)

    private companion object {
        private const val TAG = "Cv10SpatialLauncher"
        private const val PAGE_SIZE = 6
        private const val STARTUP_NOTICE_MILLIS = 15_000L
        private const val BATTERY_REFRESH_MILLIS = 2_000L
        private const val MONADO_CONNECT_ACTION = "org.freedesktop.monado.ipc.CONNECT"
        private const val XR_APP_HANDOFF_MILLIS = 3_000L
        private val BACKGROUND = Color.rgb(18, 24, 36)
        private val PHONE_BACKGROUND = Color.rgb(14, 19, 28)
        private val TILE = Color.rgb(42, 55, 77)
        private val DISABLED = Color.rgb(27, 36, 51)
        private val MUTED = Color.rgb(185, 203, 225)
        private val ACCENT = Color.rgb(147, 231, 207)
        private val DARK_TEXT = Color.rgb(10, 40, 34)
    }
}

/** Single-writer render commands shared by the Android UI and the OpenXR frame loop. */
@Keep
internal class SpatialLauncherState(
    private val onPointerClick: (Float, Float) -> Unit = { _, _ -> },
    private val onControllerBack: () -> Unit = {},
    private val onReady: () -> Unit,
) {
    private val panel = AtomicReference<Bitmap>()
    private val recenterCount = AtomicInteger()

    @Volatile private var pointerTargets = emptyList<RectF>()

    @Volatile var stop = false
    @Volatile var ready = false
        private set

    fun updatePanel(bitmap: Bitmap) {
        panel.getAndSet(bitmap)?.recycle()
    }

    fun takePanel(): Bitmap? = panel.getAndSet(null)

    fun setPointerTargets(bounds: List<RectF>) {
        pointerTargets = bounds
    }

    fun pointerTarget(x: Float, y: Float): Boolean {
        val canvasX = (x + 1f) * PANEL_WIDTH / 2f
        val canvasY = (y + 1f) * PANEL_HEIGHT / 2f
        return pointerTargets.any { it.contains(canvasX, canvasY) }
    }

    fun pointerClick(x: Float, y: Float) = onPointerClick(x, y)

    fun controllerBack() = onControllerBack()

    fun recenter() {
        val generation = recenterCount.incrementAndGet()
        Log.i("Cv10RecenterProbe", "launcher_recenter generation=$generation ns=${System.nanoTime()}")
    }

    fun recenterGeneration(): Int = recenterCount.get()

    fun shouldStop(): Boolean = stop

    fun updateReady(ready: Boolean) {
        this.ready = ready
        if (ready) onReady()
    }
}
