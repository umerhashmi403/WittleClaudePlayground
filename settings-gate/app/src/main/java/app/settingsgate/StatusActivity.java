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
        refresh();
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
            sb.append("\nTo exempt an app: during a Settings unlock, set App info › Battery to Unrestricted. "
                    + "If that page is greyed out, the app itself has to ask Android, or it needs adb "
                    + "before the password is set (see the README).\n");
        }
        summary.setText(sb.toString());
        StringBuilder lb = new StringBuilder();
        int n = 0;
        for (String[] e : BlockerLog.entries(this)) {
            if (n++ >= 100) break;
            lb.append(t.format(new Date(Long.parseLong(e[0])))).append("  ").append(e[1]).append('\n');
        }
        log.setText(lb.length() == 0 ? "Nothing yet." : lb.toString());
    }
}
