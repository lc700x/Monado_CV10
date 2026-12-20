// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.openxr_runtime

import android.app.PendingIntent
import android.content.*
import android.hardware.display.DisplayManager
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.*
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.navigation.NavigationBarView
import com.google.android.material.navigationrail.NavigationRailView
import dagger.hilt.android.AndroidEntryPoint
import java.text.NumberFormat
import java.util.concurrent.Executors
import javax.inject.Inject
import org.freedesktop.monado.android_common.AboutActivity
import org.freedesktop.monado.android_common.Cv10UsbAccess
import org.freedesktop.monado.auxiliary.Cv10AudioRouting
import org.freedesktop.monado.auxiliary.Cv10ControllerRoles
import org.freedesktop.monado.auxiliary.Cv10DisplayPortDiagnostics
import org.freedesktop.monado.auxiliary.Cv10RefreshLease
import org.freedesktop.monado.auxiliary.Cv10VrRecording
import org.freedesktop.monado.auxiliary.MonadoView
import org.freedesktop.monado.openxr_runtime.R.string as S

@AndroidEntryPoint
class Cv10HomeActivity : AppCompatActivity(), DisplayManager.DisplayListener {
    @Inject lateinit var actions: AboutMenuWithCardboard
    private lateinit var page: LinearLayout
    private lateinit var nav: NavigationBarView
    private val directLaunch = Cv10DirectLaunch(this)
    private val brightnessUsb = Cv10UsbLaunch(this) { message(getString(S.cv10_brightness_usb)) }
    private val recoveryUsb =
        Cv10UsbLaunch(this) { message(getString(S.desk_recovery_unavailable)) }
    private var appsGeneration = 0
    private val appWorker = Executors.newSingleThreadExecutor()
    private val modelPicker =
        registerForActivityResult(
            androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
        ) { uri ->
            uri?.let {
                appWorker.execute {
                    val result = runCatching {
                        org.freedesktop.monado.auxiliary.Cv10ModelStore.importModel(this, it)
                    }
                    runOnUiThread {
                        if (!isDestroyed)
                            message(
                                result.exceptionOrNull()?.localizedMessage
                                    ?: getString(S.desk_model_done)
                            )
                    }
                }
            }
        }
    private val worker = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())
    private val refreshDevice = Runnable {
        if (isResumed) {
            if (section == DEVICE) device()
            refreshLab()
            refreshCompatibility()
        }
    }
    private val recordingChanged = Runnable { notifyDevice() }
    private var brokerSlow = false
    private val brokerDeadline = Runnable {
        brokerSlow = querying
        notifyDevice()
    }
    private var section = DEVICE
    private var sub = 0
    private var active: String? = null
    private var checked = false
    private var isResumed = false
    private var querying = false
    private var queryAgain = false
    private var displayedStatus = ""
    private var promptedGlass: Int? = null
    private var authorizingServices = false
    private var restartingDisplay = false
    private var recoveringDisplay = false
    private var recoveryResult: Int? = null
    private var compatibilityContent: LinearLayout? = null
    private var displayedCompatibility: Cv10Compatibility.Report? = null
    private var dpSourceAdvertised = false
    private var dpSourceRead = false
    private var dpSourceReading = false
    private val dm by lazy { getSystemService(DisplayManager::class.java) }
    private val usb by lazy { getSystemService(UsbManager::class.java) }
    private val refreshUi by lazy {
        Cv10RatePage(this) {
            displayedStatus = ""
            if (isResumed) notifyDevice()
        }
    }
    private val changes =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == UsbManager.ACTION_USB_DEVICE_DETACHED) promptedGlass = null
                notifyDevice()
            }
        }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        section = state?.getInt("section", DEVICE) ?: DEVICE
        sub = state?.getInt("sub", 0) ?: 0
        if (sub == S.desk_refresh) {
            section = DEVICE
            sub = 0
        }
        if (state == null && Cv10Compatibility.claimFirstLaunch(this)) {
            section = SETTINGS
            sub = S.cv10_compat_title
        }
        promptedGlass = state?.takeIf { it.containsKey("prompted_glass") }?.getInt("prompted_glass")
        val wide = resources.configuration.screenWidthDp >= 600
        val root = LinearLayout(this).apply { orientation = if (wide) 0 else 1 }
        nav = if (wide) NavigationRailView(this) else BottomNavigationView(this)
        val scroll = ScrollView(this).apply { isFillViewport = true }
        page =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(if (wide) 36 else 20), dp(20), dp(if (wide) 36 else 20), dp(24))
            }
        scroll.addView(page)
        if (wide) root.addView(nav, LinearLayout.LayoutParams(-2, -1))
        root.addView(
            scroll,
            if (wide) LinearLayout.LayoutParams(0, -1, 1f) else LinearLayout.LayoutParams(-1, 0, 1f),
        )
        if (!wide) root.addView(nav, LinearLayout.LayoutParams(-1, -2))
        listOf(
                Triple(DEVICE, S.desk_device, R.drawable.cv10_nav_glasses),
                Triple(APPS, S.desk_apps, R.drawable.cv10_nav_apps),
                Triple(SETTINGS, S.desk_settings, R.drawable.cv10_nav_settings),
            )
            .forEach { (id, label, icon) -> nav.menu.add(0, id, id, label).setIcon(icon) }
        nav.selectedItemId = section
        nav.setOnItemSelectedListener {
            section = it.itemId
            sub = 0
            render()
            scroll.scrollTo(0, 0)
            true
        }
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, false)
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val edges =
                insets.getInsets(
                    androidx.core.view.WindowInsetsCompat.Type.systemBars() or
                        androidx.core.view.WindowInsetsCompat.Type.displayCutout()
                )
            view.setPadding(edges.left, edges.top, edges.right, edges.bottom)
            androidx.core.view.WindowInsetsCompat.CONSUMED
        }
        // Install the content so the window has a decor view before requesting its insets
        // controller.
        setContentView(root)
        val light =
            resources.configuration.uiMode and
                android.content.res.Configuration.UI_MODE_NIGHT_MASK !=
                android.content.res.Configuration.UI_MODE_NIGHT_YES
        androidx.core.view.WindowCompat.getInsetsController(window, root).apply {
            isAppearanceLightStatusBars = light
            isAppearanceLightNavigationBars = light
        }
        window.statusBarColor = getColor(R.color.cv10_ui_surface)
        window.navigationBarColor = getColor(R.color.cv10_ui_surface)
        render()
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putInt("section", section)
        out.putInt("sub", sub)
        promptedGlass?.let { out.putInt("prompted_glass", it) }
    }

    override fun onResume() {
        super.onResume()
        isResumed = true
        Cv10VrRecording.addListener(recordingChanged)
        dm.registerDisplayListener(this, ui)
        val filter =
            IntentFilter(UsbManager.ACTION_USB_DEVICE_ATTACHED).apply {
                addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
                addAction(packageName + ".CV10_USB")
                addAction(packageName + ".KIT_USB_PERMISSION")
            }
        androidx.core.content.ContextCompat.registerReceiver(
            this,
            changes,
            filter,
            androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        Cv10KitTrackingService.autoStart(this)
        Cv10RefreshLease.recoverFromHome(this)
        Cv10AudioRouting.get(this).recoverAfterExit()
        refreshUi.resume()
        queryBroker()
        render()
    }

    override fun onPause() {
        directLaunch.onPause()
        isResumed = false
        unregisterReceiver(changes)
        dm.unregisterDisplayListener(this)
        Cv10VrRecording.removeListener(recordingChanged)
        ui.removeCallbacks(refreshDevice)
        super.onPause()
    }

    override fun onStop() {
        directLaunch.cancel()
        super.onStop()
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        refreshUi.close()
        appWorker.shutdownNow()
        worker.shutdownNow()
        super.onDestroy()
    }

    override fun onWindowFocusChanged(focus: Boolean) {
        super.onWindowFocusChanged(focus)
        if (focus && isResumed) {
            directLaunch.onWindowFocused()
            brightnessUsb.onWindowFocused()
            recoveryUsb.onWindowFocused()
            notifyDevice()
        }
    }

    private fun notifyDevice() {
        ui.removeCallbacks(refreshDevice)
        ui.postDelayed(refreshDevice, 160)
    }

    override fun onDisplayAdded(id: Int) = notifyDevice()

    override fun onDisplayRemoved(id: Int) = notifyDevice()

    override fun onDisplayChanged(id: Int) = notifyDevice()

    private fun queryBroker() {
        if (querying) {
            queryAgain = true
            return
        }
        querying = true
        brokerSlow = false
        ui.postDelayed(brokerDeadline, 2000)
        worker.execute {
            val result = Cv10RuntimeBroker.activePackage(applicationContext)
            runOnUiThread {
                ui.removeCallbacks(brokerDeadline)
                brokerSlow = false
                querying = false
                if (!isDestroyed) {
                    active = result
                    checked = true
                    notifyDevice()
                    if (queryAgain && isResumed) {
                        queryAgain = false
                        queryBroker()
                    }
                }
            }
        }
    }

    private fun dp(n: Int) = (resources.displayMetrics.density * n + .5f).toInt()

    private fun heading(label: Int) {
        page.addView(
            TextView(this).apply {
                text = getString(label)
                textSize = 30f
                setTypeface(typeface, 1)
                setPadding(0, dp(8), 0, dp(16))
                androidx.core.view.ViewCompat.setAccessibilityHeading(this, true)
            }
        )
    }

    private fun line(text: String, target: LinearLayout = page) {
        target.addView(
            TextView(this).apply {
                this.text = text
                textSize = 16f
                setPadding(0, dp(5), 0, dp(5))
            }
        )
    }

    private fun button(
        label: String,
        target: LinearLayout = page,
        primary: Boolean = false,
        action: () -> Unit,
    ): MaterialButton {
        val b =
            MaterialButton(
                    this,
                    null,
                    if (primary) com.google.android.material.R.attr.materialButtonStyle
                    else com.google.android.material.R.attr.materialButtonOutlinedStyle,
                )
                .apply {
                    text = label
                    isAllCaps = false
                    minHeight = dp(48)
                    gravity = Gravity.CENTER
                    setOnClickListener { action() }
                }
        target.addView(b, LinearLayout.LayoutParams(-1, -2))
        return b
    }

    private fun row(label: Int, target: LinearLayout = page, action: () -> Unit) {
        target.addView(
            MaterialButton(this, null, androidx.appcompat.R.attr.borderlessButtonStyle).apply {
                text = getString(label)
                textSize = 16f
                isAllCaps = false
                gravity = Gravity.CENTER_VERTICAL or Gravity.START
                minHeight = dp(52)
                setTextColor(getColor(R.color.cv10_ui_ink))
                setPadding(dp(16), dp(4), dp(12), dp(4))
                setOnClickListener { action() }
            },
            LinearLayout.LayoutParams(-1, -2),
        )
    }

    private lateinit var deviceCards: LinearLayout

    private fun card(
        title: Int,
        description: String,
        label: Int,
        secondary: Pair<Int, () -> Unit>? = null,
        action: () -> Unit,
    ) {
        val content =
            LinearLayout(this).apply {
                orientation = 1
                setPadding(dp(20), dp(16), dp(20), dp(12))
            }
        content.addView(
            ImageView(this).apply {
                setImageResource(R.drawable.cv10_nav_glasses)
                setColorFilter(getColor(R.color.cv10_ui_primary))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            LinearLayout.LayoutParams(dp(60), dp(56)),
        )
        content.addView(
            TextView(this).apply {
                setTextColor(getColor(R.color.cv10_ui_ink))
                setText(title)
                textSize = 22f
                setTypeface(typeface, 1)
            }
        )
        line(description, content)
        button(getString(label), content, true, action)
        secondary?.let { (secondaryLabel, secondaryAction) ->
            button(getString(secondaryLabel), content, false, secondaryAction)
        }
        deviceCards.addView(
            MaterialCardView(this).apply {
                radius = dp(20).toFloat()
                cardElevation = 0f
                strokeWidth = 0
                setCardBackgroundColor(getColor(R.color.cv10_ui_tint))
                addView(content)
            },
            deviceColumn(),
        )
    }

    internal fun message(text: String) {
        MaterialAlertDialogBuilder(this)
            .setMessage(text)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun volumeKeyServiceEnabled(): Boolean {
        val service = ComponentName(this, Cv10PhoneVolumeKeyService::class.java)
        val enabled =
            Settings.Secure.getString(
                contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            )
        return enabled.orEmpty().split(':').any { ComponentName.unflattenFromString(it) == service }
    }

    private fun openVolumeKeySettings() {
        try {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        } catch (_: ActivityNotFoundException) {
            message(getString(S.cv10_volume_service_enable_hint, getString(S.cv10_volume_service)))
        }
    }

    private fun authorizeSystemServices() {
        if (authorizingServices) return
        refreshUi.runAuthorized {
            authorizingServices = true
            notifyDevice()
            Cv10RefreshLease.get(this).enableSystemAccess { granted ->
                if (isDestroyed) return@enableSystemAccess
                authorizingServices = false
                val missing = mutableListOf<String>()
                if ((granted and Cv10RefreshLease.ACCESS_VOLUME_KEYS) == 0)
                    missing.add(getString(S.cv10_volume_service))
                if ((granted and Cv10RefreshLease.ACCESS_OVERLAY) == 0)
                    missing.add(getString(S.desk_allowoverlay))
                if (!refreshUi.enablePersistentFromSetup()) missing.add(getString(S.desk_hold))
                if (missing.isNotEmpty() && isResumed) {
                    message(getString(S.desk_setup_incomplete, missing.joinToString("\n")))
                }
                notifyDevice()
            }
        }
    }

    private fun restartCv10Display(displayId: Int) {
        refreshUi.runAuthorized {
            if (isDestroyed || restartingDisplay || recoveringDisplay) return@runAuthorized
            restartingDisplay = true
            refreshLab()
            Cv10RefreshLease.get(this).restartExternalDisplay(displayId) { result ->
                restartingDisplay = false
                if (isDestroyed) return@restartExternalDisplay
                refreshLab()
                val status =
                    if (result == 1) S.desk_display_restarted else S.desk_display_restart_failed
                Toast.makeText(this, status, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun refreshLab() {
        if (section == SETTINGS && sub == S.desk_lab) render()
    }

    private fun recoverCv10Display() {
        if (
            isDestroyed ||
                section != SETTINGS ||
                sub != S.desk_lab ||
                recoveringDisplay ||
                restartingDisplay
        )
            return
        if (recoveryUsb.isWaiting || recoveryUsb.requestIfMissing(::recoverCv10Display)) return
        recoveringDisplay = true
        recoveryResult = null
        refreshLab()
        worker.execute {
            val result = Cv10PanelWake.recoverDisplay(applicationContext)
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                recoveringDisplay = false
                recoveryResult =
                    when (result) {
                        Cv10PanelRecovery.Result.DISPLAY_RETURNED -> S.desk_recovery_returned
                        Cv10PanelRecovery.Result.DISPLAY_MISSING -> S.desk_recovery_missing
                        Cv10PanelRecovery.Result.NO_DISCONNECT -> S.desk_recovery_no_disconnect
                        Cv10PanelRecovery.Result.ON_UNCONFIRMED -> S.desk_recovery_on_unconfirmed
                        Cv10PanelRecovery.Result.BUSY -> S.desk_recovery_working
                        else -> S.desk_recovery_unavailable
                    }
                refreshLab()
            }
        }
    }

    private fun displayLab() {
        val panel =
            MonadoView.findCv10(this)?.takeIf {
                it.displayId > 0 && MonadoView.hasCv10DisplayIdentity(it)
            }
        val available = panel != null && Cv10UsbAccess.find(usb) != null
        val busy = restartingDisplay || recoveringDisplay
        line(getString(S.desk_recovery_summary))
        button(
                getString(if (recoveringDisplay) S.desk_recovery_working else S.desk_recovery_start)
            ) {
                MaterialAlertDialogBuilder(this)
                    .setTitle(S.desk_recovery_start)
                    .setMessage(S.desk_recovery_confirm)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(android.R.string.ok) { _, _ -> recoverCv10Display() }
                    .show()
            }
            .isEnabled = available && !busy
        recoveryResult?.let { line(getString(it)) }
        if (Cv10RefreshLease.supportedPhone(this)) {
            val label = if (restartingDisplay) S.desk_display_restarting else S.desk_display_restart
            button(getString(label)) { panel?.let { restartCv10Display(it.displayId) } }.isEnabled =
                panel != null && !busy
        }
    }

    internal fun link(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: ActivityNotFoundException) {
            message(getString(S.desk_browser))
        }
    }

    private fun findKitDevice() =
        usb.deviceList.values.firstOrNull {
            it.vendorId == Cv10KitReport.VENDOR_ID && it.productId == Cv10KitReport.PRODUCT_ID
        }

    private fun requestKitUsbPermission() {
        val kit = findKitDevice()
        if (kit == null) {
            message(getString(S.desk_kit_usbhelp))
            return
        }
        if (usb.hasPermission(kit)) {
            Toast.makeText(this, S.desk_granted, Toast.LENGTH_SHORT).show()
            return
        }
        val grant = Intent(packageName + ".KIT_USB_PERMISSION").setPackage(packageName)
        try {
            usb.requestPermission(
                kit,
                PendingIntent.getBroadcast(this, 0, grant, PendingIntent.FLAG_IMMUTABLE),
            )
        } catch (failure: RuntimeException) {
            message(failure.message ?: getString(S.desk_kit_usbhelp))
        }
    }

    private fun installed(pkg: String) =
        try {
            packageManager.getApplicationInfo(pkg, 0)
            true
        } catch (_: android.content.pm.PackageManager.NameNotFoundException) {
            false
        }

    private fun deviceColumn() =
        if (resources.configuration.screenWidthDp >= 720) LinearLayout.LayoutParams(0, -2, 1f)
        else LinearLayout.LayoutParams(-1, -2)

    private fun device() {
        val glass = Cv10UsbAccess.find(usb)
        val panel = MonadoView.findCv10(this)
        val mode = panel?.mode
        val output =
            mode?.let {
                val hz =
                    NumberFormat.getNumberInstance(resources.configuration.locales[0])
                        .apply {
                            maximumFractionDigits = 2
                            isGroupingUsed = false
                        }
                        .format(it.refreshRate)
                getString(S.desk_panel_mode, it.physicalWidth, it.physicalHeight, hz)
            } ?: getString(S.desk_panel_waiting)
        val allowed = glass != null && usb.hasPermission(glass)
        val overlayAllowed = Settings.canDrawOverlays(this)
        val volumeKeys = volumeKeyServiceEnabled()
        val refresh = refreshUi.summary()
        val recordLabel = Cv10VrRecording.buttonLabel()
        val headsetAudio = Cv10AudioRouting.prefersHeadset(this)
        val audioAccess = Cv10AudioRouting.authorized()
        val audioRestore = Cv10AudioRouting.get(this).restorePending()
        if (glass == null) promptedGlass = null
        if (
            isResumed &&
                checked &&
                active == packageName &&
                glass != null &&
                !allowed &&
                promptedGlass != glass.deviceId
        ) {
            promptedGlass = glass.deviceId
            Cv10UsbAccess.request(this, usb, glass)
        }
        val kitDevice = findKitDevice()
        val kitAllowed = kitDevice != null && usb.hasPermission(kitDevice)
        val kitStatus =
            when {
                kitDevice == null -> getString(S.desk_absent)
                !kitAllowed -> getString(S.desk_denied)
                Cv10KitTrackingService.busy() -> "Tracking"
                else -> "Ready"
            }
        val storedLeft = Cv10ControllerRoles.storedLeftDevice(this)
        val storedRight = Cv10ControllerRoles.storedRightDevice(this)
        fun handName(value: Int) =
            getString(
                when (value) {
                    Cv10ControllerRoles.DEVICE_AUTO -> S.cv10_hand_auto
                    Cv10ControllerRoles.DEVICE_NONE -> S.cv10_hand_off
                    Cv10ControllerRoles.DEVICE_PHONE -> S.cv10_hand_phone
                    Cv10ControllerRoles.DEVICE_CF20 -> S.cv10_hand_cf20
                    else -> S.cv10_hand_kit
                }
            )
        val state =
            listOf(
                    overlayAllowed,
                    volumeKeys,
                    refresh,
                    authorizingServices,
                    recordLabel,
                    headsetAudio,
                    audioAccess,
                    audioRestore,
                    checked,
                    brokerSlow,
                    active,
                    installed(BROKER),
                    glass?.deviceId,
                    allowed,
                    panel?.displayId,
                    output,
                    kitStatus,
                    storedLeft,
                    storedRight,
                )
                .joinToString("|")
        if (state == displayedStatus && page.childCount > 0) return
        displayedStatus = state
        page.removeAllViews()
        heading(S.desk_device)
        line(getString(S.desk_panel) + " · " + output, page)
        // Screenshot/recording shortcuts live on the in-session phone pad
        // (they need an app in the foreground), not on this desktop page.
        val audioChoice =
            getString(if (headsetAudio) S.desk_audio_headset else S.desk_audio_default)
        button(getString(S.desk_audio) + " · " + audioChoice) { selectAudioOutput() }
        if (audioRestore) {
            row(S.desk_audio_restore) {
                refreshUi.runAuthorized { Cv10AudioRouting.get(this).recoverAfterExit() }
            }
        } else if (headsetAudio && !audioAccess) line(getString(S.desk_audio_authorize))
        deviceCards =
            LinearLayout(this).apply {
                orientation = if (resources.configuration.screenWidthDp >= 720) 0 else 1
            }
        page.addView(deviceCards)
        val kitPrompt: Pair<Int, () -> Unit>? =
            if (kitDevice != null && !kitAllowed) S.desk_kit_usb_allow to ::requestKitUsbPermission
            else null
        when {
            !checked && brokerSlow ->
                card(S.desk_guide, getString(S.desk_slow), S.desk_select, kitPrompt) {
                    if (!Cv10RuntimeBroker.open(this))
                        link("https://play.google.com/store/apps/details?id=" + BROKER)
                }
            !checked ->
                card(S.desk_guide, getString(S.desk_check), S.desk_retry, kitPrompt, ::queryBroker)
            active != packageName &&
                !installed(BROKER) &&
                !installed("org.khronos.openxr.system_runtime_broker") ->
                card(S.desk_guide, getString(S.desk_brokerhelp), S.desk_install, kitPrompt) {
                    MaterialAlertDialogBuilder(this)
                        .setTitle(S.desk_install)
                        .setMessage(S.desk_brokerhelp)
                        .setPositiveButton("Google Play") { _, _ ->
                            link("https://play.google.com/store/apps/details?id=" + BROKER)
                        }
                        .setNeutralButton(S.desk_nostore) { _, _ ->
                            link(
                                "https://github.com/RayforLoy/Monado_CV10/releases/download/v0.1.4-rc.6/Khronos-OpenXR-Runtime-Broker-1.0.0.apk"
                            )
                        }
                        .show()
                }
            active != packageName ->
                card(
                    S.desk_guide,
                    getString(S.desk_selecthelp, packageName),
                    S.desk_select,
                    kitPrompt,
                ) {
                    if (!Cv10RuntimeBroker.open(this))
                        link(
                            "https://github.com/RayforLoy/Monado_CV10/releases/download/v0.1.4-rc.6/Khronos-OpenXR-Runtime-Broker-1.0.0.apk"
                        )
                }
            glass == null ->
                card(S.desk_connect, getString(S.desk_cablehelp), S.desk_howto, kitPrompt) {
                    message(getString(S.desk_cablehelp) + "\n\n" + getString(S.desk_displayhelp))
                }
            !allowed ->
                card(S.desk_usb, getString(S.desk_usbhelp), S.desk_usb, kitPrompt) {
                    Cv10UsbAccess.request(this, usb, glass)
                }
            panel == null ->
                card(S.desk_external, getString(S.desk_displayhelp), S.desk_system, kitPrompt) {
                    displaySettings()
                }
            else ->
                card(S.desk_ready, getString(S.desk_readyhelp), S.desk_open, kitPrompt) {
                    nav.selectedItemId = APPS
                }
        }
        val readings =
            LinearLayout(this).apply {
                orientation = 1
                setPadding(dp(16), dp(16), dp(12), dp(12))
            }
        deviceCards.addView(readings, deviceColumn())
        readings.addView(
            TextView(this).apply {
                setText(S.desk_connection)
                textSize = 20f
                setTypeface(typeface, 1)
            }
        )
        line(
            "USB · " +
                getString(
                    if (allowed) S.desk_granted
                    else if (glass != null) S.desk_denied else S.desk_absent
                ),
            readings,
        )
        line(
            getString(S.desk_runtime) +
                " · " +
                (if (!checked) getString(S.desk_check)
                else if (active == packageName) getString(R.string.app_name)
                else active ?: getString(S.desk_none)),
            readings,
        )
        line("6DoF Kit · " + kitStatus, readings)
        button(getString(S.desk_kit), readings) { open(Cv10KitActivity::class.java) }
        button(getString(S.cv10_controller_title), readings) { action(R.id.cv10_controller) }
        line(
            getString(S.cv10_phone_left) +
                ": " +
                handName(storedLeft) +
                " · " +
                getString(S.cv10_phone_right) +
                ": " +
                handName(storedRight),
            readings,
        )
        button(getString(S.cv10_hand_mapping), readings) {
            showPhoneRoles()
            // The dialog saves asynchronously; device() early-returns while
            // state is unchanged, so reposting notifyDevice is harmless.
            listOf(1000L, 3000L, 8000L).forEach { delay ->
                ui.postDelayed({ if (isResumed) notifyDevice() }, delay)
            }
        }
        button(getString(S.cv10_map_title), readings) { action(R.id.cv10_cf20_mapping) }
        button(getString(org.freedesktop.monado.ipc.R.string.cv10_pad_layout_title), readings) {
            action(R.id.cv10_phone_pad_layout)
        }
        heading(S.desk_system_services)
        if (Cv10RefreshLease.supportedPhone(this)) {
            button(
                    getString(if (authorizingServices) S.desk_setup_busy else S.desk_setup_all),
                    primary = true,
                ) {
                    authorizeSystemServices()
                }
                .isEnabled = !authorizingServices
            line(getString(S.desk_setup_help))
        }
        button(
            getString(S.cv10_volume_service) +
                " · " +
                getString(if (volumeKeys) S.desk_granted else S.desk_denied)
        ) {
            openVolumeKeySettings()
        }
        button(getString(S.desk_refresh) + " · " + refresh) { refreshUi.choose() }
        button(
            getString(S.desk_allowoverlay) +
                " · " +
                getString(if (overlayAllowed) S.desk_granted else S.desk_denied)
        ) {
            openOverlaySettings()
        }
        row(S.desk_power) {
            startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + packageName),
                )
            )
        }
        button(getString(S.desk_cable_update)) {
            startActivity(Intent().setClassName(this, "org.cv10.cabletool.MainActivity"))
        }
    }

    internal fun displaySettings() {
        try {
            startActivity(Intent(Settings.ACTION_DISPLAY_SETTINGS))
        } catch (_: ActivityNotFoundException) {
            message(getString(S.desk_displayhelp))
        }
    }

    private fun selectAudioOutput() {
        val headset = Cv10AudioRouting.prefersHeadset(this)
        MaterialAlertDialogBuilder(this)
            .setTitle(S.desk_audio)
            .setSingleChoiceItems(
                arrayOf(getString(S.desk_audio_default), getString(S.desk_audio_headset)),
                if (headset) 1 else 0,
            ) { dialog, index ->
                dialog.dismiss()
                Cv10AudioRouting.setHeadset(this, index == 1)
                notifyDevice()
                if (index == 1 && !Cv10AudioRouting.authorized())
                    refreshUi.runAuthorized(::notifyDevice)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun child(id: Int) {
        sub = id
        render()
    }

    private fun showGlassesBrightness() {
        if (brightnessUsb.requestIfMissing(::showGlassesBrightness)) return
        val content =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(24), dp(16), dp(24), dp(4))
            }
        val status = TextView(this).apply { setText(S.cv10_brightness_reading) }
        val slider =
            SeekBar(this).apply {
                max = Cv10GlassesBrightness.MAX
                isEnabled = false
                contentDescription = getString(S.cv10_glasses_brightness)
            }
        content.addView(status)
        content.addView(slider)
        val dialog =
            MaterialAlertDialogBuilder(this)
                .setTitle(S.cv10_glasses_brightness)
                .setView(content)
                .setNegativeButton(S.cv10_brightness_done, null)
                .setPositiveButton(S.cv10_brightness_apply, null)
                .show()
        val apply = dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE)
        var confirmed = Cv10GlassesBrightness.READ
        fun load(level: Int) {
            status.setText(S.cv10_brightness_reading)
            slider.isEnabled = false
            apply.isEnabled = false
            worker.execute {
                val result = Cv10GlassesBrightness.access(applicationContext, level)
                runOnUiThread {
                    if (isDestroyed || !dialog.isShowing) return@runOnUiThread
                    if (result >= 0) {
                        confirmed = result
                        slider.progress = result
                        slider.isEnabled = true
                        status.text = getString(S.cv10_brightness_level, result)
                    } else {
                        confirmed = Cv10GlassesBrightness.READ
                        status.setText(
                            if (result == Cv10GlassesBrightness.UNAVAILABLE) S.cv10_brightness_usb
                            else S.cv10_brightness_failed
                        )
                    }
                    apply.setText(
                        if (confirmed >= 0) S.cv10_brightness_apply else S.cv10_brightness_retry
                    )
                    apply.isEnabled = confirmed < 0
                }
            }
        }
        slider.setOnSeekBarChangeListener(
            object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(view: SeekBar, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        status.text = getString(S.cv10_brightness_level, progress)
                        apply.isEnabled = progress != confirmed
                    }
                }

                override fun onStartTrackingTouch(view: SeekBar) = Unit

                override fun onStopTrackingTouch(view: SeekBar) = Unit
            }
        )
        apply.setOnClickListener {
            load(if (confirmed >= 0) slider.progress else Cv10GlassesBrightness.READ)
        }
        load(Cv10GlassesBrightness.READ)
    }

    private fun open(type: Class<*>) {
        startActivity(Intent(this, type))
    }

    private fun action(id: Int) {
        val menu = PopupMenu(this, page).menu
        actions.onCreateOptionsMenu(menuInflater, menu)
        menu.findItem(id)?.let { actions.onOptionsItemSelected(this, it) }
    }

    private fun readDpSource() {
        if (dpSourceReading) return
        dpSourceReading = true
        Cv10DisplayPortDiagnostics.inspectSourceCapability { advertised ->
            dpSourceReading = false
            dpSourceRead = true
            dpSourceAdvertised = advertised
            if (!isDestroyed && isResumed) refreshCompatibility()
        }
    }

    private fun refreshCompatibility() {
        val content = compatibilityContent ?: return
        val report =
            Cv10Compatibility.inspect(
                this,
                dpSourceAdvertised,
                checked,
                installed(BROKER) || installed("org.khronos.openxr.system_runtime_broker"),
                active,
            )
        if (report == displayedCompatibility) return
        displayedCompatibility = report
        content.removeAllViews()
        line(getString(report.summary), content)
        for (check in report.checks) {
            content.addView(
                TextView(this).apply {
                    text = getString(check.title) + " · " + getString(check.status.label)
                    textSize = 16f
                    setTypeface(typeface, 1)
                    setPadding(0, dp(14), 0, 0)
                    androidx.core.view.ViewCompat.setAccessibilityHeading(this, true)
                }
            )
            line(check.detail, content)
            if (check.title == S.cv10_compat_usb && report.canAuthorizeUsb) {
                button(getString(S.desk_usb), content) {
                    Cv10UsbAccess.find(usb)?.let { Cv10UsbAccess.request(this, usb, it) }
                }
            }
        }
    }

    private fun render() {
        compatibilityContent = null
        displayedCompatibility = null
        if (section == DEVICE) {
            device()
            return
        }
        displayedStatus = ""
        page.removeAllViews()
        if (sub != 0)
            row(
                when (sub) {
                    S.cv10_pose_settings -> S.cv10_pose_back
                    S.cv10_compat_title -> S.desk_diagnostics
                    else -> S.desk_back_settings
                }
            ) {
                backToGroup()
            }
        heading(if (sub != 0) sub else if (section == APPS) S.desk_apps else S.desk_settings)
        if (section == APPS) {
            val container = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            page.addView(container)
            val generation = ++appsGeneration
            line(getString(S.desk_check), container)
            appWorker.execute {
                val apps = Cv10AppCatalog.load(applicationContext).filter { it.isXr }
                runOnUiThread {
                    if (isDestroyed || section != APPS || generation != appsGeneration)
                        return@runOnUiThread
                    container.removeAllViews()
                    if (apps.isEmpty()) line(getString(S.desk_empty_xr), container)
                    apps.forEach { app ->
                        val row = Cv10AppRow(this)
                        row.bind(app)
                        row.isFocusable = true
                        row.setOnClickListener {
                            directLaunch.select(app) { Cv10AppCatalog.launch(this, app) }
                        }
                        row.setOnLongClickListener {
                            showPackageDetails(app)
                            true
                        }
                        container.addView(row)
                    }
                }
            }
            row(S.desk_applist) { open(Cv10LauncherActivity::class.java) }
            row(S.cv10_open_spatial_launcher) { open(Cv10SpatialLauncherActivity::class.java) }
            line(getString(S.desk_samplehelp))
            row(S.desk_sample) {
                link(
                    "https://github.com/KhronosGroup/OpenXR-SDK-Source/releases/download/release-1.1.65/hello_xr-OpenGLES-release-1.1.65.apk"
                )
            }
            return
        }
        when (sub) {
            0 ->
                listOf(
                        S.desk_display,
                        S.desk_input,
                        S.desk_extensions,
                        S.desk_diagnostics,
                        S.desk_lab,
                        S.desk_about,
                    )
                    .forEach { id -> row(id) { child(id) } }
            S.desk_display -> {
                row(S.cv10_glasses_brightness) { showGlassesBrightness() }
                row(S.cv10_ipd_title) { action(R.id.cv10_ipd) }
                row(S.cv10_eye_title) {
                    startActivity(Intent(this, Cv10EyeCalibrationActivity::class.java))
                }
                row(S.cv10_render_title) { action(R.id.cv10_render_quality) }
            }
            S.desk_input -> {
                row(S.desk_manage) { showPhoneRoles() }
                row(S.cv10_aim_pitch_title) { showCv10AimSettings(this) }
                row(org.freedesktop.monado.ipc.R.string.cv10_pad_layout_title) {
                    action(R.id.cv10_phone_pad_layout)
                }
                row(S.cv10_controller_title) { action(R.id.cv10_controller) }
                row(S.desk_kit) { open(Cv10KitActivity::class.java) }
                row(S.cv10_map_title) { action(R.id.cv10_cf20_mapping) }
                row(S.cv10_pose_settings) { child(S.cv10_pose_settings) }
                row(S.desk_model) { modelPicker.launch(arrayOf("*/*")) }
                row(S.desk_xbridge) { Cv10PcPairing.show(this) }
            }
            S.cv10_pose_settings -> {
                val prefs = Cv10SimulationSettings.preferences(this)
                listOf(
                        S.cv10_pose_interpolation to Cv10SimulationSettings.POSE_INTERPOLATION,
                        S.cv10_pose_buffer to Cv10SimulationSettings.POSE_BUFFER,
                        S.cv10_pose_kalman to Cv10SimulationSettings.POSE_KALMAN,
                        S.cv10_pose_prediction to Cv10SimulationSettings.POSE_PREDICTION,
                    )
                    .forEach { (label, key) ->
                        page.addView(
                            MaterialSwitch(this).apply {
                                setText(label)
                                minHeight = dp(56)
                                isChecked = Cv10SimulationSettings.poseOptionEnabled(prefs, key)
                                setOnCheckedChangeListener { _, checked ->
                                    prefs.edit().putBoolean(key, checked).apply()
                                }
                            }
                        )
                    }
                line(getString(S.cv10_pose_buffer_summary), page)
            }
            S.desk_extensions -> {
                if (
                    packageManager
                        .getActivityInfo(
                            ComponentName(this, Cv10PocketXrPreviewActivity::class.java),
                            android.content.pm.PackageManager.MATCH_DISABLED_COMPONENTS,
                        )
                        .enabled
                ) {
                    row(S.cv10_pocket_preview_title) { action(R.id.cv10_pocket_preview) }
                    row(
                        org.freedesktop.monado.auxiliary.R.string.cv10_external_compatibility_title
                    ) {
                        action(R.id.cv10_external_compatibility)
                    }
                }
                button("Huawei 6DoF Kit") { open(Cv10KitActivity::class.java) }
                row(S.qr) { action(R.id.qrscan) }
            }
            S.desk_diagnostics -> {
                row(S.cv10_compat_title) { child(S.cv10_compat_title) }
                button(
                    getString(
                        if (org.freedesktop.monado.auxiliary.Cv10RuntimeLog.isRecording())
                            S.cv10_runtime_log_stop
                        else S.cv10_runtime_log_start
                    )
                ) {
                    val on = org.freedesktop.monado.auxiliary.Cv10RuntimeLog.toggle(this)
                    val path = org.freedesktop.monado.auxiliary.Cv10RuntimeLog.currentPath()
                    Toast.makeText(
                            this,
                            if (on) getString(S.cv10_runtime_log_started, path ?: "")
                            else getString(S.cv10_runtime_log_stopped),
                            Toast.LENGTH_LONG,
                        )
                        .show()
                    render()
                }
                if (org.freedesktop.monado.auxiliary.Cv10RuntimeLog.isRecording()) {
                    line(
                        getString(
                            S.cv10_runtime_log_started,
                            org.freedesktop.monado.auxiliary.Cv10RuntimeLog.currentPath() ?: "",
                        )
                    )
                }
                if (org.freedesktop.monado.auxiliary.Cv10RuntimeLog.logFiles(this).isNotEmpty()) {
                    button(getString(S.cv10_runtime_log_share)) {
                        val files = org.freedesktop.monado.auxiliary.Cv10RuntimeLog.logFiles(this)
                        val checked = BooleanArray(files.size) { true }
                        val items =
                            files
                                .map {
                                    it.name +
                                        " · " +
                                        ((it.length() + 1023) / 1024).toString() +
                                        " KB"
                                }
                                .toTypedArray()
                        MaterialAlertDialogBuilder(this)
                            .setTitle(S.cv10_runtime_log_share)
                            .setMultiChoiceItems(items, checked) { _, which, isChecked ->
                                checked[which] = isChecked
                            }
                            .setPositiveButton(S.cv10_runtime_log_share_selected) { _, _ ->
                                val picked = files.filterIndexed { index, _ -> checked[index] }
                                if (
                                    picked.isEmpty() ||
                                        !org.freedesktop.monado.auxiliary.Cv10RuntimeLog.share(
                                            this,
                                            picked,
                                        )
                                ) {
                                    Toast.makeText(
                                            this,
                                            S.cv10_runtime_log_share_failed,
                                            Toast.LENGTH_LONG,
                                        )
                                        .show()
                                }
                            }
                            .setNegativeButton(android.R.string.cancel, null)
                            .show()
                    }
                }
                button("DisplayPort") { Cv10DisplayPortDiagnostics.showStatus(this) }
            }
            S.desk_lab -> displayLab()
            S.cv10_compat_title -> {
                button(getString(S.cv10_compat_recheck)) {
                    readDpSource()
                    queryBroker()
                    refreshCompatibility()
                }
                compatibilityContent =
                    LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        page.addView(this)
                    }
                if (!dpSourceRead) readDpSource()
                refreshCompatibility()
            }
            S.desk_about -> {
                line(getString(S.desk_current) + " · " + BuildConfig.VERSION_NAME)
                row(S.desk_update) { Cv10Updates.check(this) }
                row(S.desk_details) { open(AboutActivity::class.java) }
                row(S.desk_licenses) { link("https://github.com/RayforLoy/Monado_CV10") }
            }
        }
    }

    private fun backToGroup() {
        child(
            when (sub) {
                S.cv10_pose_settings -> S.desk_input
                S.cv10_compat_title -> S.desk_diagnostics
                else -> 0
            }
        )
    }

    override fun onBackPressed() {
        when {
            sub != 0 -> backToGroup()
            section != DEVICE -> nav.selectedItemId = DEVICE
            else -> super.onBackPressed()
        }
    }

    private companion object {
        const val DEVICE = 1
        const val APPS = 2
        const val SETTINGS = 3
        const val BROKER = "org.khronos.openxr.runtime_broker"
    }
}
