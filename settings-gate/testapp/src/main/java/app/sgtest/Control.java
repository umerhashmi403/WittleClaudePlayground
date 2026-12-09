package app.sgtest;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;

import java.io.IOException;

/** Test switches: CRASH_ON stops the accessibility service from running (it crashes on every
 *  connect) and crashes the process now; CRASH_OFF lets it run again. */
public class Control extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent i) {
        if ("app.sgtest.CRASH_ON".equals(i.getAction())) {
            try {
                BlockerA11y.crashFlag(c).createNewFile();
            } catch (IOException ignored) {
            }
            new Handler(Looper.getMainLooper()).postDelayed(() -> {
                throw new IllegalStateException("test: crashing on purpose");
            }, 500);
        } else if ("app.sgtest.CRASH_OFF".equals(i.getAction())) {
            BlockerA11y.crashFlag(c).delete();
        }
    }
}
