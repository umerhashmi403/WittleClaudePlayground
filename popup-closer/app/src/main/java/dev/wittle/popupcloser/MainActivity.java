package dev.wittle.popupcloser;

import android.app.Activity;
import android.app.ActivityOptions;
import android.app.admin.DevicePolicyManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/** Setup and diagnostics screen. */
public class MainActivity extends Activity {
    private TextView status;
    private TextView log;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ScrollView scroll = new ScrollView(this);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(16);
        col.setPadding(pad, pad, pad, pad);
        scroll.addView(col);
        scroll.setOnApplyWindowInsetsListener((v, insets) -> {
            int top, bottom;
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets i = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                top = i.top; bottom = i.bottom;
            } else {
                top = insets.getSystemWindowInsetTop(); bottom = insets.getSystemWindowInsetBottom();
            }
            v.setPadding(0, top, 0, bottom);
            return insets;
        });

        TextView title = new TextView(this);
        title.setText("Pop-up Closer");
        title.setTextSize(24);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        col.addView(title);

        TextView about = text("Closes any app opened in a pop-up view (floating) window by pressing its X button. "
                + "Split screen and picture-in-picture are left alone. While it closes a pop-up, your touches are "
                + "blocked for up to 5 seconds.");
        col.addView(about);

        status = text("");
        status.setTypeface(Typeface.MONOSPACE);
        status.setPadding(0, dp(12), 0, dp(12));
        col.addView(status);

        col.addView(button("1. Turn on the accessibility service", v ->
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))));
        col.addView(text("If the switch is greyed out (Android 13+): open App info below, tap ⋮ (top right) → "
                + "\"Allow restricted settings\", then try again."));
        col.addView(button("Open App info", v -> startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:" + getPackageName())))));
        col.addView(button("2. Activate device admin", v -> {
            Intent i = new Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN);
            i.putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, AdminReceiver.component(this));
            i.putExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                    "Uses no admin powers. While active, Android won't uninstall the app until you deactivate it here.");
            startActivity(i);
        }));
        col.addView(text("If it stops working after a while on Samsung: Settings → Battery → Background usage limits, "
                + "and add Pop-up Closer to the never-sleeping apps."));

        col.addView(header("Test & diagnostics"));
        col.addView(button("Open a test pop-up", v -> openTestPopup()));
        col.addView(text("On Samsung this opens as a pop-up and should close within a second. If it opens full "
                + "screen instead: Recents → tap the \"Pop-up Closer test\" icon → Open in pop-up view."));
        col.addView(button("Record screen in 5 s (open a pop-up meanwhile)", v -> {
            PopupCloserService s = PopupCloserService.instance;
            if (s == null) {
                toast("Accessibility service is off");
                return;
            }
            s.dumpLater(5000);
            toast("Recording in 5 seconds…");
        }));
        col.addView(button("Share diagnostics", v -> share()));
        col.addView(button("Copy diagnostics", v -> {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("Pop-up Closer diagnostics", truncate(DiagLog.report(this))));
            toast("Copied");
        }));
        col.addView(button("Clear log", v -> {
            DiagLog.clear(this);
            refresh();
        }));

        col.addView(header("Log (newest first)"));
        log = text("");
        log.setTypeface(Typeface.MONOSPACE);
        log.setTextSize(11);
        log.setTextIsSelectable(true);
        col.addView(log);

        setContentView(scroll);
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
        if (getIntent().getBooleanExtra("test_popup", false)) {
            getIntent().removeExtra("test_popup");
            openTestPopup();
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
    }

    private void refresh() {
        boolean a11y = isServiceEnabled();
        DevicePolicyManager dpm = (DevicePolicyManager) getSystemService(Context.DEVICE_POLICY_SERVICE);
        boolean admin = dpm.isAdminActive(AdminReceiver.component(this));
        boolean filter = Build.VERSION.SDK_INT >= TouchBlocker.FILTER_MIN_SDK;
        status.setText("Accessibility service : " + (a11y ? "ON" : "OFF")
                + (a11y && PopupCloserService.instance == null ? " (not connected yet)" : "") + "\n"
                + "Device admin          : " + (admin ? "ACTIVE" : "inactive") + "\n"
                + "Touch blocking        : overlay" + (filter ? " + touchscreen filter" : "") + "\n"
                + "Android               : " + Build.VERSION.RELEASE + " (SDK " + Build.VERSION.SDK_INT + "), "
                + Build.MANUFACTURER + " " + Build.MODEL);
        status.setTextColor(a11y ? Color.rgb(0, 110, 0) : Color.rgb(170, 0, 0));
        log.setText(DiagLog.readLog(this, 80));
    }

    private boolean isServiceEnabled() {
        String enabled = Settings.Secure.getString(getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (TextUtils.isEmpty(enabled)) return false;
        ComponentName me = new ComponentName(this, PopupCloserService.class);
        for (String s : enabled.split(":")) {
            ComponentName c = ComponentName.unflattenFromString(s);
            if (me.equals(c)) return true;
        }
        return false;
    }

    /** Launches the test window with launch bounds, which opens it as a pop-up/freeform window where supported. */
    private void openTestPopup() {
        DisplayMetrics m = getResources().getDisplayMetrics();
        int w = m.widthPixels, h = m.heightPixels;
        Rect bounds = new Rect(w / 8, h / 4, w * 7 / 8, h * 3 / 5);
        Intent i = new Intent(this, TestTargetActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK);
        ActivityOptions opts = ActivityOptions.makeBasic().setLaunchBounds(bounds);
        DiagLog.log(this, "test pop-up launched with bounds " + bounds.toShortString());
        moveTaskToBack(true); // so the home screen, not this app, is behind the pop-up
        startActivity(i, opts.toBundle());
    }

    private void share() {
        Intent i = new Intent(Intent.ACTION_SEND);
        i.setType("text/plain");
        i.putExtra(Intent.EXTRA_SUBJECT, "Pop-up Closer diagnostics");
        i.putExtra(Intent.EXTRA_TEXT, truncate(DiagLog.report(this)));
        startActivity(Intent.createChooser(i, "Share diagnostics"));
    }

    private static String truncate(String s) {
        int max = 300_000;
        return s.length() <= max ? s : s.substring(0, max) + "\n…(truncated)";
    }

    // ------------------------------------------------------------------ tiny view helpers

    private TextView text(String s) {
        TextView tv = new TextView(this);
        tv.setText(s);
        tv.setTextSize(14);
        tv.setPadding(0, dp(4), 0, dp(4));
        return tv;
    }

    private TextView header(String s) {
        TextView tv = text(s);
        tv.setTextSize(18);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(0, dp(20), 0, dp(4));
        return tv;
    }

    private Button button(String s, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(s);
        b.setAllCaps(false);
        b.setOnClickListener(l);
        return b;
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }
}
