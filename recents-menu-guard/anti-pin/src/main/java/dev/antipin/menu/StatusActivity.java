package dev.antipin.menu;

import android.app.Activity;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.ComponentName;
import android.content.Intent;
import android.content.SharedPreferences;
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
        setContentView(layout);
    }

    @Override protected void onResume() {
        super.onResume();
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
        status.setText("Service enabled: " + (enabled ? "yes" : "no") +
                "\nLast connected: " + timestamp(prefs.getLong("connected", 0)) +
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
                "\nLast pin detected: " + timestamp(prefs.getLong("pinSeen", 0)) +
                "\n" + prefs.getString("pinResult", "No pin observed"));
    }

    private static String timestamp(long value) {
        return value == 0 ? "never" : DateFormat.getDateTimeInstance().format(new Date(value));
    }
}
