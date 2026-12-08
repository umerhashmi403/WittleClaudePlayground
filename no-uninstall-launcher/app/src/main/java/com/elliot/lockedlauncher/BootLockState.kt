package com.elliot.lockedlauncher

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import kotlin.math.abs

/**
 * When the after-reboot touch lock started, for the current boot.
 *
 * All times are SystemClock.elapsedRealtime(), which counts from boot and keeps
 * counting in deep sleep, so the lock can't end early because the phone slept or
 * someone changed the clock.
 *
 * Saved in device-protected storage (readable before the first unlock), so the
 * accessibility service, the home screen and the boot receiver all see the same
 * start time, and a crash or restart of the service resumes the same countdown
 * instead of starting over or forgetting it.
 *
 * The start time only ever moves later, and is never set later than "now", so
 * the lock always ends at most LOCK_MS after the last time it was (re)started.
 * That way it can't be stretched into a lock-out.
 */
object BootLockState {
    const val TAG = "LockedLauncher"

    /** Hard minimum. The lock never ends before start + LOCK_MS. */
    const val LOCK_MS = 60_000L

    /**
     * If the first start request comes this long after boot, and nothing saw the
     * phone still locked, it isn't a reboot (e.g. the service was just turned on
     * or the app was updated), so don't lock.
     */
    private const val BOOT_WINDOW_MS = 10 * 60_000L

    private const val PREFS = "boot_lock"
    private const val K_COUNT = "boot_count"
    private const val K_BOOT_WALL = "boot_wall"
    private const val K_START = "start"

    private fun prefs(ctx: Context) =
        ctx.createDeviceProtectedStorageContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun bootCount(ctx: Context): Int =
        runCatching { Settings.Global.getInt(ctx.contentResolver, Settings.Global.BOOT_COUNT) }
            .getOrDefault(-1)

    private fun bootWall(): Long = System.currentTimeMillis() - SystemClock.elapsedRealtime()

    /** The saved start time if it belongs to this boot, else null. */
    @Synchronized
    private fun savedStart(ctx: Context): Long? {
        val p = prefs(ctx)
        if (!p.contains(K_START)) return null
        val start = p.getLong(K_START, 0)
        if (start > SystemClock.elapsedRealtime()) return null // from an earlier, longer boot
        val savedCount = p.getInt(K_COUNT, -1)
        val count = bootCount(ctx)
        val same = if (savedCount >= 0 && count >= 0) {
            savedCount == count
        } else {
            abs(p.getLong(K_BOOT_WALL, 0) - bootWall()) < 2 * 60_000L
        }
        return if (same) start else null
    }

    @Synchronized
    private fun save(ctx: Context, start: Long) {
        prefs(ctx).edit()
            .putInt(K_COUNT, bootCount(ctx))
            .putLong(K_BOOT_WALL, bootWall())
            .putLong(K_START, start)
            .commit()
    }

    /** When the lock ends (elapsedRealtime), or 0 if there is no lock this boot. */
    fun lockEnd(ctx: Context): Long = savedStart(ctx)?.plus(LOCK_MS) ?: 0L

    fun remainingMs(ctx: Context): Long =
        (lockEnd(ctx) - SystemClock.elapsedRealtime()).coerceAtLeast(0L)

    /**
     * Starts the lock for this boot if nothing has yet. First caller wins; later
     * callers get the same end time. [sawLocked] means the caller saw the phone
     * still locked after this boot, so it's definitely a reboot even if the
     * unlock came late.
     */
    @Synchronized
    fun startIfFirst(ctx: Context, sawLocked: Boolean, source: String): Long {
        savedStart(ctx)?.let { return it + LOCK_MS }
        val now = SystemClock.elapsedRealtime()
        if (!sawLocked && now > BOOT_WINDOW_MS) {
            Log.i(TAG, "BOOTLOCK not started by $source: ${now / 1000} s since boot, not a reboot")
            return 0L
        }
        save(ctx, now)
        Log.i(TAG, "BOOTLOCK start=$now end=${now + LOCK_MS} source=$source")
        return now + LOCK_MS
    }

    /**
     * BOOT_COMPLETED: the broadcast Tasker's "Device Boot" event runs on. Restart
     * the 60 s from now, so Tasker gets the full minute even if the phone was
     * unlocked a while before Android sent it. Only moves the end later.
     */
    @Synchronized
    fun restartFromNow(ctx: Context, source: String): Long {
        val now = SystemClock.elapsedRealtime()
        val old = savedStart(ctx)
        if (old == null || old < now) {
            save(ctx, now)
            Log.i(TAG, "BOOTLOCK start=$now end=${now + LOCK_MS} source=$source previous=${old ?: "none"}")
        }
        return lockEnd(ctx)
    }
}
