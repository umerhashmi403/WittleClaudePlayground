package app.idlekick;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;

/**
 * Add-only API so Tasker can start rules on a schedule or trigger.
 *
 * Tasker: Send Intent
 *   Action:  app.idlekick.ADD_RULE
 *   Extra:   key:ABCD-EFGH                            (shown on Idle Kick's main screen; required)
 *   Extra:   packages:jp.example.app,com.other.app   (comma-separated package names)
 *   Extra:   duration:2h                              (45m, 2h, 3d, or a bare number = minutes)
 *   Extra:   idle_seconds:30                          (optional, default 30)
 *   Package: app.idlekick
 *   Target:  Broadcast Receiver
 *
 * It can only ADD rules (nothing can remove one), each call is capped at 7 days, and it needs the
 * per-install key, so no other app on the phone can stack unremovable rules. Home screen, phone and
 * emergency apps are never lockable.
 */
public class RuleReceiver extends BroadcastReceiver {

    static final String ACTION_ADD = "app.idlekick.ADD_RULE";
    private static final long MAX_MS = 7L * 24 * 3600 * 1000;

    @Override
    public void onReceive(Context c, Intent intent) {
        if (!ACTION_ADD.equals(intent.getAction())) return;
        if (!Util.keyMatches(c, str(intent, "key"))) {
            Util.log("ADD_RULE rejected: wrong or missing key");
            toast(c, "Idle Kick: rule ignored (wrong or missing key)");
            return;
        }
        String pk = str(intent, "packages");
        long ms = Rules.parseDuration(str(intent, "duration"));
        int idle = 30;
        try {
            String s = str(intent, "idle_seconds");
            if (s != null && !s.trim().isEmpty()) idle = Integer.parseInt(s.trim());
        } catch (NumberFormatException ignored) { }
        if (pk == null || ms <= 0) {
            toast(c, "Idle Kick: rule ignored (needs packages and duration extras)");
            return;
        }
        ms = Math.min(ms, MAX_MS);

        PackageManager pm = c.getPackageManager();
        List<String> pkgs = new ArrayList<>(), labels = new ArrayList<>();
        for (String raw : pk.split("[,\\s]+")) {
            String p = raw.trim();
            if (p.isEmpty() || !Util.isLockable(c, p) || pkgs.contains(p)) continue;
            try {
                ApplicationInfo ai = pm.getApplicationInfo(p, 0);
                pkgs.add(p);
                labels.add(pm.getApplicationLabel(ai).toString());
            } catch (PackageManager.NameNotFoundException ignored) { }
        }
        if (pkgs.isEmpty()) {
            Util.log("ADD_RULE rejected: no lockable installed apps in '" + pk + "'");
            toast(c, "Idle Kick: rule ignored (no lockable installed apps matched)");
            return;
        }
        Rules.Rule r = Rules.create(pkgs.toArray(new String[0]), labels.toArray(new String[0]),
                idle, ms, "Tasker");
        Rules.get(c).add(r);
        toast(c, "Idle Kick: rule started for " + r.appsText() + " (" + Rules.fmt(ms) + ")");
    }

    private static String str(Intent i, String key) {
        Bundle b = i.getExtras();
        if (b == null) return null;
        Object o = b.get(key);
        return o == null ? null : String.valueOf(o);
    }

    private static void toast(Context c, String s) {
        Toast.makeText(c, s, Toast.LENGTH_LONG).show();
    }
}
