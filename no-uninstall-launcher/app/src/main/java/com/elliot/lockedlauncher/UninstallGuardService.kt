package com.elliot.lockedlauncher

import android.accessibilityservice.AccessibilityService
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.TextView

/**
 * Blocks the system "Do you want to uninstall this app?" dialog.
 *
 * How it stays fast:
 *  - The blocking window is added once, when the service starts, and sits idle
 *    as an invisible, untouchable window. Blocking just flips it to touchable and
 *    visible, so no new window or surface has to be created at the critical moment.
 *  - It's a TYPE_ACCESSIBILITY_OVERLAY window. The uninstall screen hides normal
 *    "draw over other apps" overlays (SYSTEM_FLAG_HIDE_NON_SYSTEM_OVERLAY_WINDOWS),
 *    but in AOSP that only applies to system-alert and toast window types, not to
 *    accessibility overlays.
 *  - It reacts to the uninstaller activity's window as well as the dialog's,
 *    whichever event arrives first. (In AOSP both appear together: the dialog is
 *    created in the activity's onCreate.)
 *  - As soon as it blocks, it also presses Back, which cancels the dialog. It
 *    keeps pressing Back while the uninstaller is still on screen.
 *
 * Lock-out safety: the shield covers the navigation buttons, so it must never get
 * stuck. If the uninstaller is somehow still on screen after HARD_LIMIT_MS, the
 * shield drops anyway (fail-open) rather than leaving the phone unusable.
 *
 * The same service also runs the after-reboot touch lock (BootLock): for 60 s
 * after the first unlock following a reboot, every touch is swallowed so Tasker
 * can finish its boot tasks. The service is direct-boot aware so it's already
 * running on the lock screen and the lock starts the moment the phone is unlocked.
 */
class UninstallGuardService : AccessibilityService() {

    private lateinit var windowManager: WindowManager
    private var shield: View? = null
    private var shieldParams: WindowManager.LayoutParams? = null
    private var blocking = false
    private var blockStarted = 0L      // reset by each new uninstall event
    private var firstBlockAt = 0L      // set once per blocking episode, for the hard limit
    private val handler = Handler(Looper.getMainLooper())
    private var bootLock: BootLock? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        android.util.Log.i(BootLockState.TAG, "service connected")
        windowManager = getSystemService(WindowManager::class.java)
        if (bootLock == null) {
            bootLock = BootLock(this).also { it.onServiceConnected() }
        }
        if (shield == null) {
            // If the window can't be added (unexpected OEM behaviour), don't crash:
            // a crashing accessibility service gets switched off by Android.
            runCatching { addIdleShield() }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        if (isUninstallScreen(event)) {
            block()
        }
    }

    override fun onInterrupt() {}

    /** Only called while the boot lock claims touchscreen input (Android 15+). */
    override fun onMotionEvent(event: MotionEvent) {
        bootLock?.onClaimedMotion(event)
    }

    /** BOOT_COMPLETED arrived: show the lock again if its end moved later. */
    fun refreshBootLock() {
        bootLock?.refresh()
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        android.util.Log.i(BootLockState.TAG, "service destroyed")
        bootLock?.destroy()
        bootLock = null
        handler.removeCallbacksAndMessages(null)
        shield?.let { runCatching { windowManager.removeViewImmediate(it) } }
        shield = null
        super.onDestroy()
    }

    // ---- detection -------------------------------------------------------

    private fun isInstallerPackage(pkg: CharSequence?): Boolean =
        pkg != null && pkg.toString().contains("packageinstaller", ignoreCase = true)

    private fun isUninstallScreen(event: AccessibilityEvent): Boolean {
        if (!isInstallerPackage(event.packageName)) return false
        // Fast path: AOSP's UninstallerActivity, v2 UninstallLaunch,
        // UninstallUninstalling, etc. all have "Uninstall" in the class name.
        val cls = event.className?.toString().orEmpty()
        if (cls.contains("Uninstall", ignoreCase = true)) return true
        // Fallback: the dialog window itself (class is often just AlertDialog or
        // a FrameLayout). Its event text usually holds the title and message.
        // English only; add the word in other languages if the phone isn't in English.
        if (event.text.any { it?.contains("uninstall", ignoreCase = true) == true }) return true
        // Last resort: search the window's on-screen text (case-insensitive).
        val root = event.source ?: rootInActiveWindow ?: return false
        return root.findAccessibilityNodeInfosByText("uninstall").isNotEmpty()
    }

    /**
     * Is any package-installer window still on screen? Checks every interactive
     * window, not only the focused one, and returns null when Android can't tell
     * us right now (e.g. mid-transition), so the caller can wait instead of
     * guessing "no" and dropping the shield while the dialog is still up.
     */
    private fun installerStillShowing(): Boolean? {
        val all = runCatching { windows }.getOrNull()
        if (!all.isNullOrEmpty()) {
            var sawAnyRoot = false
            for (w in all) {
                val pkg = w.root?.packageName ?: continue
                sawAnyRoot = true
                if (isInstallerPackage(pkg)) return true
            }
            if (sawAnyRoot) return false
        }
        val front = rootInActiveWindow?.packageName ?: return null
        return isInstallerPackage(front)
    }

    // ---- the shield ------------------------------------------------------

    private fun addIdleShield() {
        val view = TextView(this).apply {
            text = getString(R.string.guard_blocked)
            setTextColor(Color.WHITE)
            textSize = 20f
            gravity = Gravity.CENTER
            setBackgroundColor(Color.argb(235, 0, 0, 0))
            visibility = View.GONE
            // Swallow every touch while visible.
            setOnTouchListener { _, _ -> true }
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            IDLE_FLAGS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        windowManager.addView(view, params)
        shield = view
        shieldParams = params
    }

    private fun block() {
        val view = shield ?: return
        val params = shieldParams ?: return
        val now = SystemClock.uptimeMillis()
        blockStarted = now
        if (!blocking) {
            blocking = true
            firstBlockAt = now
            params.flags = ACTIVE_FLAGS
            view.visibility = View.VISIBLE
            runCatching { windowManager.updateViewLayout(view, params) }
            // One Back per episode here; the loop handles the rest. Pressing Back
            // for every duplicate event (activity + dialog fire together) could
            // also knock the App info page behind it back a screen.
            performGlobalAction(GLOBAL_ACTION_BACK)
        }
        handler.removeCallbacks(checkLoop)
        handler.postDelayed(checkLoop, CHECK_INTERVAL_MS)
    }

    /** While the installer is still in front, keep backing out; then stand down. */
    private val checkLoop = object : Runnable {
        override fun run() {
            val now = SystemClock.uptimeMillis()
            val showing = installerStillShowing()
            when {
                // Never trap the user: drop the shield after the hard limit.
                now - firstBlockAt >= HARD_LIMIT_MS -> unblock()
                showing == false -> unblock()
                // Unknown (null) counts as "still showing", so a momentary
                // blank read can't open a gap.
                now - blockStarted < GIVE_UP_MS -> {
                    if (showing == true) performGlobalAction(GLOBAL_ACTION_BACK)
                    handler.postDelayed(this, CHECK_INTERVAL_MS)
                }
                else -> {
                    // Back hasn't worked for 5 s: go Home instead, then check again.
                    performGlobalAction(GLOBAL_ACTION_HOME)
                    blockStarted = now
                    handler.postDelayed(this, CHECK_INTERVAL_MS)
                }
            }
        }
    }

    private fun unblock() {
        val view = shield ?: return
        val params = shieldParams ?: return
        handler.removeCallbacks(checkLoop)
        blocking = false
        view.visibility = View.GONE
        params.flags = IDLE_FLAGS
        runCatching { windowManager.updateViewLayout(view, params) }
    }

    companion object {
        /** The running service, for BootReceiver. Main thread only. */
        @Volatile
        var instance: UninstallGuardService? = null
            private set

        private const val BASE_FLAGS =
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        private const val IDLE_FLAGS = BASE_FLAGS or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        private const val ACTIVE_FLAGS = BASE_FLAGS
        private const val CHECK_INTERVAL_MS = 300L
        private const val GIVE_UP_MS = 5_000L
        private const val HARD_LIMIT_MS = 20_000L
    }
}
