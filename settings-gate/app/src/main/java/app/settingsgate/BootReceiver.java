package app.settingsgate;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        String a = intent.getAction();
        if (Intent.ACTION_LOCKED_BOOT_COMPLETED.equals(a) || Intent.ACTION_BOOT_COMPLETED.equals(a)) {
            Gate.onBoot(context); // a reboot always ends an unlock window
        } else {
            Gate.enforce(context); // app updated: keep the current state, re-arm timers
        }
    }
}
