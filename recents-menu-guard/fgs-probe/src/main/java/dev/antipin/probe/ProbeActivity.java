package dev.antipin.probe;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;

/** Starts the probe service while the app is in the foreground, then closes. */
public final class ProbeActivity extends Activity {
    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        startForegroundService(new Intent(this, ProbeService.class));
        finish();
    }
}
