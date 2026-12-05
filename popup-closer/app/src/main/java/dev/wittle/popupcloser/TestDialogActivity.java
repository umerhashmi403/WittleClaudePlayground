package dev.wittle.popupcloser;

import android.app.Activity;
import android.os.Bundle;
import android.util.Log;
import android.widget.TextView;

/** A dialog-themed activity. Geometrically it looks like a pop-up; the closer must leave it alone. */
public class TestDialogActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        TextView tv = new TextView(this);
        tv.setText("Test dialog. This must NOT be closed.");
        tv.setPadding(48, 48, 48, 48);
        setContentView(tv);
        Log.i(DiagLog.TAG, "DIALOG created");
    }

    @Override
    protected void onDestroy() {
        Log.i(DiagLog.TAG, "DIALOG destroyed");
        super.onDestroy();
    }
}
