package com.elliot.lockedlauncher

import android.accessibilityservice.AccessibilityService
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.UserManager
import android.util.Log
import android.view.Gravity
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView

/**
 * The after-reboot touch lock: for at least 60 s after the phone is unlocked
 * following a reboot, a full-screen layer swallows every touch, so Tasker can
 * finish its boot tasks before any app can be opened.
 *
 * Layers:
 *  - A TYPE_ACCESSIBILITY_OVERLAY window over the whole screen, status bar and
 *    navigation bar included. Accessibility overlays sit above every app and
 *    system bar window, so taps, the 3-button navigation keys and pulling down
 *    the notification shade all land on it.
 *  - On Android 15+, the service also claims touchscreen input
 *    (setMotionEventSources), which takes touches before the window system sees
 *    them. That also stops gesture navigation (swipe home / back / recents),
 *    which the window alone can't, because gesture navigation reads touches
 *    separately from the window order.
 *  - Every 0.5 s it closes the notification shade (Android 12+), in case some
 *    route opened it anyway.
 *
 * It never covers the lock screen: before the first unlock it only waits, so the
 * PIN can always be entered. The countdown is measured with elapsedRealtime and
 * saved (BootLockState), so restarting the service resumes it, and it can never
 * end early: the layer only comes off once elapsedRealtime has passed the end.
 *
 * Power and volume buttons still work (Android doesn't let an app block them).
 */
class BootLock(private val svc: AccessibilityService) {

    private val handler = Handler(Looper.getMainLooper())
    private val wm: WindowManager = svc.getSystemService(WindowManager::class.java)
    private var view: FrameLayout? = null
    private var label: TextView? = null
    private var filterOn = false
    private var endAt = 0L
    private var sawLocked = false
    private var lastTouchLog = 0L
    private var shownSecs = -1

    val isActive: Boolean get() = view != null || filterOn

    fun onServiceConnected() {
        // If the service was connected before this boot's first unlock, this
        // runs on the lock screen (the service is direct-boot aware).
        handler.post(waitForUnlock)
    }

    private val waitForUnlock = object : Runnable {
        override fun run() {
            val unlocked = svc.getSystemService(UserManager::class.java)?.isUserUnlocked != false
            if (!unlocked) {
                if (!sawLocked) Log.i(BootLockState.TAG, "BOOTLOCK waiting for unlock")
                sawLocked = true
                handler.postDelayed(this, 250)
                return
            }
            BootLockState.startIfFirst(svc, sawLocked, if (sawLocked) "unlock" else "service")
            refresh()
        }
    }

    /** Shows the lock if this boot's lock hasn't run out yet. Safe to call any time. */
    fun refresh() {
        val end = BootLockState.lockEnd(svc)
        if (SystemClock.elapsedRealtime() < end) show(end)
    }

    private fun show(end: Long) {
        endAt = maxOf(endAt, end)
        val added = view != null || addOverlay()
        setTouchscreenClaim(true)
        Log.i(
            BootLockState.TAG,
            "BOOTLOCK on end=$endAt now=${SystemClock.elapsedRealtime()} overlay=$added claim=$filterOn",
        )
        handler.removeCallbacks(tick)
        handler.post(tick)
    }

    private val tick = object : Runnable {
        override fun run() {
            // Pick up a later end (BOOT_COMPLETED restarts the minute).
            endAt = maxOf(endAt, BootLockState.lockEnd(svc))
            val now = SystemClock.elapsedRealtime()
            val left = endAt - now
            if (left <= 0) {
                release("time up")
                return
            }
            val secs = ((left + 999) / 1000).toInt()
            if (secs != shownSecs) {
                shownSecs = secs
                label?.text = svc.getString(R.string.boot_lock_message, secs)
                if (secs % 10 == 0) Log.i(BootLockState.TAG, "BOOTLOCK tick left=$left now=$now")
            }
            if (Build.VERSION.SDK_INT >= 31) {
                svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE)
            }
            // Handler delays stop while the phone is in deep sleep; that only
            // makes the lock longer, never shorter, since the check above uses
            // elapsedRealtime.
            handler.postDelayed(this, minOf(left, 500L))
        }
    }

    /** Called from the service's onMotionEvent while touchscreen input is claimed. */
    fun onClaimedMotion(e: MotionEvent) {
        if (e.actionMasked == MotionEvent.ACTION_DOWN) {
            Log.i(BootLockState.TAG, "BOOTLOCK BLOCKED touch (touchscreen claim) at ${e.rawX.toInt()},${e.rawY.toInt()}")
        }
    }

    private fun release(why: String) {
        handler.removeCallbacks(tick)
        removeOverlay()
        setTouchscreenClaim(false)
        Log.i(BootLockState.TAG, "BOOTLOCK off ($why) end=$endAt now=${SystemClock.elapsedRealtime()}")
    }

    /** Service is shutting down: Android removes our windows anyway. */
    fun destroy() {
        handler.removeCallbacksAndMessages(null)
        removeOverlay()
    }

    // ---- overlay -------------------------------------------------------------

    private fun addOverlay(): Boolean {
        return try {
            val text = TextView(svc).apply {
                setTextColor(Color.WHITE)
                textSize = 20f
                gravity = Gravity.CENTER
                setPadding(48, 48, 48, 48)
                text = svc.getString(R.string.boot_lock_message, (BootLockState.LOCK_MS / 1000).toInt())
            }
            val root = FrameLayout(svc).apply {
                setBackgroundColor(Color.argb(245, 0, 0, 0))
                addView(
                    text,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                        Gravity.CENTER,
                    ),
                )
                setOnTouchListener { _, ev ->
                    if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                        val now = SystemClock.uptimeMillis()
                        if (now - lastTouchLog > 150) {
                            lastTouchLog = now
                            Log.i(
                                BootLockState.TAG,
                                "BOOTLOCK BLOCKED touch (overlay) at ${ev.rawX.toInt()},${ev.rawY.toInt()}",
                            )
                        }
                    }
                    true // swallow everything
                }
                setOnLongClickListener { true }
            }
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= 30) {
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                } else {
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
                // Cover the status and navigation bars too.
                if (Build.VERSION.SDK_INT >= 30) setFitInsetsTypes(0)
                title = "LockedLauncherBootLock"
            }
            wm.addView(root, lp)
            view = root
            label = text
            true
        } catch (e: RuntimeException) {
            // Don't crash: Android switches off an accessibility service that crashes.
            Log.w(BootLockState.TAG, "BOOTLOCK overlay failed: $e")
            view = null
            label = null
            false
        }
    }

    private fun removeOverlay() {
        view?.let { runCatching { wm.removeViewImmediate(it) } }
        view = null
        label = null
    }

    // ---- touchscreen claim (Android 15+) ----------------------------------------

    private fun setTouchscreenClaim(on: Boolean) {
        if (Build.VERSION.SDK_INT < CLAIM_MIN_SDK || on == filterOn) return
        try {
            val info = svc.serviceInfo ?: return
            info.motionEventSources = if (on) InputDevice.SOURCE_TOUCHSCREEN else 0
            svc.serviceInfo = info
            filterOn = on
        } catch (e: RuntimeException) {
            Log.w(BootLockState.TAG, "BOOTLOCK touchscreen claim unavailable: $e")
            filterOn = false
        }
    }

    companion object {
        /** Where the touchscreen claim is documented and was verified on emulators. */
        const val CLAIM_MIN_SDK = 35
    }
}
