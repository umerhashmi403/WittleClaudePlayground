package app.idlekick.testapp;

import android.app.Activity;
import android.app.PictureInPictureParams;
import android.os.Bundle;
import android.util.Rational;
import android.view.Gravity;
import android.widget.TextView;

/** Big label with the package name. Launched with --ez pip true, it shrinks into picture-in-picture. */
public class MainActivity extends Activity {
    private boolean pipDone;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        TextView t = new TextView(this);
        t.setText(getPackageName());
        t.setTextSize(28);
        t.setGravity(Gravity.CENTER);
        setContentView(t);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!pipDone && getIntent().getBooleanExtra("pip", false)) {
            pipDone = true;
            getWindow().getDecorView().postDelayed(() -> enterPictureInPictureMode(
                    new PictureInPictureParams.Builder().setAspectRatio(new Rational(16, 9)).build()), 500);
        }
    }
}
