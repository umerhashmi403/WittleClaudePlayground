package app.settingsgate;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.admin.DevicePolicyManager;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.List;

/**
 * Lockdown recovery without the password. Runs pinned by the device owner: only Settings and
 * the protected apps can be opened, and Settings search and everything else stay out of reach.
 * When every missing permission is back on, the lockdown ends and the phone restarts.
 */
public class RestoreActivity extends Activity {
    private final Handler ui = new Handler(Looper.getMainLooper());
    private LinearLayout list;
    private TextView status;
    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            refresh();
            ui.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (!Gate.inLockdown(this) || !Gate.restoreSessionActive(this)) {
            finish();
            return;
        }
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);
        scroll.addView(root);

        TextView title = new TextView(this);
        title.setText("Restore permissions");
        title.setTextAppearance(android.R.style.TextAppearance_Large);
        root.addView(title);

        TextView help = new TextView(this);
        help.setText("Switch each item below back on. Only Settings, your protected apps and Digital Wellbeing can be "
                + "opened until you're done. The moment everything is back on, the lockdown ends "
                + "and the phone restarts.");
        help.setPadding(0, pad / 2, 0, pad / 2);
        root.addView(help);

        status = new TextView(this);
        status.setId(R.id.restoreStatus);
        root.addView(status);

        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        root.addView(list);

        for (String p : Gate.protectedPackages(this)) {
            Intent launch = getPackageManager().getLaunchIntentForPackage(p);
            if (launch == null) continue;
            Button b = new Button(this);
            b.setText("Open " + label(p));
            b.setOnClickListener(v -> open(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)));
            root.addView(b);
        }

        Button leave = new Button(this);
        leave.setId(R.id.restoreLeave);
        leave.setText("Leave (stay locked down)");
        leave.setOnClickListener(v -> leave());
        root.addView(leave);
        setContentView(scroll);
    }

    @Override
    protected void onResume() {
        super.onResume();
        ActivityManager am = getSystemService(ActivityManager.class);
        if (am.getLockTaskModeState() == ActivityManager.LOCK_TASK_MODE_NONE) {
            try {
                startLockTask(); // allowlisted, so pinned at once without asking
            } catch (RuntimeException e) {
                status.setText("Couldn't pin this session: " + e.getMessage());
            }
        }
        ui.post(tick);
    }

    @Override
    protected void onPause() {
        super.onPause();
        ui.removeCallbacks(tick);
    }

    private void refresh() {
        if (Gate.checkRestoreComplete(this)) {
            status.setText("Everything is back on. The lockdown has ended; restarting...");
            list.removeAllViews();
            return;
        }
        if (!Gate.restoreSessionActive(this) || !Gate.inLockdown(this)) {
            leave();
            return;
        }
        List<String> missing = Gate.lockdownStillMissing(this);
        status.setText("Still off: " + missing.size());
        if (list.getChildCount() == missing.size()) return;
        list.removeAllViews();
        for (String item : missing) {
            Button b = new Button(this);
            b.setText("Switch on: " + Gate.itemLabel(item) + " (" + Gate.itemPackage(item) + ")");
            b.setAllCaps(false);
            b.setOnClickListener(v -> {
                if (item.startsWith("running ")) {
                    // Wake it: reconnect the service, then open the app itself.
                    ComponentName cn = ComponentName.unflattenFromString(
                            item.substring(item.lastIndexOf(' ') + 1));
                    if (cn != null) Gate.rebindAccessibility(this, cn);
                }
                open(intentFor(this, item));
            });
            list.addView(b);
        }
    }

    private void leave() {
        Gate.endRestoreSession(this);
        try {
            stopLockTask();
        } catch (RuntimeException ignored) {
        }
        finish();
    }

    private String label(String pkg) {
        try {
            PackageManager pm = getPackageManager();
            return pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString();
        } catch (PackageManager.NameNotFoundException e) {
            return pkg;
        }
    }

    private void open(Intent i) {
        try {
            startActivity(i);
        } catch (ActivityNotFoundException | SecurityException e) {
            try {
                startActivity(new Intent(Settings.ACTION_SETTINGS));
            } catch (RuntimeException ignored) {
            }
        }
    }

    /** Where an item is switched back on; a paused app is unpaused in Digital Wellbeing. */
    static Intent intentFor(Context c, String item) {
        if (item.startsWith("running ")) {
            // Opening the app wakes it; its battery settings are on its App info page.
            Intent i = c.getPackageManager().getLaunchIntentForPackage(Gate.itemPackage(item));
            if (i != null) return i;
            return new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + Gate.itemPackage(item)));
        }
        if (item.startsWith("not paused ")) {
            for (String w : Gate.WELLBEING) {
                Intent i = c.getPackageManager().getLaunchIntentForPackage(w);
                if (i != null) return i;
            }
            return new Intent(Settings.ACTION_SETTINGS); // Digital Wellbeing is listed there
        }
        return intentFor(item);
    }

    /** The Settings page where an item is switched back on. */
    static Intent intentFor(String item) {
        String last = item.substring(item.lastIndexOf(' ') + 1);
        if (item.startsWith("display over other apps ")) {
            return new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + last));
        }
        if (item.startsWith("usage access ")) {
            return new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS, Uri.parse("package:" + last));
        }
        if (item.startsWith("notification access ")) {
            ComponentName cn = ComponentName.unflattenFromString(last);
            if (cn != null && Build.VERSION.SDK_INT >= 30) {
                return new Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                        .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, cn.flattenToString());
            }
            return new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS);
        }
        if (item.startsWith("device admin ")) {
            ComponentName cn = ComponentName.unflattenFromString(last);
            return new Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN)
                    .putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, cn);
        }
        if (item.startsWith("accessibility service ")) {
            return new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
        }
        if (item.startsWith("exact alarms ") && Build.VERSION.SDK_INT >= 31) {
            return new Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:" + last));
        }
        if (item.startsWith("modify system settings ")) {
            return new Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:" + last));
        }
        if (item.startsWith("keeps permissions if unused ")) {
            return new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + last));
        }
        if (item.startsWith("unrestricted battery ")) {
            if (last.equals("app.settingsgate")) {
                // Settings Gate's own: Android's prompt asks to exempt it again.
                return new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + last));
            }
            return new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + last));
        }
        if (item.startsWith("permission ")) {
            String[] parts = item.split(" ");
            return new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + (parts.length > 1 ? parts[1] : last)));
        }
        return new Intent(Settings.ACTION_SETTINGS);
    }
}
