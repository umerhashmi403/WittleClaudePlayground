package dev.antipin.menu;

import android.app.admin.DeviceAdminReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Device admin with no policies. While it is active, Android refuses to
 * uninstall the app, and stock Android's App info disables Force stop.
 */
public final class AdminReceiver extends DeviceAdminReceiver {
    @Override public void onEnabled(Context context, Intent intent) {
        MenuGuard.status(context).edit().putLong("adminEnabled", System.currentTimeMillis()).apply();
        Diag.log("device admin", "activated");
        KeepAliveService.start(context, "device admin activation");
    }

    @Override public CharSequence onDisableRequested(Context context, Intent intent) {
        return "Deactivating lets Recents Menu Guard be force stopped and uninstalled.";
    }

    @Override public void onDisabled(Context context, Intent intent) {
        MenuGuard.status(context).edit().putLong("adminDisabled", System.currentTimeMillis()).apply();
        Diag.log("device admin", "deactivated");
        // Without admin, the service would give Active apps a Stop button for the guard.
        KeepAliveService.stop(context);
    }
}
