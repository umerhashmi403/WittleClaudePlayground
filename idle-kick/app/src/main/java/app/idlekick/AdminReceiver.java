package app.idlekick;

import android.app.admin.DeviceAdminReceiver;
import android.content.Context;
import android.content.Intent;

public class AdminReceiver extends DeviceAdminReceiver {
    @Override
    public CharSequence onDisableRequested(Context c, Intent intent) {
        int n = Rules.get(c).count();
        if (n == 0) return null;
        return "Idle Kick has " + n + " running rule(s). Turning off device admin is how they'd get bypassed.";
    }
}
