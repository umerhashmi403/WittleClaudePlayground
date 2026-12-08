package dev.antipin.menu;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.app.admin.DevicePolicyManager;
import android.app.usage.UsageStatsManager;
import android.content.ComponentName;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.PowerManager;
import android.os.Process;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.provider.Settings;
import android.view.accessibility.AccessibilityManager;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.RandomAccessFile;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * Diagnostics: a log file in app storage, written on a background thread.
 *
 * Always recorded: guard actions, service lifecycle, crashes. With detailed
 * diagnostics on (a switch on the status screen), also: main-thread stalls with
 * stack traces, whole-process pauses, per-minute event and check statistics,
 * and a state snapshot each minute (see Watchdog).
 */
final class Diag {
    private static final long MAX_LOG = 900_000;
    private static final long KEEP_LOG = 450_000;
    private static File logFile;
    private static Handler io;
    private static volatile boolean verbose;

    /** What the guard's main thread is doing right now, for stall reports. */
    static volatile String op = "idle";
    static volatile long opSince;
    /** Package of the latest window-state event from any app: the likely foreground app. */
    static volatile String foreground = "unknown";

    private static final Map<String, int[]> events = new HashMap<>();
    private static final Map<String, long[]> checks = new HashMap<>();
    private static long maxHostDelay = -1;

    static synchronized void init(Context context) {
        if (io != null) return;
        Context app = context.getApplicationContext();
        logFile = new File(app.getFilesDir(), "diag.log");
        HandlerThread thread = new HandlerThread("guard-diag-io");
        thread.start();
        io = new Handler(thread.getLooper());
        verbose = MenuGuard.config(app).getBoolean("diagnostics", false);
        Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread1, error) -> {
            StringWriter trace = new StringWriter();
            error.printStackTrace(new PrintWriter(trace));
            appendNow(format(System.currentTimeMillis(), SystemClock.uptimeMillis(), "crash",
                    "uncaught exception on thread " + thread1.getName() + ": " + trace));
            if (previous != null) previous.uncaughtException(thread1, error);
        });
    }

    static boolean verbose() {
        return verbose;
    }

    static void setVerbose(Context context, boolean on) {
        verbose = on;
        MenuGuard.config(context).edit().putBoolean("diagnostics", on)
                .putLong("diagnosticsSince", on ? System.currentTimeMillis() : 0).apply();
        log("diag", on ? "detailed diagnostics turned on" : "detailed diagnostics turned off");
    }

    static void log(String tag, String message) {
        if (io == null) return;
        long wall = System.currentTimeMillis();
        long up = SystemClock.uptimeMillis();
        io.post(() -> append(format(wall, up, tag, message)));
    }

    static void op(String what) {
        op = what;
        opSince = SystemClock.uptimeMillis();
    }

    // ---- Statistics (detailed diagnostics only) ----

    static void event(CharSequence pkg, int type, long delay, boolean host) {
        String key = (pkg == null ? "(no package)" : pkg) + " type " + type;
        synchronized (Diag.class) {
            int[] count = events.get(key);
            if (count == null) events.put(key, new int[] {1});
            else count[0]++;
            if (host && delay > maxHostDelay) maxHostDelay = delay;
        }
    }

    static void checked(String name, long ms) {
        synchronized (Diag.class) {
            long[] stat = checks.get(name);
            if (stat == null) checks.put(name, stat = new long[3]);
            stat[0]++;
            stat[1] += ms;
            stat[2] = Math.max(stat[2], ms);
        }
        if (ms >= 150) log("slow", name + " took " + ms + " ms (foreground app: " + foreground + ")");
    }

    /** Summary of the statistics since the last call; clears them. */
    static synchronized String drainStats() {
        StringBuilder out = new StringBuilder();
        int total = 0;
        List<Map.Entry<String, int[]>> sorted = new ArrayList<>(events.entrySet());
        sorted.sort((a, b) -> b.getValue()[0] - a.getValue()[0]);
        for (Map.Entry<String, int[]> entry : sorted) total += entry.getValue()[0];
        out.append("events ").append(total);
        for (int i = 0; i < Math.min(6, sorted.size()); i++) {
            out.append(i == 0 ? " (" : ", ").append(sorted.get(i).getKey()).append(": ")
                    .append(sorted.get(i).getValue()[0]);
        }
        if (!sorted.isEmpty()) out.append(")");
        out.append("; slowest launcher/System UI event delivery ").append(maxHostDelay).append(" ms");
        for (Map.Entry<String, long[]> entry : new TreeMap<>(checks).entrySet()) {
            long[] s = entry.getValue();
            out.append("; ").append(entry.getKey()).append(" x").append(s[0]).append(" avg ")
                    .append(s[0] == 0 ? 0 : s[1] / s[0]).append(" ms max ").append(s[2]).append(" ms");
        }
        events.clear();
        checks.clear();
        maxHostDelay = -1;
        return out.toString();
    }

    // ---- State ----

    /** One line of process and power state, as Android currently reports it. */
    static String snapshot(Context context) {
        StringBuilder out = new StringBuilder();
        ActivityManager.RunningAppProcessInfo me = new ActivityManager.RunningAppProcessInfo();
        ActivityManager.getMyMemoryState(me);
        out.append("importance ").append(me.importance).append(" (lru ").append(me.lru)
                .append(", trim level ").append(me.lastTrimLevel).append(")");
        ActivityManager activity = context.getSystemService(ActivityManager.class);
        if (Build.VERSION.SDK_INT >= 28) {
            UsageStatsManager usage = context.getSystemService(UsageStatsManager.class);
            out.append(", standby bucket ").append(usage.getAppStandbyBucket())
                    .append(", background restricted ").append(activity.isBackgroundRestricted());
        }
        PowerManager power = context.getSystemService(PowerManager.class);
        out.append(", battery unrestricted ").append(power.isIgnoringBatteryOptimizations(context.getPackageName()))
                .append(", power save ").append(power.isPowerSaveMode())
                .append(", device idle ").append(power.isDeviceIdleMode())
                .append(", screen on ").append(power.isInteractive());
        if (Build.VERSION.SDK_INT >= 29) out.append(", thermal ").append(power.getCurrentThermalStatus());
        out.append(", keep-alive ").append(KeepAliveService.running)
                .append(", cpu ").append(Process.getElapsedCpuTime()).append(" ms")
                .append(", heap ").append((Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / 1024)
                .append(" kB, foreground app ").append(foreground);
        return out.toString();
    }

    // ---- Report ----

    static String report(Context context) {
        StringBuilder out = new StringBuilder(400_000);
        String fmt = "yyyy-MM-dd HH:mm:ss";
        SimpleDateFormat date = new SimpleDateFormat(fmt, Locale.US);
        out.append("== Recents Menu Guard diagnostics report ==\n")
                .append("Created ").append(date.format(new Date())).append('\n')
                .append("App ").append(BuildConfigVersion.name(context)).append('\n')
                .append("Device ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(" (").append(Build.DEVICE).append(")\n")
                .append("Android ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT)
                .append("), build ").append(Build.DISPLAY).append(", patch ")
                .append(Build.VERSION.SECURITY_PATCH).append('\n')
                .append("Since boot ").append(SystemClock.elapsedRealtime() / 1000).append(" s (awake ")
                .append(SystemClock.uptimeMillis() / 1000).append(" s), boot count ")
                .append(Settings.Global.getInt(context.getContentResolver(), Settings.Global.BOOT_COUNT, -1))
                .append('\n');

        out.append("\n== Current state ==\n");
        ComponentName guard = new ComponentName(context, MenuGuard.class);
        String enabledSetting = Settings.Secure.getString(context.getContentResolver(),
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        boolean inSettings = enabledSetting != null && (enabledSetting.contains(guard.flattenToString())
                || enabledSetting.contains(guard.flattenToShortString()));
        boolean connected = false;
        for (AccessibilityServiceInfo info : context.getSystemService(AccessibilityManager.class)
                .getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)) {
            connected |= guard.equals(ComponentName.unflattenFromString(info.getId()));
        }
        out.append("Accessibility: on in Settings ").append(inSettings).append(", connected now ")
                .append(connected).append('\n')
                .append("Device admin active ").append(context.getSystemService(DevicePolicyManager.class)
                        .isAdminActive(new ComponentName(context, AdminReceiver.class))).append('\n')
                .append("Detailed diagnostics ").append(verbose).append('\n')
                .append("This process: pid ").append(Process.myPid()).append(", started ")
                .append((SystemClock.uptimeMillis() - Process.getStartUptimeMillis()) / 1000).append(" s ago\n")
                .append("Snapshot: ").append(snapshot(context)).append('\n');

        out.append("\n== Process exits recorded by Android (newest first) ==\n");
        if (Build.VERSION.SDK_INT >= 30) {
            List<ApplicationExitInfo> exits = context.getSystemService(ActivityManager.class)
                    .getHistoricalProcessExitReasons(context.getPackageName(), 0, 30);
            if (exits.isEmpty()) out.append("(none)\n");
            ApplicationExitInfo lastAnr = null;
            for (ApplicationExitInfo exit : exits) {
                out.append(date.format(new Date(exit.getTimestamp()))).append(" pid ").append(exit.getPid())
                        .append(' ').append(exit.getProcessName()).append(": ").append(reasonName(exit.getReason()))
                        .append(", status ").append(exit.getStatus()).append(", importance ")
                        .append(exit.getImportance()).append(", pss ").append(exit.getPss()).append(" kB, rss ")
                        .append(exit.getRss()).append(" kB, description: ").append(exit.getDescription())
                        .append('\n');
                if (lastAnr == null && exit.getReason() == ApplicationExitInfo.REASON_ANR) lastAnr = exit;
            }
            if (lastAnr != null) {
                out.append("\n-- Thread dump from the most recent ANR --\n");
                try (InputStream in = lastAnr.getTraceInputStream()) {
                    if (in == null) {
                        out.append("(not available)\n");
                    } else {
                        byte[] buffer = new byte[60_000];
                        int read = 0;
                        int n;
                        while (read < buffer.length && (n = in.read(buffer, read, buffer.length - read)) > 0) {
                            read += n;
                        }
                        out.append(new String(buffer, 0, read, StandardCharsets.UTF_8)).append('\n');
                    }
                } catch (IOException e) {
                    out.append("(could not read: ").append(e).append(")\n");
                }
            }
        } else {
            out.append("(needs Android 11)\n");
        }

        out.append("\n== Status values ==\n");
        appendPrefs(out, MenuGuard.status(context));
        out.append("\n== Settings ==\n");
        appendPrefs(out, MenuGuard.config(context));

        out.append("\n== Statistics since the last minute summary ==\n").append(drainStats()).append('\n');

        out.append("\n== Log (oldest first) ==\n").append(readLog(300_000));
        return out.toString();
    }

    private static void appendPrefs(StringBuilder out, SharedPreferences prefs) {
        for (Map.Entry<String, ?> entry : new TreeMap<>(prefs.getAll()).entrySet()) {
            out.append(entry.getKey()).append(" = ").append(entry.getValue()).append('\n');
        }
    }

    static String reasonName(int reason) {
        switch (reason) {
            case 1: return "exited by itself";
            case 2: return "killed by signal";
            case 3: return "low memory";
            case 4: return "crash";
            case 5: return "native crash";
            case 6: return "ANR (not responding)";
            case 7: return "initialization failure";
            case 8: return "permission change";
            case 9: return "excessive resource use";
            case 10: return "user requested (e.g. force stop)";
            case 11: return "user stopped";
            case 12: return "dependency died";
            case 13: return "other";
            case 14: return "freezer";
            case 15: return "package state change";
            case 16: return "package updated";
            default: return "unknown (" + reason + ")";
        }
    }

    /** Saves the report to Downloads and returns its content URI, or null before Android 10. */
    static Uri saveToDownloads(Context context, String report) throws IOException {
        if (Build.VERSION.SDK_INT < 29) return null;
        String name = "RecentsMenuGuard-diagnostics-"
                + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date()) + ".txt";
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        values.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
        Uri uri = context.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
        if (uri == null) throw new IOException("Downloads refused the file");
        try (OutputStream out = context.getContentResolver().openOutputStream(uri)) {
            if (out == null) throw new IOException("Could not open the file");
            out.write(report.getBytes(StandardCharsets.UTF_8));
        }
        return uri;
    }

    // ---- Log file ----

    static long logSize() {
        return logFile == null ? 0 : logFile.length();
    }

    static void clear() {
        if (io == null) return;
        io.post(() -> {
            if (logFile.delete()) append(format(System.currentTimeMillis(), SystemClock.uptimeMillis(), "diag", "log cleared"));
        });
    }

    static String readLog(int maxBytes) {
        if (logFile == null || !logFile.exists()) return "(empty)\n";
        try (RandomAccessFile file = new RandomAccessFile(logFile, "r")) {
            long length = file.length();
            long start = Math.max(0, length - maxBytes);
            byte[] data = new byte[(int) (length - start)];
            file.seek(start);
            file.readFully(data);
            String text = new String(data, StandardCharsets.UTF_8);
            if (start > 0) text = "(earlier entries omitted)\n" + text.substring(text.indexOf('\n') + 1);
            return text;
        } catch (IOException e) {
            return "(could not read log: " + e + ")\n";
        }
    }

    private static String format(long wall, long up, String tag, String message) {
        return String.format(Locale.US, "%tF %<tT.%<tL up %d [%s] %s%n", wall, up, tag, message);
    }

    private static void append(String line) {
        appendNow(line);
        if (logFile.length() > MAX_LOG) trim();
    }

    private static synchronized void appendNow(String line) {
        if (logFile == null) return;
        try (FileOutputStream out = new FileOutputStream(logFile, true)) {
            out.write(line.getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) {
            // Diagnostics must never take the guard down.
        }
    }

    private static synchronized void trim() {
        String kept = readLog((int) KEEP_LOG);
        try (FileOutputStream out = new FileOutputStream(logFile, false)) {
            out.write(kept.getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) {
            // Keep going with the long file.
        }
    }

    private Diag() {}
}
