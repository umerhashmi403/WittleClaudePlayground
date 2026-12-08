package app.sgtest;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Makes the test app an installer that can restore archived apps, which Android requires of an
 * app's installer before it lets the app be archived. The CI script uses it to check that
 * Settings Gate's uninstall block also stops archiving. It never actually restores anything.
 */
public class Unarchiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
    }
}
