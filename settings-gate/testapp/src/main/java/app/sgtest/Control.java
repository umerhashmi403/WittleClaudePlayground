package app.sgtest;

import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;

/** Test switches: STOP_A11Y stops the accessibility service from running while it stays switched
 *  on in Settings (the app disables its own service component, as if it were asleep);
 *  START_A11Y lets it run again. */
public class Control extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent i) {
        boolean stop = "app.sgtest.STOP_A11Y".equals(i.getAction());
        if (!stop && !"app.sgtest.START_A11Y".equals(i.getAction())) return;
        c.getPackageManager().setComponentEnabledSetting(new ComponentName(c, BlockerA11y.class),
                stop ? PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                        : PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
                PackageManager.DONT_KILL_APP);
    }
}
