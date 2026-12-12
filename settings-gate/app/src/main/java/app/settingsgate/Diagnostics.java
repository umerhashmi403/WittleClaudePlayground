package app.settingsgate;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.AppOpsManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.admin.DevicePolicyManager;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ProviderInfo;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.os.SystemClock;
import android.os.UserManager;
import android.provider.MediaStore;
import android.provider.Settings;
import android.util.Log;
import android.view.accessibility.AccessibilityManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Diagnostics for testing on a real phone (2.9). Keeps Settings Gate's own log across the day
 * (Android's log buffer is small and is lost on every restart), notes a state snapshot every
 * 10 minutes, can capture the layout of whatever is on screen, and writes one report to
 * Downloads: device and build, policy, accessibility, every protected app in detail, usage
 * events, Samsung's Device care, limits, the logs and the screen captures. No password, hash or
 * salt is ever included.
 */
final class Diagnostics {
    private static final String LOG_FILE = "diag-log.txt";
    private static final String SCREENS_FILE = "diag-screens.txt";
    private static final long MAX_FILE = 2_000_000;
    private static final long CAPTURE_EVERY_MS = 5 * 60_000L;
    private static final long SNAPSHOT_EVERY_MS = 10 * 60_000L;
    private static final String K_LAST_LOGCAT = "diag_logcat_since";
    static final String K_MODE = "diag_mode";
    private static final String CHANNEL = "diag";
    private static final int NOTIFY_ID = 7;
    static final String ACTION_CAPTURE = "app.settingsgate.CAPTURE_SCREEN";

    private static long lastCapture, lastSnapshot;
    /** Its own thread: reading the log can take seconds and must never hold up the watchdog. */
    private static final java.util.concurrent.ExecutorService bg =
            java.util.concurrent.Executors.newSingleThreadExecutor();
    private static boolean busy;

    private Diagnostics() {}

    // ---- kept logs ---------------------------------------------------------------------------

    /**
     * Called by the watchdog every few seconds; does its work every 5 and 10 minutes (the first
     * time 5 minutes after the app starts, so never during a restart), on its own thread.
     */
    static void tick(Context c) {
        long now = SystemClock.elapsedRealtime();
        boolean logcat, snap;
        synchronized (Diagnostics.class) {
            if (lastCapture == 0) {
                lastCapture = now;
                lastSnapshot = now;
                return;
            }
            if (busy) return;
            logcat = now - lastCapture >= CAPTURE_EVERY_MS;
            snap = now - lastSnapshot >= SNAPSHOT_EVERY_MS;
            if (!logcat && !snap) return;
            if (logcat) lastCapture = now;
            if (snap) lastSnapshot = now;
            busy = true;
        }
        bg.execute(() -> {
            try {
                if (snap) Log.i(Gate.TAG, "snapshot: " + snapshot(c));
                if (logcat) keepLogcat(c);
            } finally {
                synchronized (Diagnostics.class) {
                    busy = false;
                }
            }
        });
    }

    /** One line: what's locked, what's missing, which protected services are running. */
    static String snapshot(Context c) {
        StringBuilder sb = new StringBuilder();
        try {
            sb.append("settings=").append(Gate.isUnlocked(c, Gate.Scope.SETTINGS) ? "unlocked" : "locked")
                    .append(" apps=").append(Gate.isUnlocked(c, Gate.Scope.APPS) ? "unlocked" : "locked")
                    .append(" lockdown=").append(Gate.inLockdown(c))
                    .append(" restore=").append(Gate.restoreSessionActive(c))
                    .append(" unmet=").append(Gate.unmetExpectations(c))
                    .append(" a11y-on=").append(Gate.enabledAccessibility(c).size())
                    .append(" a11y-running=").append(Gate.boundAccessibility(c));
        } catch (RuntimeException e) {
            sb.append(" (").append(e).append(')');
        }
        return sb.toString();
    }

    /** Appends Settings Gate's own log lines since the last look to a file that survives restarts. */
    static synchronized void keepLogcat(Context c) {
        String since = Gate.prefs(c).getString(K_LAST_LOGCAT, null);
        String nowStamp = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(new Date());
        List<String> cmd = new ArrayList<>();
        cmd.add("logcat");
        cmd.add("-d");
        cmd.add("-v");
        cmd.add("threadtime");
        if (since != null) {
            cmd.add("-T");
            cmd.add(since);
        } else {
            cmd.add("-t");
            cmd.add("3000");
        }
        String out = run(cmd, 400_000);
        if (!out.isEmpty()) append(c, LOG_FILE, "=== logcat " + (since == null ? "(start)" : "since " + since) + " ===\n" + out);
        Gate.prefs(c).edit().putString(K_LAST_LOGCAT, nowStamp).apply();
    }

    private static void append(Context c, String name, String text) {
        File f = new File(c.getNoBackupFilesDir(), name);
        if (f.length() > MAX_FILE) {
            File old = new File(c.getNoBackupFilesDir(), name + ".1");
            //noinspection ResultOfMethodCallIgnored
            old.delete();
            //noinspection ResultOfMethodCallIgnored
            f.renameTo(old);
        }
        try (FileOutputStream o = new FileOutputStream(f, true)) {
            o.write(text.getBytes(StandardCharsets.UTF_8));
            if (!text.endsWith("\n")) o.write('\n');
        } catch (IOException e) {
            Log.w(Gate.TAG, "can't write " + name, e);
        }
    }

    private static String readFile(Context c, String name) {
        StringBuilder sb = new StringBuilder();
        for (String n : new String[] {name + ".1", name}) {
            File f = new File(c.getNoBackupFilesDir(), n);
            if (!f.exists()) continue;
            try (BufferedReader r = new BufferedReader(new FileReader(f))) {
                String l;
                while ((l = r.readLine()) != null) sb.append(l).append('\n');
            } catch (IOException e) {
                sb.append("(can't read ").append(n).append(": ").append(e).append(")\n");
            }
        }
        return sb.length() == 0 ? "(nothing yet)\n" : sb.toString();
    }

    private static String run(List<String> cmd, int maxChars) {
        StringBuilder sb = new StringBuilder();
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String l;
                while ((l = r.readLine()) != null) {
                    if (sb.length() < maxChars) sb.append(l).append('\n');
                }
            }
            p.waitFor();
        } catch (IOException | InterruptedException e) {
            sb.append("(").append(e).append(")\n");
        }
        return sb.toString();
    }

    private static String prop(String key) {
        List<String> cmd = new ArrayList<>();
        cmd.add("getprop");
        cmd.add(key);
        return run(cmd, 200).trim();
    }

    // ---- screen captures (diagnostics mode) --------------------------------------------------

    static boolean modeOn(Context c) {
        return Gate.prefs(c).getBoolean(K_MODE, false);
    }

    /** Diagnostics mode shows a notification whose button captures the screen's layout. */
    /** One usage event, for the report. */
    static final class Ev {
        final long t;
        final String pkg;
        final int type;
        final String cls;
        final int bucket;

        Ev(long t, String pkg, int type, String cls, int bucket) {
            this.t = t;
            this.pkg = pkg;
            this.type = type;
            this.cls = cls;
            this.bucket = bucket;
        }
    }

    /** More foreground-service starts and stops than this in the window: summed up, not listed. */
    static final int BUSY_FGS = 100;

    /**
     * The report's usage-event lines. A service that starts and stops its foreground service
     * over and over (Tasker does every second or so) gets one summary line, so it can't push the
     * other events out of the last {@code max}.
     */
    static List<String> usageLines(List<Ev> evs, SimpleDateFormat fmt, int max) {
        Map<String, int[]> fgs = new LinkedHashMap<>();
        for (Ev e : evs) {
            if (e.type != 19 && e.type != 20) continue;
            String k = e.pkg + " " + e.cls;
            int[] n = fgs.get(k);
            if (n == null) fgs.put(k, n = new int[1]);
            n[0]++;
        }
        Set<String> busy = new LinkedHashSet<>();
        for (Map.Entry<String, int[]> en : fgs.entrySet()) if (en.getValue()[0] > BUSY_FGS) busy.add(en.getKey());
        List<String> out = new ArrayList<>();
        List<String> rest = new ArrayList<>();
        Map<String, Ev> lastOf = new LinkedHashMap<>();
        for (Ev e : evs) {
            if ((e.type == 19 || e.type == 20) && busy.contains(e.pkg + " " + e.cls)) {
                lastOf.put(e.pkg + " " + e.cls, e);
                continue;
            }
            String s = fmt.format(new Date(e.t)) + " " + e.pkg + " type=" + e.type;
            if (e.type == 11) s += " standby-bucket=" + e.bucket;
            if (e.cls != null) s += " " + e.cls;
            rest.add(s);
        }
        out.add(evs.size() + " events");
        for (String k : busy) {
            Ev last = lastOf.get(k);
            out.add("  busy foreground service " + k + ": " + fgs.get(k)[0] + " starts and stops, last "
                    + (last.type == 19 ? "start" : "stop") + " at " + fmt.format(new Date(last.t))
                    + " (left out below)");
        }
        int from = Math.max(0, rest.size() - max);
        out.add(from > 0 ? "last " + max + " of the other " + rest.size() + ":" : rest.size() + " listed:");
        out.addAll(rest.subList(from, rest.size()));
        return out;
    }

    static void setMode(Context c, boolean on) {
        Gate.prefs(c).edit().putBoolean(K_MODE, on).apply();
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (nm == null) return;
        if (!on) {
            nm.cancel(NOTIFY_ID);
            return;
        }
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Diagnostics",
                NotificationManager.IMPORTANCE_LOW));
        PendingIntent capture = PendingIntent.getBroadcast(c, 7,
                new Intent(c, DiagReceiver.class).setAction(ACTION_CAPTURE),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent open = PendingIntent.getActivity(c, 8, new Intent(c, StatusActivity.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification n = new Notification.Builder(c, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_lock)
                .setContentTitle("Settings Gate diagnostics on")
                .setContentText("Open a screen, pull this down and tap Capture screen.")
                .setOngoing(true)
                .setContentIntent(open)
                .addAction(new Notification.Action.Builder(null, "Capture screen", capture).build())
                .build();
        try {
            nm.notify(NOTIFY_ID, n);
        } catch (SecurityException ignored) {
        }
    }

    /** Called by the watchdog: every window on screen with its views (text, ids, bounds). */
    static void captureWindows(Context c, List<AccessibilityWindowInfo> windows, String why) {
        StringBuilder sb = new StringBuilder();
        sb.append("=== screen ").append(new SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(new Date()))
                .append(" (").append(why).append(") ===\n");
        int[] budget = {4000};
        for (AccessibilityWindowInfo w : windows) {
            Rect b = new Rect();
            w.getBoundsInScreen(b);
            sb.append("window type=").append(w.getType()).append(" layer=").append(w.getLayer())
                    .append(" title=").append(w.getTitle()).append(" active=").append(w.isActive())
                    .append(" bounds=").append(b.toShortString()).append('\n');
            AccessibilityNodeInfo root = w.getRoot();
            if (root != null) dumpNode(sb, root, 1, budget);
        }
        append(c, SCREENS_FILE, sb.toString());
        Log.i(Gate.TAG, "captured the screen (" + windows.size() + " windows)");
    }

    private static void dumpNode(StringBuilder sb, AccessibilityNodeInfo n, int depth, int[] budget) {
        if (budget[0]-- <= 0 || depth > 40) return;
        Rect b = new Rect();
        n.getBoundsInScreen(b);
        for (int i = 0; i < depth; i++) sb.append("  ");
        sb.append(n.getClassName());
        if (n.getViewIdResourceName() != null) sb.append(" id=").append(n.getViewIdResourceName());
        if (n.getText() != null) sb.append(" text=\"").append(n.getText()).append('"');
        if (n.getContentDescription() != null) sb.append(" desc=\"").append(n.getContentDescription()).append('"');
        if (n.isClickable()) sb.append(" clickable");
        if (n.isCheckable()) sb.append(n.isChecked() ? " checked" : " unchecked");
        if (n.isScrollable()) sb.append(" scrollable");
        if (!n.isEnabled()) sb.append(" disabled");
        sb.append(' ').append(b.toShortString());
        if (n.getPackageName() != null && depth == 1) sb.append(" pkg=").append(n.getPackageName());
        sb.append('\n');
        for (int i = 0; i < n.getChildCount(); i++) {
            AccessibilityNodeInfo ch = n.getChild(i);
            if (ch != null) dumpNode(sb, ch, depth + 1, budget);
        }
    }

    // ---- the report --------------------------------------------------------------------------

    /** Writes the report to Downloads and returns its address (null if it couldn't). */
    static Uri save(Context c) {
        keepLogcat(c);
        String text = report(c);
        String name = "SettingsGate-diagnostics-"
                + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date()) + ".txt";
        ContentValues v = new ContentValues();
        v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        v.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
        v.put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/");
        ContentResolver cr = c.getContentResolver();
        try {
            Uri uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            if (uri == null) return null;
            try (OutputStream o = cr.openOutputStream(uri)) {
                if (o == null) return null;
                o.write(text.getBytes(StandardCharsets.UTF_8));
            }
            Log.i(Gate.TAG, "diagnostics saved: Download/" + name + " (" + text.length() + " chars)");
            return uri;
        } catch (IOException | RuntimeException e) {
            Log.w(Gate.TAG, "can't save diagnostics", e);
            return null;
        }
    }

    static String report(Context c) {
        StringBuilder sb = new StringBuilder();
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US);
        section(sb, "Settings Gate diagnostics");
        line(sb, "time", f.format(new Date()));
        try {
            PackageInfo me = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            line(sb, "version", me.versionName + " (" + me.getLongVersionCode() + ")");
        } catch (PackageManager.NameNotFoundException ignored) {
        }
        line(sb, "uptime", SystemClock.elapsedRealtime() / 1000 + " s");

        section(sb, "Device");
        line(sb, "model", Build.MANUFACTURER + " " + Build.MODEL + " (" + Build.DEVICE + ", " + Build.PRODUCT + ")");
        line(sb, "android", Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + "), patch " + Build.VERSION.SECURITY_PATCH);
        line(sb, "build", Build.DISPLAY + " / " + Build.FINGERPRINT);
        for (String p : new String[] {"ro.build.version.oneui", "ro.build.version.sem", "ro.build.version.sep",
                "ro.build.PDA", "ro.config.knox", "ro.boot.warranty_bit", "ro.product.first_api_level",
                "ro.csc.sales_code", "persist.sys.locale", "ro.build.characteristics"}) {
            line(sb, p, prop(p));
        }

        section(sb, "Settings Gate state");
        safe(sb, () -> {
            line(sb, "device owner", String.valueOf(Gate.isDeviceOwner(c)));
            line(sb, "password set", String.valueOf(Gate.hasPassword(c)));
            line(sb, "secure-settings permission", String.valueOf(Gate.canWriteSecureSettings(c)));
            line(sb, "usage access", String.valueOf(BlockerLog.hasUsageAccess(c)));
            line(sb, "battery exempt (Settings Gate)", String.valueOf(Gate.batteryExempt(c, c.getPackageName())));
            line(sb, "pinning enabled", String.valueOf(Gate.isPinningEnabled(c)));
            for (Gate.Scope s : Gate.Scope.values()) {
                line(sb, s + " unlocked", Gate.isUnlocked(c, s) ? "until " + f.format(new Date(Gate.unlockedUntilWall(c, s))) : "no");
            }
            line(sb, "lockdown", Gate.inLockdown(c) ? "since " + f.format(new Date(Gate.lockdownSince(c))) + ": " + Gate.lockdownItems(c) : "no");
            line(sb, "restore session", String.valueOf(Gate.restoreSessionActive(c)));
            line(sb, "last pinning", String.valueOf(Gate.lastPinEvent(c)));
            line(sb, "last admin off", String.valueOf(Gate.lastAdminOffEvent(c)));
            line(sb, "failed password attempts", String.valueOf(Gate.failedAttempts(c)));
            for (String o : new String[] {Gate.OPT_GUARD, Gate.OPT_PIN_REBOOT, Gate.OPT_PERMIT_A11Y,
                    Gate.OPT_LOCKDOWN, Gate.OPT_ADMIN_TRIP}) {
                line(sb, "option " + o, String.valueOf(Gate.isOptOn(c, o)));
            }
            List<String> rules = new ArrayList<>();
            for (String[] set : new String[][] {Gate.HARDENING, Gate.APP_RULES, Gate.SETTINGS_RULES}) {
                for (String r : set) rules.add(r + "=" + (Gate.isRuleOn(c, r) ? "on" : "OFF"));
            }
            line(sb, "rules (switches)", String.join(", ", rules));
            line(sb, "paused list", String.valueOf(Gate.guardedPackages(c)));
            line(sb, "pause refused", String.valueOf(Gate.suspensionRefused(c)));
            line(sb, "unmet expectations", String.valueOf(Gate.unmetExpectations(c)));
            line(sb, "expected", String.valueOf(Gate.expected(c)));
        });

        section(sb, "Android policy now");
        safe(sb, () -> {
            UserManager um = c.getSystemService(UserManager.class);
            Bundle r = um.getUserRestrictions();
            List<String> on = new ArrayList<>();
            for (String k : r.keySet()) if (r.getBoolean(k)) on.add(k);
            line(sb, "user restrictions in effect", String.join(", ", on));
            DevicePolicyManager dpm = Gate.dpm(c);
            ComponentName a = Gate.admin(c);
            if (Gate.isDeviceOwner(c)) {
                line(sb, "permitted accessibility", String.valueOf(dpm.getPermittedAccessibilityServices(a)));
                line(sb, "lock task packages", java.util.Arrays.toString(dpm.getLockTaskPackages(a)));
                line(sb, "lock task features", String.valueOf(dpm.getLockTaskFeatures(a)));
                if (Build.VERSION.SDK_INT >= 30) {
                    line(sb, "user-control-disabled", String.valueOf(dpm.getUserControlDisabledPackages(a)));
                }
                List<String> blocked = new ArrayList<>();
                for (String p : Gate.protectedPackages(c)) blocked.add(p + "=" + dpm.isUninstallBlocked(a, p));
                line(sb, "uninstall blocked", String.join(", ", blocked));
            }
            List<String> admins = new ArrayList<>();
            List<ComponentName> act = dpm.getActiveAdmins();
            if (act != null) for (ComponentName cn : act) admins.add(cn.flattenToShortString());
            line(sb, "active device admins", String.join(", ", admins));
        });

        section(sb, "Accessibility");
        safe(sb, () -> {
            ContentResolver cr = c.getContentResolver();
            line(sb, "enabled setting", String.valueOf(Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)));
            line(sb, "master value", String.valueOf(Settings.Secure.getInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, -1)));
            AccessibilityManager am = c.getSystemService(AccessibilityManager.class);
            List<String> running = new ArrayList<>();
            for (AccessibilityServiceInfo i : am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)) {
                running.add(i.getId());
            }
            line(sb, "connected (running)", String.join(", ", running));
            List<String> installed = new ArrayList<>();
            for (AccessibilityServiceInfo i : am.getInstalledAccessibilityServiceList()) installed.add(i.getId());
            line(sb, "installed services", String.join(", ", installed));
            line(sb, "notification listeners", String.valueOf(Settings.Secure.getString(cr, "enabled_notification_listeners")));
        });

        section(sb, "Protected apps");
        safe(sb, () -> {
            PackageManager pm = c.getPackageManager();
            AppOpsManager ops = c.getSystemService(AppOpsManager.class);
            PowerManager power = c.getSystemService(PowerManager.class);
            Set<String> cur = Gate.currentWatch(c);
            Map<String, String> fgs = BlockerLog.fgsState(c);
            for (String p : Gate.protectedPackages(c)) {
                sb.append("\n").append(p).append('\n');
                try {
                    PackageInfo pi = pm.getPackageInfo(p, PackageManager.GET_PERMISSIONS);
                    ApplicationInfo ai = pi.applicationInfo;
                    line(sb, "  version", pi.versionName + " (" + pi.getLongVersionCode() + "), target " + ai.targetSdkVersion);
                    line(sb, "  installer", installer(pm, p));
                    line(sb, "  enabled / stopped / suspended", ai.enabled + " / "
                            + ((ai.flags & ApplicationInfo.FLAG_STOPPED) != 0) + " / " + pm.isPackageSuspended(p));
                    line(sb, "  battery optimisation ignored", String.valueOf(power.isIgnoringBatteryOptimizations(p)));
                    List<String> modes = new ArrayList<>();
                    for (String op : new String[] {AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW, AppOpsManager.OPSTR_GET_USAGE_STATS,
                            "android:run_any_in_background", "android:run_in_background", Gate.OP_AUTO_REVOKE,
                            Gate.OP_EXACT_ALARM, Gate.OP_WRITE_SETTINGS, "android:request_install_packages"}) {
                        try {
                            modes.add(op.replace("android:", "") + "=" + mode(ops.unsafeCheckOpNoThrow(op, ai.uid, p)));
                        } catch (RuntimeException e) {
                            modes.add(op + "=?");
                        }
                    }
                    line(sb, "  app ops", String.join(", ", modes));
                } catch (PackageManager.NameNotFoundException e) {
                    line(sb, "  installed", "NO");
                    continue;
                }
                for (String cand : Gate.candidates(c, p)) {
                    boolean exp = Gate.expected(c).contains(cand);
                    sb.append("  ").append(cur.contains(cand) ? "[on ] " : "[OFF] ").append(exp ? "(expected) " : "")
                            .append(cand).append('\n');
                }
                for (Map.Entry<String, String> e : fgs.entrySet()) {
                    if (e.getKey().startsWith(p + "/")) line(sb, "  foreground service " + e.getKey(), e.getValue());
                }
            }
        });

        section(sb, "Usage events of protected apps (last 24 h, newest last)");
        safe(sb, () -> {
            if (!BlockerLog.hasUsageAccess(c)) {
                sb.append("no usage access\n");
                return;
            }
            List<String> prot = Gate.protectedPackages(c);
            UsageStatsManager usm = c.getSystemService(UsageStatsManager.class);
            long end = System.currentTimeMillis();
            UsageEvents ev = usm.queryEvents(end - 24 * 3600_000L, end);
            UsageEvents.Event e = new UsageEvents.Event();
            List<Ev> evs = new ArrayList<>();
            while (ev.hasNextEvent()) {
                ev.getNextEvent(e);
                if (e.getPackageName() == null || !prot.contains(e.getPackageName())) continue;
                evs.add(new Ev(e.getTimeStamp(), e.getPackageName(), e.getEventType(), e.getClassName(),
                        e.getEventType() == 11 ? e.getAppStandbyBucket() : 0));
            }
            for (String s : usageLines(evs, new SimpleDateFormat("MM-dd HH:mm:ss", Locale.US), 600)) {
                sb.append(s).append('\n');
            }
            sb.append("(types: 1 resumed, 2 paused, 5 config, 7 user interaction, 10 notification seen, 11 standby bucket"
                    + " changed, 12 notification interruption, 15/16 screen on/off, 19/20 foreground service start/stop,"
                    + " 23 activity stopped, 24 activity destroyed)\n");
        });

        section(sb, "Samsung Device care (com.samsung.android.lool)");
        safe(sb, () -> probePackage(sb, c, "com.samsung.android.lool"));
        section(sb, "Digital Wellbeing (com.samsung.android.forest)");
        safe(sb, () -> probePackage(sb, c, "com.samsung.android.forest"));

        section(sb, "Blocked sites");
        safe(sb, () -> {
            line(sb, "sites", String.join(", ", Sites.sites(c)));
            line(sb, "Chrome installed", String.valueOf(Gate.isInstalled(c, Sites.CHROME)));
            line(sb, "Chrome's managed list now", Sites.chromeListNow(c));
            line(sb, "paused browsers", String.join(", ", Sites.pausedBrowsers(c)));
            line(sb, "browsers found (besides Chrome)", String.join(", ", Sites.otherBrowsers(c)));
            line(sb, "site filter (other apps)", SiteVpn.state(c));
            line(sb, "app updates while installs are locked", String.valueOf(Gate.isOptOn(c, Gate.OPT_UPDATES)));
            line(sb, "new apps hidden until installs unlock", String.join(", ", Installs.held(c)));
        });

        section(sb, "Daily limits");
        safe(sb, () -> {
            line(sb, "limits", String.valueOf(Limits.limits(c)));
            line(sb, "used today (ms)", String.valueOf(Limits.usageToday(c)));
            line(sb, "out of time", String.valueOf(Limits.computeBlocked(c)));
        });

        section(sb, "Blocker status log (newest first)");
        SimpleDateFormat t = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.US);
        for (String[] e : BlockerLog.entries(c)) {
            sb.append(t.format(new Date(Long.parseLong(e[0])))).append("  ").append(e[1]).append('\n');
        }
        section(sb, "Screen captures");
        sb.append(readFile(c, SCREENS_FILE));
        section(sb, "Settings Gate's kept log");
        sb.append(readFile(c, LOG_FILE));
        return sb.toString();
    }

    private static void probePackage(StringBuilder sb, Context c, String pkg) {
        PackageManager pm = c.getPackageManager();
        try {
            PackageInfo pi = pm.getPackageInfo(pkg, PackageManager.GET_ACTIVITIES | PackageManager.GET_PROVIDERS
                    | PackageManager.MATCH_DISABLED_COMPONENTS);
            line(sb, "version", pi.versionName + " (" + pi.getLongVersionCode() + ")");
            line(sb, "enabled / suspended", pi.applicationInfo.enabled + " / " + pm.isPackageSuspended(pkg));
            if (pi.activities != null) {
                sb.append("activities (exported marked *):\n");
                for (ActivityInfo a : pi.activities) {
                    sb.append("  ").append(a.exported ? "* " : "  ").append(a.name)
                            .append(a.permission != null ? "  perm=" + a.permission : "").append('\n');
                }
            }
            if (pi.providers != null) {
                sb.append("providers:\n");
                for (ProviderInfo p : pi.providers) {
                    sb.append("  ").append(p.authority).append(p.exported ? " exported" : "")
                            .append(" read=").append(p.readPermission).append('\n');
                }
            }
        } catch (PackageManager.NameNotFoundException e) {
            sb.append("not installed\n");
        }
    }

    private static String installer(PackageManager pm, String p) {
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                return String.valueOf(pm.getInstallSourceInfo(p).getInstallingPackageName());
            }
        } catch (PackageManager.NameNotFoundException | RuntimeException ignored) {
        }
        return "?";
    }

    private static String mode(int m) {
        switch (m) {
            case AppOpsManager.MODE_ALLOWED: return "allow";
            case AppOpsManager.MODE_IGNORED: return "ignore";
            case AppOpsManager.MODE_ERRORED: return "deny";
            case AppOpsManager.MODE_DEFAULT: return "default";
            case AppOpsManager.MODE_FOREGROUND: return "foreground";
            default: return String.valueOf(m);
        }
    }

    private static void section(StringBuilder sb, String title) {
        sb.append("\n==== ").append(title).append(" ====\n");
    }

    private static void line(StringBuilder sb, String k, String v) {
        sb.append(k).append(": ").append(v).append('\n');
    }

    private static void safe(StringBuilder sb, Runnable r) {
        try {
            r.run();
        } catch (RuntimeException e) {
            sb.append("(failed: ").append(e).append(")\n");
        }
    }
}
