package app.settingsgate;

import android.app.admin.DeviceAdminReceiver;
import android.content.Context;
import android.content.Intent;

/** The device-admin component that `dpm set-device-owner` points at. */
public class AdminReceiver extends DeviceAdminReceiver {
    @Override
    public void onEnabled(Context context, Intent intent) {
        // Nothing is locked until a password has been set in the app.
        Gate.enforce(context);
    }
}
