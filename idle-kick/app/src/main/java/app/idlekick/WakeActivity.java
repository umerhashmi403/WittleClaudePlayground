package app.idlekick;

import android.app.Activity;
import android.os.Bundle;

/**
 * Invisible "poke" for Tasker: starting this activity (re)starts the always-on service and closes
 * immediately. Tasker: Send Intent, Action app.idlekick.WAKE, Target Activity.
 */
public class WakeActivity extends Activity {
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        GuardService.start(this);
        RestartJob.schedule(this);
        finish();
        overridePendingTransition(0, 0);
    }
}
