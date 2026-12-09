package app.settingsgate;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.widget.Toast;

/** The diagnostics notification's Capture screen button. */
public class DiagReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent i) {
        if (!Diagnostics.ACTION_CAPTURE.equals(i.getAction())) return;
        if (!GuardService.captureScreen("notification button")) {
            Toast.makeText(c, "The watchdog isn't running, so the screen can't be read.", Toast.LENGTH_LONG).show();
        }
    }
}
