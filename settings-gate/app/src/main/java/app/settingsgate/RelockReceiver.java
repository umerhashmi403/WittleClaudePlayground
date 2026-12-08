package app.settingsgate;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Fired by the relock alarm, and by the notification's "Lock now" button. */
public class RelockReceiver extends BroadcastReceiver {
    static final String ACTION_TIMEOUT = "app.settingsgate.TIMEOUT";
    static final String ACTION_LOCK_NOW = "app.settingsgate.LOCK_NOW";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (ACTION_LOCK_NOW.equals(intent.getAction())) {
            Gate.lockNow(context);
        } else {
            // Re-checks the window; locks if it has expired, re-arms the alarm if it fired early.
            Gate.enforce(context);
        }
    }
}
