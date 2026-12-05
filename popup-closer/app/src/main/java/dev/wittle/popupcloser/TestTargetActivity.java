package dev.wittle.popupcloser;

import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.widget.TextView;

/**
 * Harmless window used to test closing: "Open test pop-up" in the app launches it in a pop-up window.
 * Logs every touch it receives so CI can tell whether the touch blocker let a touch through.
 */
public class TestTargetActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        TextView tv = new TextView(this);
        tv.setText("Pop-up Closer test window\n\nPut this window in pop-up view (Recents → its icon → "
                + "Open in pop-up view). It should then close on its own.");
        tv.setGravity(Gravity.CENTER);
        tv.setTextSize(18);
        tv.setPadding(48, 48, 48, 48);
        tv.setBackgroundColor(Color.rgb(255, 236, 179));
        tv.setTextColor(Color.BLACK);
        setContentView(tv);
        Log.i(DiagLog.TAG, "TARGET created inMultiWindow=" + isInMultiWindowMode());
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        if (ev.getActionMasked() == MotionEvent.ACTION_DOWN) {
            Log.i(DiagLog.TAG, "TARGET touch at " + (int) ev.getRawX() + "," + (int) ev.getRawY());
        }
        return super.dispatchTouchEvent(ev);
    }

    @Override
    public void onBackPressed() {
        Log.i(DiagLog.TAG, "TARGET back");
        super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        Log.i(DiagLog.TAG, "TARGET destroyed");
        super.onDestroy();
    }
}
