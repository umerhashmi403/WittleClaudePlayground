package app.settingsgate;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** During a lockdown, any call that starts ringing or connecting is ended at once. */
public class CallReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (Gate.inLockdown(context)) Gate.endCalls(context);
    }
}
