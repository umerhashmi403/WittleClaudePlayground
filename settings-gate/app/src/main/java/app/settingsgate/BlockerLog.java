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

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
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

    /** More starts and stops than this in one look (30 s) makes a burst: one line, not one each. */
    static final int BURST_EVENTS = 2;
    /** A burst goes on until its service is quiet for this long. */
    static final long BURST_GAP_MS = 10 * 60_000L;

    private static long lastFgsCheck;
    private static Set<String> lastRunning;   // running items last seen (null until the first look)
    /** "pkg/class" -> {burst start wall-ms, starts so far, last event wall-ms}. */
    private static final Map<String, long[]> bursts = new HashMap<>();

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

    /**
     * Replaces the line of an ongoing burst (one that starts with {@code prefix} and holds
     * {@code mark}) with {@code text} at the end. Pure, for the tests.
     */
    static List<String> putBurstLine(List<String> lines, String prefix, String mark, long at, String text,
            int max) {
        List<String> out = new ArrayList<>(lines);
        for (int i = out.size() - 1; i >= 0; i--) {
            String l = out.get(i);
            int sp = l.indexOf(' ');
            String t = sp > 0 ? l.substring(sp + 1) : l;
            if (t.startsWith(prefix) && t.contains(mark)) {
                out.remove(i);
                break;
            }
        }
        out.add(at + " " + text.replace('\n', ' '));
        while (out.size() > max) out.remove(0);
        return out;
    }

    private static synchronized void putBurst(Context c, String prefix, String mark, long at, String text) {
        SharedPreferences p = Gate.prefs(c);
        List<String> lines = putBurstLine(split(p.getString(K_LOG, "")), prefix, mark, at, text, MAX_LINES);
        p.edit().putString(K_LOG, String.join("\n", lines)).apply();
    }

    /** The burst line's words, e.g. "started 212 times since 14:41:31 (stopped now)". */
    static String burstWords(long starts, String since, boolean runningNow) {
        return "started " + starts + (starts == 1 ? " time" : " times") + " since " + since
                + (runningNow ? " (running now)" : " (stopped now)");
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
        // This look's starts and stops per service, in order: {wall-ms, 1 start / 0 stop}.
        Map<String, List<long[]>> seen = new LinkedHashMap<>();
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
                String key = pkg + "/" + cls;
                state.put(key, (start ? "start " : "stop ") + e.getTimeStamp());
                List<long[]> l = seen.get(key);
                if (l == null) seen.put(key, l = new ArrayList<>());
                l.add(new long[] {e.getTimeStamp(), start ? 1 : 0});
            }
        } catch (RuntimeException ex) {
            Log.w(Gate.TAG, "can't read usage events", ex);
            return;
        }
        if (!first) {
            // A service that starts and stops over and over (Tasker does every second or so) gets
            // one line per burst, updated in place, so it can't push everything else out of the log.
            SimpleDateFormat hms = new SimpleDateFormat("HH:mm:ss", Locale.US);
            for (Map.Entry<String, List<long[]>> en : seen.entrySet()) {
                String key = en.getKey();
                List<long[]> evs = en.getValue();
                String pkg = key.substring(0, key.indexOf('/'));
                String prefix = Limits.label(c, pkg) + ": foreground service "
                        + shortClass(key.substring(key.indexOf('/') + 1)) + " ";
                long firstAt = evs.get(0)[0];
                long lastAt = evs.get(evs.size() - 1)[0];
                boolean runningNow = evs.get(evs.size() - 1)[1] == 1;
                long starts = 0;
                for (long[] x : evs) starts += x[1];
                long[] b;
                synchronized (BlockerLog.class) {
                    b = bursts.get(key);
                    if (b != null && firstAt - b[2] >= BURST_GAP_MS) {
                        bursts.remove(key);
                        b = null;
                    }
                    if (b == null && evs.size() > BURST_EVENTS) {
                        b = new long[] {firstAt, 0, 0};
                        bursts.put(key, b);
                    }
                    if (b != null) {
                        b[1] += starts;
                        b[2] = lastAt;
                    }
                }
                if (b == null) {
                    for (long[] x : evs) add(c, x[0], prefix + (x[1] == 1 ? "started" : "stopped"));
                } else {
                    String since = hms.format(new Date(b[0]));
                    putBurst(c, prefix + "started ", " since " + since,
                            lastAt, prefix + burstWords(b[1], since, runningNow));
                }
            }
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
