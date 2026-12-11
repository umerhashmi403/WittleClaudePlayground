package dev.studyfirst;

import android.app.Activity;
import android.os.Bundle;
import android.widget.TextView;

/** Installed only in the instrumentation APK, with a separate package and task. */
public final class SampleTimer extends Activity {
    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        TextView text = new TextView(this);
        text.setText("Timer is available");
        setContentView(text);
    }
}
