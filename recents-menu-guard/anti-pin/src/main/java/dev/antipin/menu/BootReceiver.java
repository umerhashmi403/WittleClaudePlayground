package dev.antipin.menu;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Starts the keep-alive service after a reboot or an app update; both are allowed background starts. */
public final class BootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        String action = intent.getAction();
        Diag.log("broadcast", String.valueOf(action));
        if (Intent.ACTION_BOOT_COMPLETED.equals(action)) {
            KeepAliveService.start(context, "boot");
        } else if (Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            KeepAliveService.start(context, "app update");
        }
    }
}
