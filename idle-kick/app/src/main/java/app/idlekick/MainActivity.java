package app.idlekick;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class MainActivity extends Activity {

    private final Handler h = new Handler(Looper.getMainLooper());
    private LinearLayout setupBox, rulesBox;
    private TextView selfTest;
    private String setupSig = "", rulesSig = "";
    private final Map<Long, TextView> leftViews = new HashMap<>();

    private final Runnable refresher = new Runnable() {
        @Override public void run() {
            refresh();
            h.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        GuardService.start(this);
        RestartJob.schedule(this);
        int pad = Ui.dp(this, 18);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, Ui.dp(this, 6), pad, pad);

        TextView intro = Ui.text(this,
                "While a rule runs, its apps get sent to the home screen if the screen goes "
                        + "untouched for the idle limit. Rules can't be cancelled or shortened. "
                        + "You can only make them stricter: more time, more apps, or a shorter "
                        + "idle limit.", 14);
        intro.setTextColor(Ui.MUTED);
        root.addView(intro);

        root.addView(Ui.heading(this, "Setup"));
        setupBox = new LinearLayout(this);
        setupBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(setupBox);

        root.addView(Ui.heading(this, "Running rules"));
        rulesBox = new LinearLayout(this);
        rulesBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(rulesBox);

        Button add = new Button(this);
        add.setText("New rule");
        add.setOnClickListener(v -> startActivity(new Intent(this, NewRuleActivity.class)));
        root.addView(add, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        root.addView(Ui.heading(this, "Tasker"));
        LinearLayout keyRow = new LinearLayout(this);
        keyRow.setOrientation(LinearLayout.HORIZONTAL);
        keyRow.setGravity(Gravity.CENTER_VERTICAL);
        String key = Util.taskerKey(this);
        TextView keyText = Ui.text(this, "Rule key: " + key
                + "\nTasker's ADD_RULE intent must include the extra key:" + key, 13);
        keyText.setTextColor(Ui.MUTED);
        keyRow.addView(keyText, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        Button copy = Ui.flatButton(this, "Copy");
        copy.setOnClickListener(v -> {
            getSystemService(android.content.ClipboardManager.class).setPrimaryClip(
                    android.content.ClipData.newPlainText("Idle Kick key", key));
            toast("Key copied.");
        });
        keyRow.addView(copy);
        root.addView(keyRow);

        root.addView(Ui.heading(this, "Self-test"));
        selfTest = Ui.text(this, "", 13);
        selfTest.setTextColor(Ui.MUTED);
        root.addView(selfTest);

        ScrollView sv = new ScrollView(this);
        sv.addView(root);
        setContentView(sv);
    }

    @Override
    protected void onResume() {
        super.onResume();
        setupSig = ""; // permissions may have changed while away
        h.post(refresher);
    }

    @Override
    protected void onPause() {
        super.onPause();
        h.removeCallbacks(refresher);
    }

    // ------------------------------------------------------------------ refresh

    private void refresh() {
        // Views are only rebuilt when something changed, so buttons don't vanish mid-tap.
        boolean a11yOn = serviceEnabled();
        boolean a11yLive = KickService.running != null;
        boolean usage = Util.hasUsageAccess(this);
        boolean overlay = Util.canOverlay(this);
        DevicePolicyManager dpm = getSystemService(DevicePolicyManager.class);
        ComponentName admin = new ComponentName(this, AdminReceiver.class);
        boolean isAdmin = dpm.isAdminActive(admin);
        boolean battery = getSystemService(PowerManager.class)
                .isIgnoringBatteryOptimizations(getPackageName());
        boolean notif = Build.VERSION.SDK_INT < 33
                || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
        String mode = GuardService.mode;

        String sig = a11yOn + "/" + a11yLive + "/" + usage + "/" + overlay + "/" + isAdmin + "/"
                + battery + "/" + notif + "/" + mode;
        if (!sig.equals(setupSig)) {
            setupSig = sig;
            buildSetup(a11yOn, a11yLive, usage, overlay, admin, isAdmin, battery, notif, mode);
        }

        List<Rules.Rule> rules = Rules.get(this).snapshot();
        StringBuilder ids = new StringBuilder();
        for (Rules.Rule r : rules) {
            ids.append(r.id).append(':').append(r.pkgs.length).append(':').append(r.idleSec)
                    .append(':').append(r.totalMs).append(',');
        }
        if (!ids.toString().equals(rulesSig)) {
            rulesSig = ids.toString();
            buildRules(rules);
        }
        for (Rules.Rule r : rules) {
            TextView t = leftViews.get(r.id);
            if (t != null) t.setText("Ends in " + Rules.fmt(r.remainingMs));
        }

        String st = "Touches counted: " + Util.realTouches
                + "\nSynthetic taps ignored (auto-clickers, AutoInput): " + Util.syntheticTouches
                + "\nTouches on the pulled-down shade ignored: " + Util.coveredTouches
                + "\nKicks so far: " + Util.kicks;
        if (!TextUtils.isEmpty(Util.lastKickText)) st += "\nLast: " + Util.lastKickText;
        st += "\n\nTap around this screen: \"Touches counted\" should go up. (It only counts while "
                + "an enforcer is active: accessibility on, or the backup one during a rule.)";
        selfTest.setText(st);
    }

    private void buildSetup(boolean a11yOn, boolean a11yLive, boolean usage, boolean overlay,
                            ComponentName admin, boolean isAdmin, boolean battery, boolean notif,
                            String mode) {
        setupBox.removeAllViews();

        String now;
        boolean ok;
        switch (mode) {
            case "accessibility": now = "Enforced by: accessibility enforcer"; ok = true; break;
            case "backup": now = "Enforced by: backup enforcer (accessibility is off)"; ok = true; break;
            case "none": now = "Rules are running but NOTHING is enforcing them"; ok = false; break;
            case "no-rules": now = "No rules running"; ok = a11yLive || (usage && overlay); break;
            default: now = "Starting…"; ok = false;
        }
        TextView status = Ui.text(this, now, 15);
        status.setTypeface(Typeface.DEFAULT_BOLD);
        status.setTextColor(ok ? Ui.GOOD : Ui.BAD);
        status.setPadding(0, 0, 0, Ui.dp(this, 6));
        setupBox.addView(status);

        String svc = a11yLive ? "running" : a11yOn ? "enabled, starting…" : "off";
        addSetupRow("Accessibility enforcer (best)", svc, a11yLive,
                a11yLive ? null : "Open",
                () -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));

        addSetupRow("Backup: Usage access", usage ? "allowed" : "not allowed", usage,
                usage ? null : "Open",
                () -> open(new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS,
                        Uri.parse("package:" + getPackageName())),
                        new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)));

        addSetupRow("Backup: Display over other apps", overlay ? "allowed" : "not allowed", overlay,
                overlay ? null : "Open",
                () -> open(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + getPackageName())),
                        new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)));

        addSetupRow("Device admin", isAdmin ? "active" : "not active", isAdmin,
                isAdmin ? null : "Activate",
                () -> startActivity(new Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN)
                        .putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, admin)
                        .putExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION, getString(R.string.admin_desc))));

        addSetupRow("Battery", battery ? "unrestricted" : "optimized (can get paused)", battery,
                battery ? null : "Allow",
                () -> startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:" + getPackageName()))));

        addSetupRow("Status notification (optional)", notif ? "allowed" : "hidden", notif,
                notif ? null : "Allow",
                () -> requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1));
    }

    private void buildRules(List<Rules.Rule> rules) {
        rulesBox.removeAllViews();
        leftViews.clear();
        if (rules.isEmpty()) {
            TextView none = Ui.text(this, "No rules running.", 14);
            none.setTextColor(Ui.MUTED);
            none.setPadding(0, 0, 0, Ui.dp(this, 10));
            rulesBox.addView(none);
        }
        for (Rules.Rule r : rules) {
            LinearLayout card = Ui.card(this);
            TextView apps = Ui.text(this, r.appsText(), 16);
            apps.setTypeface(Typeface.DEFAULT_BOLD);
            card.addView(apps);
            TextView left = Ui.text(this, "Ends in " + Rules.fmt(r.remainingMs), 22);
            left.setPadding(0, Ui.dp(this, 4), 0, Ui.dp(this, 2));
            card.addView(left);
            leftViews.put(r.id, left);
            TextView meta = Ui.text(this, "Idle limit " + r.idleSec + "s · " + Rules.fmt(r.totalMs)
                    + " total · started by " + r.source, 13);
            meta.setTextColor(Ui.MUTED);
            card.addView(meta);

            LinearLayout btns = new LinearLayout(this);
            btns.setOrientation(LinearLayout.HORIZONTAL);
            btns.setGravity(Gravity.END);
            Button t = Ui.flatButton(this, "+ Time");
            t.setOnClickListener(v -> extendDialog(r));
            btns.addView(t);
            Button a = Ui.flatButton(this, "+ Apps");
            a.setOnClickListener(v -> startActivity(new Intent(this, NewRuleActivity.class)
                    .putExtra(NewRuleActivity.EXTRA_RULE, r.id)));
            btns.addView(a);
            if (r.idleSec > Rules.MIN_IDLE) {
                Button s = Ui.flatButton(this, "Shorter idle");
                s.setOnClickListener(v -> tightenDialog(r));
                btns.addView(s);
            }
            card.addView(btns);
            rulesBox.addView(card);
        }
    }

    // ------------------------------------------------------------------ stricter-only edits

    private void extendDialog(Rules.Rule r) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.HORIZONTAL);
        box.setGravity(Gravity.CENTER_VERTICAL);
        int p = Ui.dp(this, 20);
        box.setPadding(p, Ui.dp(this, 8), p, 0);
        EditText n = Ui.number(this, "1");
        box.addView(n);
        Spinner unit = Ui.unitSpinner(this);
        box.addView(unit);

        new AlertDialog.Builder(this)
                .setTitle("Add time")
                .setMessage(r.appsText() + "\nCurrently ends in " + Rules.fmt(r.remainingMs)
                        + ".\nAdded time can't be taken back.")
                .setView(box)
                .setPositiveButton("Add", (d, w) -> {
                    long amount;
                    try {
                        amount = Long.parseLong(n.getText().toString().trim());
                    } catch (NumberFormatException e) {
                        toast("Enter a whole number.");
                        return;
                    }
                    if (amount <= 0 || amount > 366L * 24 * 60) {
                        toast("Add between 1 minute and 366 days at a time.");
                        return;
                    }
                    long ms = amount * Ui.UNIT_MS[unit.getSelectedItemPosition()];
                    if (ms > Ui.MAX_ADD_MS) {
                        toast("Add between 1 minute and 366 days at a time.");
                        return;
                    }
                    if (Rules.get(this).extend(r.id, ms)) toast("Added " + Rules.fmt(ms) + ".");
                    else toast("That rule already ended. Start a new one instead.");
                    refresh();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void tightenDialog(Rules.Rule r) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.HORIZONTAL);
        box.setGravity(Gravity.CENTER_VERTICAL);
        int p = Ui.dp(this, 20);
        box.setPadding(p, Ui.dp(this, 8), p, 0);
        EditText n = Ui.number(this, String.valueOf(Math.max(Rules.MIN_IDLE, r.idleSec - 5)));
        box.addView(n);
        box.addView(Ui.text(this, "seconds", 15));

        new AlertDialog.Builder(this)
                .setTitle("Shorter idle limit")
                .setMessage(r.appsText() + "\nNow: " + r.idleSec + "s. New limit must be lower (min "
                        + Rules.MIN_IDLE + "s). This can't be raised again.")
                .setView(box)
                .setPositiveButton("Set", (d, w) -> {
                    int s;
                    try {
                        s = Integer.parseInt(n.getText().toString().trim());
                    } catch (NumberFormatException e) {
                        toast("Enter a whole number.");
                        return;
                    }
                    if (Rules.get(this).tighten(r.id, s)) toast("Idle limit is now " + s + "s.");
                    else toast("Must be lower than " + r.idleSec + "s and at least "
                            + Rules.MIN_IDLE + "s (or the rule already ended).");
                    refresh();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    // ------------------------------------------------------------------ helpers

    private void addSetupRow(String title, String state, boolean ok, String action, Runnable onAction) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, Ui.dp(this, 4), 0, Ui.dp(this, 4));
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.addView(Ui.text(this, title, 15));
        TextView s = Ui.text(this, (ok ? "● " : "○ ") + state, 13);
        s.setTextColor(ok ? Ui.GOOD : Ui.BAD);
        texts.addView(s);
        row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        if (action != null) {
            Button b = new Button(this);
            b.setText(action);
            b.setOnClickListener(v -> {
                try {
                    onAction.run();
                } catch (Exception e) {
                    toast("Couldn't open that screen (Settings may be locked).");
                }
            });
            row.addView(b);
        }
        setupBox.addView(row);
    }

    private boolean serviceEnabled() {
        String s = Settings.Secure.getString(getContentResolver(),
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (s == null) return false;
        ComponentName me = new ComponentName(this, KickService.class);
        for (String part : s.split(":")) {
            if (me.equals(ComponentName.unflattenFromString(part))) return true;
        }
        return false;
    }

    private void open(Intent primary, Intent fallback) {
        try {
            startActivity(primary);
        } catch (Exception e) {
            startActivity(fallback);
        }
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }
}
