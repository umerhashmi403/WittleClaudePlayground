package app.idlekick;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Restarts the always-on service after a reboot or an app update. */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent intent) {
        GuardService.start(c);
        RestartJob.schedule(c);
    }
}
