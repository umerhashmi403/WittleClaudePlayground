package com.elliot.lockedlauncher

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * BOOT_COMPLETED is what Tasker's "Device Boot" event runs on, and Android can
 * send it a while after the phone is unlocked (it goes to apps one at a time).
 * Restart the touch lock's 60 s from here, so Tasker always gets the full minute.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        BootLockState.restartFromNow(context, "boot_completed")
        UninstallGuardService.instance?.refreshBootLock()
    }
}
