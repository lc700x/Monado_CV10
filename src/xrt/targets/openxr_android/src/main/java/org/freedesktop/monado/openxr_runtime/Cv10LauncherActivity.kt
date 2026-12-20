// SPDX-License-Identifier: BSL-1.0

package org.freedesktop.monado.openxr_runtime

import android.app.Activity
import android.app.ActivityManager
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.SearchView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import org.freedesktop.monado.auxiliary.Cv10ControllerRoles

class Cv10LauncherActivity : Activity() {
    private val directLaunch = Cv10DirectLaunch(this)
    private lateinit var search: SearchView
    private lateinit var xrOnly: CheckBox
    private lateinit var adapter: ArrayAdapter<Cv10AppEntry>
    private var apps = emptyList<Cv10AppEntry>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_cv10_launcher)
        findViewById<View>(R.id.cv10_launch_spatial).setOnClickListener {
            startActivity(Intent(this, Cv10SpatialLauncherActivity::class.java))
        }
        findViewById<View>(R.id.cv10_phone_controller).setOnClickListener { showPhoneRoles() }
        findViewById<View>(R.id.cv10_background_restricted).setOnClickListener {
            openAppInfo(packageName)
        }
        search = findViewById(R.id.cv10_app_search)
        xrOnly = findViewById(R.id.cv10_xr_only)
        adapter =
            object : ArrayAdapter<Cv10AppEntry>(this, android.R.layout.simple_list_item_2) {
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                    val row = (convertView as? Cv10AppRow) ?: Cv10AppRow(this@Cv10LauncherActivity)
                    row.bind(requireNotNull(getItem(position)))
                    return row
                }
            }
        findViewById<ListView>(R.id.cv10_apps).apply {
            adapter = this@Cv10LauncherActivity.adapter
            emptyView = this@Cv10LauncherActivity.findViewById<TextView>(R.id.cv10_apps_empty)
            setOnItemClickListener { _, _, position, _ ->
                val activity = this@Cv10LauncherActivity
                val app = activity.adapter.getItem(position) ?: return@setOnItemClickListener
                activity.directLaunch.select(app) { Cv10AppCatalog.launch(activity, app) }
            }
            setOnItemLongClickListener { _, _, position, _ ->
                val activity = this@Cv10LauncherActivity
                val app =
                    activity.adapter.getItem(position) ?: return@setOnItemLongClickListener false
                activity.showPackageDetails(app)
                true
            }
        }
        search.setOnQueryTextListener(
            object : SearchView.OnQueryTextListener {
                override fun onQueryTextChange(newText: String?): Boolean {
                    filterApps()
                    return true
                }

                override fun onQueryTextSubmit(query: String?): Boolean {
                    search.clearFocus()
                    return true
                }
            }
        )
        xrOnly.setOnCheckedChangeListener { _, _ -> filterApps() }
    }

    override fun onResume() {
        super.onResume()
        val backgroundRestricted =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                getSystemService(ActivityManager::class.java)?.isBackgroundRestricted == true
        findViewById<View>(R.id.cv10_background_restricted).visibility =
            if (backgroundRestricted) View.VISIBLE else View.GONE
        apps = Cv10AppCatalog.load(this)
        filterApps()
    }

    override fun onPause() {
        directLaunch.onPause()
        super.onPause()
    }

    override fun onStop() {
        directLaunch.cancel()
        super.onStop()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && !isFinishing) directLaunch.onWindowFocused()
    }

    private fun openAppInfo(appPackage: String) {
        val info =
            Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", appPackage, null),
            )
        try {
            startActivity(info)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.cv10_app_settings_unavailable, Toast.LENGTH_SHORT).show()
        }
    }

    private fun filterApps() {
        val query = search.query.toString().trim()
        val visible =
            apps.filter {
                (!xrOnly.isChecked || it.isXr) &&
                    (it.label.contains(query, ignoreCase = true) ||
                        it.component.packageName.contains(query, ignoreCase = true))
            }
        adapter.setNotifyOnChange(false)
        adapter.clear()
        adapter.addAll(visible)
        adapter.notifyDataSetChanged()
    }
}

internal fun Activity.showPhoneRoles() {
    val panel =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val margin = (20 * resources.displayMetrics.density).toInt()
            setPadding(margin, (12 * resources.displayMetrics.density).toInt(), margin, 0)
        }
    // Spinner order: Automatic, Off, Phone, CF20, 6DoF kit. Stored values map -1/0/1/2/3.
    val choices =
        listOf(
            R.string.cv10_hand_auto to Cv10ControllerRoles.DEVICE_AUTO,
            R.string.cv10_hand_off to Cv10ControllerRoles.DEVICE_NONE,
            R.string.cv10_hand_phone to Cv10ControllerRoles.DEVICE_PHONE,
            R.string.cv10_hand_cf20 to Cv10ControllerRoles.DEVICE_CF20,
            R.string.cv10_hand_kit to Cv10ControllerRoles.DEVICE_KIT,
        )
    fun handSpinner(labelRes: Int, stored: Int): Spinner {
        panel.addView(
            TextView(this).apply {
                setText(labelRes)
                textSize = 16f
                setPadding(
                    0,
                    (10 * resources.displayMetrics.density).toInt(),
                    0,
                    (4 * resources.displayMetrics.density).toInt(),
                )
            }
        )
        val spinner = Spinner(this)
        spinner.adapter =
            ArrayAdapter(
                this,
                android.R.layout.simple_spinner_dropdown_item,
                choices.map { getString(it.first) }.toTypedArray(),
            )
        spinner.setSelection(choices.indexOfFirst { it.second == stored }.coerceAtLeast(0))
        panel.addView(spinner)
        return spinner
    }
    val left = handSpinner(R.string.cv10_phone_left, Cv10ControllerRoles.storedLeftDevice(this))
    val right = handSpinner(R.string.cv10_phone_right, Cv10ControllerRoles.storedRightDevice(this))
    val preview =
        TextView(this).apply {
            setPadding(0, (10 * resources.displayMetrics.density).toInt(), 0, 0)
        }
    panel.addView(preview)
    val headSixDof =
        CheckBox(this).apply {
            text = getString(R.string.cv10_head_6dof)
            isChecked = Cv10ControllerRoles.headSixDofEnabled(this@showPhoneRoles)
            setPadding(0, (10 * resources.displayMetrics.density).toInt(), 0, 0)
        }
    panel.addView(headSixDof)
    // The kit page writes the same merged switches, so this dialog and the
    // kit page can no longer disagree about the tracking route.
    val kitHandSixDof =
        CheckBox(this).apply {
            text = getString(R.string.cv10_kit_hand_6dof)
            isChecked = Cv10ControllerRoles.kitHandSixDofEnabled(this@showPhoneRoles)
            setPadding(0, (10 * resources.displayMetrics.density).toInt(), 0, 0)
        }
    panel.addView(kitHandSixDof)
    fun updateHeadEnabled() {
        // Without head SLAM the kit controllers stay on plain IMU, so the
        // controller mode has no meaning while the head switch is off.
        kitHandSixDof.isEnabled = headSixDof.isChecked
    }
    headSixDof.setOnCheckedChangeListener { _, _ -> updateHeadEnabled() }
    updateHeadEnabled()
    fun updatePreview() {
        preview.text =
            getString(
                R.string.cv10_phone_preview,
                getString(R.string.cv10_phone_left) +
                    ": " +
                    getString(choices[left.selectedItemPosition].first) +
                    " · " +
                    getString(R.string.cv10_phone_right) +
                    ": " +
                    getString(choices[right.selectedItemPosition].first),
            )
    }
    left.onItemSelectedListener =
        object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: android.widget.AdapterView<*>?,
                view: View?,
                position: Int,
                id: Long,
            ) = updatePreview()

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
        }
    right.onItemSelectedListener =
        object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: android.widget.AdapterView<*>?,
                view: View?,
                position: Int,
                id: Long,
            ) = updatePreview()

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
        }
    updatePreview()
    AlertDialog.Builder(this)
        .setTitle(R.string.cv10_hand_mapping)
        .setView(panel)
        .setNegativeButton(android.R.string.cancel, null)
        .setPositiveButton(R.string.cv10_save) { _, _ ->
            val leftDevice = choices[left.selectedItemPosition].second
            val rightDevice = choices[right.selectedItemPosition].second
            // The dropdowns replace the old show/hide toggle: the phone is in the
            // arrangement unless both hands settle on an explicit non-phone
            // device (Off/CF20/kit) with no Automatic side left to fall back.
            val phoneEnabled =
                leftDevice == Cv10ControllerRoles.DEVICE_AUTO ||
                    rightDevice == Cv10ControllerRoles.DEVICE_AUTO ||
                    leftDevice == Cv10ControllerRoles.DEVICE_PHONE ||
                    rightDevice == Cv10ControllerRoles.DEVICE_PHONE
            Cv10ControllerRoles.saveHandDevices(this, phoneEnabled, leftDevice, rightDevice)
            Cv10ControllerRoles.setHeadSixDofEnabled(this, headSixDof.isChecked)
            Cv10ControllerRoles.setKitHandSixDofEnabled(this, kitHandSixDof.isChecked)
            Toast.makeText(this, R.string.cv10_phone_saved, Toast.LENGTH_SHORT).show()
            if (phoneEnabled && !android.provider.Settings.canDrawOverlays(this))
                openOverlaySettings()
        }
        .show()
}

internal fun android.app.Activity.openOverlaySettings() {
    val action = android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION
    try {
        startActivity(
            android.content.Intent(action, android.net.Uri.parse("package:" + packageName))
        )
    } catch (_: android.content.ActivityNotFoundException) {
        try {
            startActivity(android.content.Intent(action))
        } catch (_: android.content.ActivityNotFoundException) {
            android.widget.Toast.makeText(
                    this,
                    R.string.desk_overlay_manual,
                    android.widget.Toast.LENGTH_LONG,
                )
                .show()
        }
    }
}

internal class Cv10AppRow(context: android.content.Context) : LinearLayout(context) {
    private val title = TextView(context)
    private val pkg = TextView(context)

    init {
        orientation = VERTICAL
        val density = resources.displayMetrics.density
        setPadding(
            (16 * density).toInt(),
            (10 * density).toInt(),
            (16 * density).toInt(),
            (10 * density).toInt(),
        )
        minimumHeight = (56 * density).toInt()
        val style = android.util.TypedValue()
        context.theme.resolveAttribute(android.R.attr.selectableItemBackground, style, true)
        if (style.resourceId != 0) setBackgroundResource(style.resourceId)
        title.textSize = 17f
        title.maxLines = 2
        title.ellipsize = android.text.TextUtils.TruncateAt.END
        pkg.textSize = 14f
        pkg.setSingleLine(true)
        pkg.ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
        addView(title)
        addView(pkg)
    }

    fun bind(app: Cv10AppEntry) {
        title.text = app.label
        pkg.text = app.component.packageName
        contentDescription = app.label + ", " + app.component.packageName
    }
}

internal fun Activity.showPackageDetails(app: Cv10AppEntry) {
    val name = app.component.packageName
    AlertDialog.Builder(this)
        .setTitle(app.label)
        .setMessage(name)
        .setPositiveButton(R.string.desk_copy_package) { _, _ ->
            getSystemService(android.content.ClipboardManager::class.java)
                .setPrimaryClip(android.content.ClipData.newPlainText(app.label, name))
        }
        .setNeutralButton(R.string.desk_app_details) { _, _ ->
            try {
                startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", name, null),
                    )
                )
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(this, name, Toast.LENGTH_LONG).show()
            }
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
}
