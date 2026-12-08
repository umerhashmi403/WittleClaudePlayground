package dev.antipin.probe;

import android.app.Activity;
import android.os.Bundle;
import android.widget.TextView;

/** A plain screen that stays in front, so CI can freeze a foreground app. */
public final class HoldActivity extends Activity {
    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        TextView text = new TextView(this);
        text.setText("Probe holding the screen");
        text.setTextSize(28);
        setContentView(text);
    }
}
