package com.elliot.lockedlauncher

import android.app.admin.DeviceAdminReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent

/**
 * Legacy device admin, the same kind Tasker and StayFocused use.
 *
 * While it is active, Android won't uninstall this launcher: Settings shows
 * "Deactivate & uninstall" instead, and `adb uninstall` fails with
 * DELETE_FAILED_DEVICE_POLICY_MANAGER. To remove the app, first turn admin off in
 * Settings > Security and privacy > Other security settings > Device admin apps.
 */
class AdminReceiver : DeviceAdminReceiver() {

    // Shown on the confirmation screen when someone tries to turn admin off.
    override fun onDisableRequested(context: Context, intent: Intent): CharSequence =
        context.getString(R.string.admin_disable_warning)

    companion object {
        fun component(context: Context) = ComponentName(context, AdminReceiver::class.java)
    }
}
