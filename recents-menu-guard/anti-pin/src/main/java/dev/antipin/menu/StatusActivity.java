package dev.antipin.menu;

import android.app.Activity;
import android.app.admin.DevicePolicyManager;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.ComponentName;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.widget.ScrollView;
import android.widget.Toast;
import android.os.Bundle;
import android.provider.Settings;
import android.view.accessibility.AccessibilityManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.text.DateFormat;
import java.util.Date;

public final class StatusActivity extends Activity {
    private TextView status;
    private Button admin;
    private Button diagnostics;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        int pad = Math.round(20 * getResources().getDisplayMetrics().density);
        layout.setPadding(pad, pad, pad, pad);
        TextView description = new TextView(this);
        description.setText("Enable Recents Menu Guard in Accessibility. When the Recents screen opens, the guard requests Back; if Recents is still open it requests Back again, then taps the latest app's card, then Home. If an app-icon menu in Recents still appears, the guard looks for the English menu and asks Android to close it. A fast tap can still win. When the Active apps panel opens, the guard presses Done (or Back if Done is not found). If an app gets pinned, the guard checks for a system-provided unpin action.");
        layout.addView(description);
        status = new TextView(this);
        status.setPadding(0, pad, 0, pad);
        layout.addView(status);
        Button settings = new Button(this);
        settings.setText("Open Accessibility settings");
        settings.setOnClickListener(view -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        layout.addView(settings);
        admin = new Button(this);
        admin.setOnClickListener(view -> startActivity(new Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN)
                .putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, new ComponentName(this, AdminReceiver.class))
                .putExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION, "While active, Android will not uninstall "
                        + "Recents Menu Guard, and App info cannot force stop it. To undo, deactivate it "
                        + "under Device admin apps in Settings.")));
        layout.addView(admin);
        diagnostics = new Button(this);
        diagnostics.setOnClickListener(view -> {
            Diag.setVerbose(this, !Diag.verbose());
            refresh();
        });
        layout.addView(diagnostics);
        Button report = new Button(this);
        report.setText("Save & share diagnostics report");
        report.setOnClickListener(view -> shareReport());
        layout.addView(report);
        Button clear = new Button(this);
        clear.setText("Clear diagnostics log");
        clear.setOnClickListener(view -> {
            Diag.clear();
            Toast.makeText(this, "Diagnostics log cleared", Toast.LENGTH_SHORT).show();
        });
        layout.addView(clear);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(layout);
        setContentView(scroll);
    }

    // Builds the report off the main thread, saves it to Downloads, then opens the share sheet.
    private void shareReport() {
        Toast.makeText(this, "Building diagnostics report…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            String text = Diag.report(this);
            Uri uri;
            String error = null;
            try {
                uri = Diag.saveToDownloads(this, text);
            } catch (Exception e) {
                uri = null;
                error = e.toString();
            }
            Uri saved = uri;
            String failure = error;
            runOnUiThread(() -> {
                Intent send = new Intent(Intent.ACTION_SEND).setType("text/plain")
                        .putExtra(Intent.EXTRA_SUBJECT, "Recents Menu Guard diagnostics");
                if (saved != null) {
                    Toast.makeText(this, "Saved to Downloads", Toast.LENGTH_LONG).show();
                    send.putExtra(Intent.EXTRA_STREAM, saved).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                } else {
                    if (failure != null) Toast.makeText(this, "Could not save: " + failure, Toast.LENGTH_LONG).show();
                    send.putExtra(Intent.EXTRA_TEXT, text.length() > 150_000
                            ? text.substring(text.length() - 150_000) : text);
                }
                startActivity(Intent.createChooser(send, "Share diagnostics report"));
            });
        }, "guard-report").start();
    }

    @Override protected void onResume() {
        super.onResume();
        // Opening this screen is an allowed moment to start a foreground service.
        KeepAliveService.start(this, "status screen");
        refresh();
        status.postDelayed(this::refresh, 1000);
    }

    private String keepAliveLine(SharedPreferences prefs) {
        if (KeepAliveService.running) {
            return "running since " + timestamp(prefs.getLong("keepAliveSince", 0))
                    + " (started by " + prefs.getString("keepAliveFrom", "?") + ")";
        }
        return "not running (" + prefs.getString("keepAliveResult", "not started") + ")";
    }

    private void refresh() {
        if (isFinishing()) return;
        AccessibilityManager manager = getSystemService(AccessibilityManager.class);
        boolean enabled = false;
        for (AccessibilityServiceInfo info : manager.getEnabledAccessibilityServiceList(
                AccessibilityServiceInfo.FEEDBACK_ALL_MASK)) {
            if (new ComponentName(this, MenuGuard.class).equals(ComponentName.unflattenFromString(info.getId()))) {
                enabled = true;
                break;
            }
        }
        SharedPreferences prefs = MenuGuard.status(this);
        String result = prefs.contains("lastRequest")
                ? (prefs.getBoolean("accepted", false) ? "accepted" : "declined") : "none";
        boolean blockRecents = MenuGuard.config(this).getBoolean("blockRecents", true);
        boolean adminActive = getSystemService(DevicePolicyManager.class)
                .isAdminActive(new ComponentName(this, AdminReceiver.class));
        admin.setEnabled(!adminActive);
        admin.setText(adminActive ? "Device admin active" : "Activate device admin");
        String enabledSetting = Settings.Secure.getString(getContentResolver(),
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        ComponentName guard = new ComponentName(this, MenuGuard.class);
        boolean inSettings = enabledSetting != null && (enabledSetting.contains(guard.flattenToString())
                || enabledSetting.contains(guard.flattenToShortString()));
        long since = MenuGuard.config(this).getLong("diagnosticsSince", 0);
        diagnostics.setText(Diag.verbose() ? "Stop detailed diagnostics" : "Start detailed diagnostics");
        status.setText("Accessibility: on in Settings " + (inSettings ? "yes" : "no")
                + ", connected now " + (enabled ? "yes" : "no") +
                "\nDetailed diagnostics: " + (Diag.verbose() ? "on since " + timestamp(since) : "off")
                + " (log " + Diag.logSize() / 1024 + " kB)" +
                "\nLast connected: " + timestamp(prefs.getLong("connected", 0)) +
                "\nDevice admin: " + (adminActive ? "active (uninstall blocked)" : "not active") +
                "\nKeep-alive service: " + keepAliveLine(prefs) +
                "\nGuard's own row in Active apps: " + prefs.getString("guardRow", "not seen yet")
                + (prefs.contains("guardRowSeen") ? " (" + timestamp(prefs.getLong("guardRowSeen", 0)) + ")" : "") +
                "\nRecents screen block: " + (blockRecents ? "on" : "off") +
                "\nRecents blocks: " + prefs.getInt("recentsBlocks", 0) +
                "\nLast block: " + timestamp(prefs.getLong("lastRecentsBlock", 0)) +
                " (last step: " + prefs.getString("recentsLastStep", "none") + ", via "
                + prefs.getString("recentsTrigger", "n/a") + ")" +
                "\nWindow change to first request: " + (prefs.getLong("recentsLatencyMs", -1) < 0 ? "n/a"
                        : prefs.getLong("recentsLatencyMs", -1) + " ms") +
                "\nBack requests: " + prefs.getInt("requests", 0) +
                "\nLast request: " + timestamp(prefs.getLong("lastRequest", 0)) + " (" + result + ")" +
                "\nActive apps dismissals: " + prefs.getInt("panelRequests", 0) +
                "\nLast dismissal: " + timestamp(prefs.getLong("lastPanelRequest", 0)) +
                " (" + prefs.getString("panelResult", "none") + ", via "
                + prefs.getString("panelTrigger", "n/a") + ")" +
                "\nWindow change to request: " + (prefs.getLong("panelLatencyMs", -1) < 0 ? "n/a"
                        : prefs.getLong("panelLatencyMs", -1) + " ms") +
                "\nAfter-boot nudge: " + timestamp(prefs.getLong("nudgeRequested", 0)) +
                " (" + prefs.getString("nudgeResult", "none") + "; opened "
                + timestamp(prefs.getLong("nudgeResumed", 0)) + ")" +
                "\nAt the last action: event delivery " + prefs.getLong("eventDelayMs", -1)
                + " ms, longest poll gap " + prefs.getLong("pollGapMs", 0) + " ms (normal 750)" +
                "\nLast pin detected: " + timestamp(prefs.getLong("pinSeen", 0)) +
                "\n" + prefs.getString("pinResult", "No pin observed"));
    }

    private static String timestamp(long value) {
        return value == 0 ? "never" : DateFormat.getDateTimeInstance().format(new Date(value));
    }
}
