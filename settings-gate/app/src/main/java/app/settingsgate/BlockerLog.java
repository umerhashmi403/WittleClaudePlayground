package app.settingsgate;

import android.Manifest;
import android.app.AppOpsManager;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What the watchdog sees of the protected apps, kept for the Blocker status screen: whether
 * their accessibility services are running, and when their foreground services start and stop
 * (read from Android's usage events, which needs usage access). Information only: the Running
 * expectation is what starts a lockdown, never a foreground service.
 */
final class BlockerLog {
    private static final String K_LOG = "blocker_log";          // "wall-ms text", newest last
    private static final String K_FGS = "fgs_state";            // "pkg/class start|stop wall-ms"
    private static final String K_FGS_QUERIED = "fgs_queried";  // end of the last query
    private static final int MAX_LINES = 300;
    private static final long FGS_EVERY_MS = 30_000;
    private static final long DAY_MS = 24 * 60 * 60_000L;

    private static long lastFgsCheck;
    private static Set<String> lastRunning;   // running items last seen (null until the first look)

    private BlockerLog() {}

    // ---- the log -----------------------------------------------------------------------------

    static void add(Context c, String text) {
        add(c, System.currentTimeMillis(), text);
    }

    static synchronized void add(Context c, long at, String text) {
        SharedPreferences p = Gate.prefs(c);
        List<String> lines = new ArrayList<>(split(p.getString(K_LOG, "")));
        lines.add(at + " " + text.replace('\n', ' '));
        while (lines.size() > MAX_LINES) lines.remove(0);
        p.edit().putString(K_LOG, String.join("\n", lines)).apply();
        Log.i(Gate.TAG, "log: " + text);
    }

    /** Newest first: {wall-ms, text}. */
    static synchronized List<String[]> entries(Context c) {
        List<String[]> out = new ArrayList<>();
        for (String l : split(Gate.prefs(c).getString(K_LOG, ""))) {
            int sp = l.indexOf(' ');
            if (sp > 0) out.add(0, new String[] {l.substring(0, sp), l.substring(sp + 1)});
        }
        return out;
    }

    // ---- accessibility services: running or not ----------------------------------------------

    /**
     * Notes when a protected app's accessibility service stops or starts running (connected to
     * Android, not just switched on). Called by the watchdog every few seconds.
     */
    static void noteRunning(Context c) {
        if (!Gate.isDeviceOwner(c) || !Gate.hasPassword(c)) return;
        List<String> prot = Gate.protectedPackages(c);
        Set<String> on = new LinkedHashSet<>(), running = new LinkedHashSet<>();
        for (ComponentName cn : Gate.enabledAccessibility(c)) {
            if (prot.contains(cn.getPackageName())) on.add(Gate.runningItem(cn));
        }
        for (ComponentName cn : Gate.boundAccessibility(c)) {
            if (prot.contains(cn.getPackageName())) running.add(Gate.runningItem(cn));
        }
        synchronized (BlockerLog.class) {
            if (lastRunning == null) {
                lastRunning = running;
                for (String r : on) {
                    if (!running.contains(r)) add(c, label(c, r) + ": accessibility service switched on but not running");
                }
                return;
            }
            for (String r : lastRunning) {
                if (!running.contains(r)) {
                    add(c, label(c, r) + (on.contains(r)
                            ? ": accessibility service stopped running (still switched on)"
                            : ": accessibility service switched off"));
                }
            }
            for (String r : running) {
                if (!lastRunning.contains(r)) add(c, label(c, r) + ": accessibility service running");
            }
            lastRunning = running;
        }
    }

    private static String label(Context c, String item) {
        return Limits.label(c, Gate.itemPackage(item));
    }

    // ---- foreground services (usage access) --------------------------------------------------

    static boolean hasUsageAccess(Context c) {
        try {
            AppOpsManager ops = c.getSystemService(AppOpsManager.class);
            int mode = ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS,
                    Process.myUid(), c.getPackageName());
            if (mode == AppOpsManager.MODE_DEFAULT) {
                return c.checkSelfPermission(Manifest.permission.PACKAGE_USAGE_STATS)
                        == PackageManager.PERMISSION_GRANTED;
            }
            return mode == AppOpsManager.MODE_ALLOWED;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Reads the protected apps' foreground-service starts and stops since the last look (every
     * 30 seconds at most). The first look only learns the current state from the last day.
     */
    static void checkForegroundServices(Context c) {
        long t = SystemClock.elapsedRealtime();
        synchronized (BlockerLog.class) {
            if (lastFgsCheck != 0 && t - lastFgsCheck < FGS_EVERY_MS) return;
            lastFgsCheck = t;
        }
        if (!Gate.isDeviceOwner(c) || !hasUsageAccess(c)) return;
        List<String> prot = Gate.protectedPackages(c);
        if (prot.isEmpty()) return;
        SharedPreferences p = Gate.prefs(c);
        long end = System.currentTimeMillis();
        boolean first = !p.contains(K_FGS_QUERIED);
        long begin = p.getLong(K_FGS_QUERIED, end - DAY_MS);
        if (begin > end || end - begin > 7 * DAY_MS) begin = end - DAY_MS;
        Map<String, String> state = fgsState(c);
        try {
            UsageStatsManager usm = c.getSystemService(UsageStatsManager.class);
            UsageEvents ev = usm.queryEvents(begin, end);
            UsageEvents.Event e = new UsageEvents.Event();
            while (ev.hasNextEvent()) {
                ev.getNextEvent(e);
                String pkg = e.getPackageName();
                int type = e.getEventType();
                if (pkg == null || !prot.contains(pkg)) continue;
                if (type != UsageEvents.Event.FOREGROUND_SERVICE_START
                        && type != UsageEvents.Event.FOREGROUND_SERVICE_STOP) continue;
                boolean start = type == UsageEvents.Event.FOREGROUND_SERVICE_START;
                String cls = e.getClassName() == null ? "?" : e.getClassName();
                state.put(pkg + "/" + cls, (start ? "start " : "stop ") + e.getTimeStamp());
                if (!first) {
                    add(c, e.getTimeStamp(), Limits.label(c, pkg) + ": foreground service "
                            + shortClass(cls) + (start ? " started" : " stopped"));
                }
            }
        } catch (RuntimeException ex) {
            Log.w(Gate.TAG, "can't read usage events", ex);
            return;
        }
        synchronized (BlockerLog.class) {
            List<String> out = new ArrayList<>();
            for (Map.Entry<String, String> en : state.entrySet()) out.add(en.getKey() + " " + en.getValue());
            p.edit().putString(K_FGS, String.join("\n", out)).putLong(K_FGS_QUERIED, end).apply();
        }
        if (first) add(c, "Started reading foreground services (usage access granted)");
    }

    /** "pkg/class" -> "start|stop wall-ms". */
    static synchronized Map<String, String> fgsState(Context c) {
        Map<String, String> out = new LinkedHashMap<>();
        for (String l : split(Gate.prefs(c).getString(K_FGS, ""))) {
            int sp = l.indexOf(' ');
            if (sp > 0) out.put(l.substring(0, sp), l.substring(sp + 1));
        }
        return out;
    }

    static String shortClass(String cls) {
        int dot = cls.lastIndexOf('.');
        return dot >= 0 ? cls.substring(dot + 1) : cls;
    }

    private static List<String> split(String s) {
        List<String> out = new ArrayList<>();
        if (s == null || s.isEmpty()) return out;
        for (String l : s.split("\n")) if (!l.isEmpty()) out.add(l);
        return out;
    }
}
