package com.elliot.lockedlauncher

import android.app.Activity
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.GridView
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.Executors

/**
 * A deliberately minimal home screen.
 *
 * What it does: shows every app that has a launcher icon, and opens it on tap.
 *
 * What it deliberately does NOT do, so there is no uninstall path from here:
 *  - no long-press menu (no "Uninstall", no "App info", no app shortcuts)
 *  - no drag-and-drop, so no "drop here to uninstall" target
 *  - no link to Settings > Apps > App info for any app
 *  - no settings screen of its own
 * Long presses are consumed and ignored everywhere in the UI.
 *
 * It can also be made a device admin (see AdminReceiver), which stops the
 * launcher itself being uninstalled until admin is turned off.
 */
class HomeActivity : Activity() {

    /**
     * Packages to leave out of the grid entirely. Hiding an app here does not
     * block it (it can still be opened from notifications, search, etc.), it
     * only removes the icon from this launcher. Add package names if you want
     * fewer routes to stores/cleaners that can uninstall, for example:
     *   "com.sec.android.app.samsungapps"   // Galaxy Store
     *   "com.google.android.apps.nbu.files" // Files by Google ("unused apps" cleanup)
     */
    private val hiddenPackages: Set<String> = setOf(
        // Settings: same package name on Samsung and stock Android. Still
        // reachable from the gear icon in the notification shade.
        "com.android.settings",
        // "com.sec.android.app.samsungapps",
    )

    private data class AppEntry(val label: String, val component: ComponentName, val icon: Drawable)

    private val loader = Executors.newSingleThreadExecutor()
    private var allApps: List<AppEntry> = emptyList()
    private var shownApps: List<AppEntry> = emptyList()

    private lateinit var grid: GridView
    private lateinit var search: EditText
    private lateinit var adminBanner: TextView
    private lateinit var guardBanner: TextView
    private val adapter = AppAdapter()

    private val packageReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = loadApps()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_home)

        grid = findViewById(R.id.grid)
        search = findViewById(R.id.search)
        adminBanner = findViewById(R.id.admin_banner)
        adminBanner.setOnClickListener { requestDeviceAdmin() }
        adminBanner.setOnLongClickListener { true }
        guardBanner = findViewById(R.id.guard_banner)
        guardBanner.setOnClickListener { openAccessibilitySettings() }
        guardBanner.setOnLongClickListener { true }

        grid.adapter = adapter
        grid.setOnItemClickListener { _, view, position, _ ->
            view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            launch(shownApps[position])
        }
        // Swallow long presses: returning true means "handled", and we do nothing.
        grid.setOnItemLongClickListener { _, _, _, _ -> true }
        grid.isLongClickable = false
        findViewById<View>(R.id.root).setOnLongClickListener { true }

        // Stop the text field's long-press "select / share / assist" popup too.
        search.isLongClickable = false
        search.setTextIsSelectable(false)
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) = applyFilter()
        })

        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_CHANGED)
            addDataScheme("package")
        }
        registerReceiver(packageReceiver, filter)

        loadApps()
    }

    override fun onResume() {
        super.onResume()
        // Backup for the after-reboot touch lock, in case the accessibility
        // service isn't running yet (or is off): this screen refuses to open apps
        // until the same 60 s have passed. Starts the countdown if nothing has.
        BootLockState.startIfFirst(this, sawLocked = false, source = "home")
        loadApps() // cheap enough, and catches anything a broadcast missed
        updateAdminBanner()
        updateGuardBanner()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        // Home pressed while already home: reset to the top of the list.
        search.setText("")
        hideKeyboard()
        grid.smoothScrollToPosition(0)
    }

    @Deprecated("Framework back handling; fine for a launcher with no back stack.")
    override fun onBackPressed() {
        // A launcher has nowhere to go "back" to. Just clear the search.
        search.setText("")
        hideKeyboard()
    }

    override fun onDestroy() {
        unregisterReceiver(packageReceiver)
        loader.shutdownNow()
        super.onDestroy()
    }

    private fun isAdminActive(): Boolean =
        getSystemService(DevicePolicyManager::class.java)
            ?.isAdminActive(AdminReceiver.component(this)) == true

    private fun updateAdminBanner() {
        adminBanner.visibility = if (isAdminActive()) View.GONE else View.VISIBLE
    }

    private fun isGuardEnabled(): Boolean {
        val enabled = Settings.Secure.getString(
            contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        ) ?: return false
        val me = ComponentName(this, UninstallGuardService::class.java)
        return enabled.split(':').any {
            ComponentName.unflattenFromString(it) == me
        }
    }

    private fun updateGuardBanner() {
        guardBanner.visibility = if (isGuardEnabled()) View.GONE else View.VISIBLE
    }

    private fun openAccessibilitySettings() {
        try {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        } catch (_: Exception) {
            // Blocked; banner stays visible.
        }
    }

    /** Opens Android's own "Activate this device admin app?" confirmation. */
    private fun requestDeviceAdmin() {
        val intent = Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN)
            .putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, AdminReceiver.component(this))
            .putExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION, getString(R.string.admin_explanation))
        try {
            startActivity(intent)
        } catch (_: Exception) {
            // Screen blocked (e.g. by a blocker app); the banner just stays visible.
        }
    }

    private fun loadApps() {
        loader.execute {
            val pm = packageManager
            val query = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val entries = pm.queryIntentActivities(query, 0)
                .asSequence()
                .map { it.activityInfo }
                .filter { it.packageName != packageName && it.packageName !in hiddenPackages }
                .map { info ->
                    AppEntry(
                        label = info.loadLabel(pm).toString(),
                        component = ComponentName(info.packageName, info.name),
                        icon = info.loadIcon(pm),
                    )
                }
                .sortedBy { it.label.lowercase() }
                .toList()
            runOnUiThread {
                allApps = entries
                applyFilter()
            }
        }
    }

    private fun applyFilter() {
        val q = search.text.toString().trim().lowercase()
        shownApps = if (q.isEmpty()) allApps else allApps.filter { q in it.label.lowercase() }
        adapter.notifyDataSetChanged()
    }

    private fun launch(app: AppEntry) {
        val left = BootLockState.remainingMs(this)
        if (left > 0) {
            Toast.makeText(this, getString(R.string.boot_lock_toast, ((left + 999) / 1000).toInt()), Toast.LENGTH_SHORT).show()
            return
        }
        val intent = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setComponent(app.component)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        try {
            startActivity(intent)
        } catch (_: Exception) {
            loadApps() // app vanished or was disabled; refresh the grid
        }
    }

    private fun hideKeyboard() {
        getSystemService(InputMethodManager::class.java)
            ?.hideSoftInputFromWindow(search.windowToken, 0)
        search.clearFocus()
    }

    private inner class AppAdapter : BaseAdapter() {
        override fun getCount() = shownApps.size
        override fun getItem(position: Int) = shownApps[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view = convertView ?: layoutInflater.inflate(R.layout.item_app, parent, false)
            val app = shownApps[position]
            view.findViewById<ImageView>(R.id.icon).setImageDrawable(app.icon)
            view.findViewById<TextView>(R.id.label).text = app.label
            view.isLongClickable = false
            return view
        }
    }
}
