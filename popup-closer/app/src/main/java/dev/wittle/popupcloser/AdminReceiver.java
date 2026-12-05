package dev.wittle.popupcloser;

import android.app.admin.DeviceAdminReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;

/**
 * Plain device admin with no policies. Being an active device admin means Android refuses to uninstall the app
 * until the admin is deactivated in Settings. Nothing here blocks that deactivation.
 */
public class AdminReceiver extends DeviceAdminReceiver {
    public static ComponentName component(Context c) {
        return new ComponentName(c, AdminReceiver.class);
    }

    @Override
    public void onEnabled(Context context, Intent intent) {
        DiagLog.log(context, "device admin enabled");
    }

    @Override
    public void onDisabled(Context context, Intent intent) {
        DiagLog.log(context, "device admin disabled");
    }
}
