package app.settingsgate;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.os.Bundle;
import android.provider.Settings;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Blocker status (no password, read only): for each protected app, whether its accessibility
 * service is running and what its foreground services did, then the watchdog's recent log.
 */
public class StatusActivity extends Activity {
    private TextView summary;
    private TextView log;
    private Button usage;
    private Button battery;
    private LinearLayout batteryList;
    private String pendingBattery;   // the app the battery helper opened App info for
    private Button mode;

    private void showMode() {
        mode.setText(Diagnostics.modeOn(this)
                ? "Diagnostics mode: ON (notification has Capture screen). Tap to turn off"
                : "Diagnostics mode: off. Tap to turn on (adds a Capture screen notification)");
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("Blocker status");
        title.setTextAppearance(android.R.style.TextAppearance_Large);
        root.addView(title);

        summary = new TextView(this);
        summary.setId(R.id.statusSummary);
        summary.setTextIsSelectable(true);
        summary.setPadding(0, pad / 2, 0, pad / 2);
        root.addView(summary);

        usage = new Button(this);
        usage.setId(R.id.statusUsage);
        usage.setAllCaps(false);
        usage.setText("Grant usage access (for the foreground-service log)");
        usage.setOnClickListener(v -> {
            try {
                startActivity(new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS));
            } catch (RuntimeException ignored) {
            }
        });
        root.addView(usage);

        battery = new Button(this);
        battery.setId(R.id.statusBattery);
        battery.setAllCaps(false);
        battery.setText("Exempt Settings Gate from battery optimisation");
        battery.setOnClickListener(v -> {
            try {
                startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        android.net.Uri.parse("package:" + getPackageName())));
            } catch (RuntimeException e) {
                try {
                    startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
                } catch (RuntimeException ignored) {
                }
            }
        });
        root.addView(battery);

        batteryList = new LinearLayout(this);
        batteryList.setId(R.id.statusBatteryList);
        batteryList.setOrientation(LinearLayout.VERTICAL);
        root.addView(batteryList);

        Button diag = new Button(this);
        diag.setId(R.id.statusDiagSave);
        diag.setAllCaps(false);
        diag.setText("Save diagnostics report (to Downloads)");
        diag.setOnClickListener(v -> {
            diag.setEnabled(false);
            diag.setText("Saving diagnostics...");
            new Thread(() -> {
                android.net.Uri uri = Diagnostics.save(this);
                runOnUiThread(() -> {
                    diag.setEnabled(true);
                    diag.setText("Save diagnostics report (to Downloads)");
                    if (uri == null) {
                        android.widget.Toast.makeText(this, "Couldn't save the report.", android.widget.Toast.LENGTH_LONG).show();
                        return;
                    }
                    android.widget.Toast.makeText(this, "Saved to Downloads.", android.widget.Toast.LENGTH_LONG).show();
                    try {
                        startActivity(Intent.createChooser(new Intent(Intent.ACTION_SEND)
                                .setType("text/plain")
                                .putExtra(Intent.EXTRA_STREAM, uri)
                                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Share diagnostics"));
                    } catch (RuntimeException ignored) {
                    }
                });
            }).start();
        });
        root.addView(diag);

        mode = new Button(this);
        mode.setId(R.id.statusDiagMode);
        mode.setAllCaps(false);
        mode.setOnClickListener(v -> {
            Diagnostics.setMode(this, !Diagnostics.modeOn(this));
            showMode();
        });
        root.addView(mode);

        TextView logTitle = new TextView(this);
        logTitle.setText("Recent events (newest first)");
        logTitle.setTextAppearance(android.R.style.TextAppearance_Medium);
        logTitle.setPadding(0, pad, 0, 0);
        root.addView(logTitle);

        log = new TextView(this);
        log.setId(R.id.statusLog);
        log.setTextIsSelectable(true);
        root.addView(log);

        ScrollView sv = new ScrollView(this);
        sv.addView(root);
        setContentView(sv);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (pendingBattery != null) finishBatteryHelper(pendingBattery);
        pendingBattery = null;
        refresh();
    }

    /** One button per protected app that isn't exempt (battery helper, during a Settings unlock). */
    private void showBatteryHelper(List<String> prot) {
        batteryList.removeAllViews();
        boolean open = Gate.isUnlocked(this, Gate.Scope.SETTINGS);
        for (String pkg : prot) {
            if (!Gate.isInstalled(this, pkg)) continue;
            String label = Limits.label(this, pkg);
            ComponentName adm = Gate.adminOf(this, pkg);
            boolean exempt = Gate.batteryExempt(this, pkg);
            if (!exempt) {
                Button b = new Button(this);
                b.setAllCaps(false);
                b.setContentDescription("exempt " + pkg);
                b.setText(open ? "Exempt " + label + " from battery optimisation"
                        : "Exempt " + label + " from battery optimisation (unlock Settings first)");
                b.setEnabled(open);
                b.setOnClickListener(v -> startBatteryHelper(pkg));
                batteryList.addView(b);
            }
            if (adm != null && open && Gate.keptAdmins(this).contains(adm.flattenToString())
                    && !Gate.dpm(this).isAdminActive(adm)) {
                Button b = new Button(this);
                b.setAllCaps(false);
                b.setContentDescription("admin on " + pkg);
                b.setText("Switch " + label + "'s device admin back on");
                b.setOnClickListener(v -> openAdminPage(adm));
                batteryList.addView(b);
            }
        }
    }

    private void startBatteryHelper(String pkg) {
        if (!Gate.startBatteryLift(this, pkg)) {
            android.widget.Toast.makeText(this, "Unlock Settings first.", android.widget.Toast.LENGTH_LONG).show();
            return;
        }
        pendingBattery = pkg;
        android.widget.Toast.makeText(this, "Tap Battery (App battery usage), pick Unrestricted, then come back here.",
                android.widget.Toast.LENGTH_LONG).show();
        try {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    android.net.Uri.parse("package:" + pkg)));
        } catch (RuntimeException e) {
            Gate.endBatteryLift(this);
            pendingBattery = null;
        }
    }

    private void finishBatteryHelper(String pkg) {
        Gate.endBatteryLift(this);
        String label = Limits.label(this, pkg);
        if (Gate.batteryExempt(this, pkg)) {
            android.widget.Toast.makeText(this, label + " is exempt now.", android.widget.Toast.LENGTH_LONG).show();
            return;
        }
        ComponentName adm = Gate.adminOf(this, pkg);
        if (adm != null && Gate.dpm(this).isAdminActive(adm)) {
            new android.app.AlertDialog.Builder(this)
                    .setTitle(label + " isn't exempt yet")
                    .setMessage("If its Battery page was still greyed out, its device admin is the cause. "
                            + "Switch the admin off, tap Exempt again and pick Unrestricted, then switch the "
                            + "admin back on (a button for that appears here). If Settings relocks with the "
                            + "admin still off, the lockdown starts until it's back on.")
                    .setNegativeButton("Not now", null)
                    .setPositiveButton("Switch admin off", (d, w) -> openAdminPage(adm))
                    .show();
        } else {
            android.widget.Toast.makeText(this, label + " isn't exempt: its Battery page stayed greyed out. "
                    + "adb is the remaining route (see the README).", android.widget.Toast.LENGTH_LONG).show();
        }
    }

    /** Android's page for that admin: Deactivate if it's active, Activate if not. */
    private void openAdminPage(ComponentName adm) {
        try {
            startActivity(new Intent(android.app.admin.DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN)
                    .putExtra(android.app.admin.DevicePolicyManager.EXTRA_DEVICE_ADMIN, adm));
        } catch (RuntimeException ignored) {
        }
    }

    private void refresh() {
        showMode();
        // Look now rather than waiting for the watchdog's next pass.
        new Thread(() -> {
            BlockerLog.noteRunning(this);
            BlockerLog.checkForegroundServices(this);
            runOnUiThread(this::show);
        }).start();
        show();
    }

    private void show() {
        SimpleDateFormat t = new SimpleDateFormat("MMM d HH:mm", Locale.getDefault());
        boolean access = BlockerLog.hasUsageAccess(this);
        usage.setVisibility(access ? android.view.View.GONE : android.view.View.VISIBLE);
        List<String> prot = Gate.protectedPackages(this);
        List<ComponentName> on = Gate.enabledAccessibility(this), running = Gate.boundAccessibility(this);
        Map<String, String> fgs = BlockerLog.fgsState(this);
        StringBuilder sb = new StringBuilder();
        boolean selfExempt = Gate.batteryExempt(this, getPackageName());
        battery.setVisibility(selfExempt ? android.view.View.GONE : android.view.View.VISIBLE);
        sb.append(selfExempt ? "Settings Gate: exempt from battery optimisation\n"
                : "Settings Gate: NOT exempt from battery optimisation, so Samsung's Device care can put "
                        + "it to sleep. Use the button below.\n");
        boolean anyNotExempt = false;
        if (prot.isEmpty()) sb.append("No protected apps yet (Admin options).\n");
        for (String pkg : prot) {
            sb.append(Limits.label(this, pkg)).append(" (").append(pkg).append(")\n");
            boolean any = false;
            for (String cand : Gate.candidates(this, pkg)) {
                if (!cand.startsWith("running ")) continue;
                ComponentName cn = ComponentName.unflattenFromString(cand.substring(8));
                if (cn == null) continue;
                any = true;
                String state = running.contains(cn) ? "running"
                        : on.contains(cn) ? "NOT running (switched on)" : "switched off";
                sb.append("  Accessibility service ").append(BlockerLog.shortClass(cn.getClassName()))
                        .append(": ").append(state).append('\n');
            }
            if (!any) sb.append("  No accessibility service\n");
            if (Gate.batteryExempt(this, pkg)) {
                sb.append("  Battery: exempt from optimisation\n");
            } else {
                anyNotExempt = true;
                sb.append("  Battery: NOT exempt (Samsung can put it to sleep, even if App info shows "
                        + "Unrestricted greyed out)\n");
            }
            if (!access) {
                sb.append("  Foreground services: needs usage access\n");
            } else {
                boolean seen = false;
                for (Map.Entry<String, String> e : fgs.entrySet()) {
                    if (!e.getKey().startsWith(pkg + "/")) continue;
                    seen = true;
                    String[] v = e.getValue().split(" ");
                    String when = v.length > 1 ? t.format(new Date(Long.parseLong(v[1]))) : "?";
                    sb.append("  Foreground service ")
                            .append(BlockerLog.shortClass(e.getKey().substring(pkg.length() + 1)))
                            .append(": ").append("start".equals(v[0]) ? "running since " : "stopped at ")
                            .append(when).append('\n');
                }
                if (!seen) sb.append("  Foreground services: none seen in the last day\n");
            }
        }
        if (anyNotExempt) {
            sb.append("\nTo exempt one: unlock Settings, tap its Exempt button below, then pick "
                    + "Battery › Unrestricted.\n");
        }
        summary.setText(sb.toString());
        showBatteryHelper(prot);
        StringBuilder lb = new StringBuilder();
        int n = 0;
        for (String[] e : BlockerLog.entries(this)) {
            if (n++ >= 100) break;
            lb.append(t.format(new Date(Long.parseLong(e[0])))).append("  ").append(e[1]).append('\n');
        }
        log.setText(lb.length() == 0 ? "Nothing yet." : lb.toString());
    }
}
