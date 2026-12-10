package app.settingsgate;

import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.SystemClock;
import android.telecom.TelecomManager;
import android.util.Log;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Daily time limits for apps that aren't protected, in the spirit of Family Link's app limits.
 *
 * Time counts while an app has a window on screen (split screen, pop-up view and
 * picture-in-picture included) and the phone is unlocked. The watchdog samples the screen every few
 * seconds. When an app's time is up, Settings Gate pauses it until midnight, or until its limit
 * is raised with the password. Apps Android won't pause are closed by the watchdog instead.
 *
 * Anyone can make limits stricter (add a limit, or lower one). Raising or removing a limit needs
 * the password.
 */
final class Limits {
    static final String K_LIMITS = "limits";                 // "package minutes" lines
    static final String K_SUSPENDED = "limit_suspended";     // apps paused for their limit
    private static final String K_DAY = "usage_day";         // yyyy-MM-dd the usage counts toward
    private static final String K_USAGE = "usage";           // "package millis" lines
    private static final String K_WARNED = "limit_warned";   // apps warned about today

    static final int MAX_MINUTES = 24 * 60;
    static final long WARN_MS = 5 * 60_000L;
    /** Longest gap credited between two samples (the watchdog may not have been running). */
    private static final long MAX_STEP_MS = 5_000;
    private static final long SAVE_EVERY_MS = 20_000;

    private static Map<String, Long> usage;
    private static String day;
    private static long lastSample;
    private static long lastSave;
    private static volatile Set<String> blockedNow = Collections.emptySet();
    /** Apps Android refused to pause since the app started; the watchdog closes those instead. */
    private static final Set<String> refused = new java.util.HashSet<>();
    private static long lastVerified;
    private static final long VERIFY_EVERY_MS = 60_000;

    private Limits() {}

    // ---- limits ------------------------------------------------------------------------------

    static Map<String, Integer> parseLimits(String text) {
        Map<String, Integer> out = new LinkedHashMap<>();
        if (text == null) return out;
        for (String line : text.split("\n")) {
            String[] parts = line.trim().split("\\s+");
            if (parts.length != 2 || parts[0].isEmpty()) continue;
            try {
                int m = Integer.parseInt(parts[1]);
                if (m >= 0 && m <= MAX_MINUTES) out.put(parts[0], m);
            } catch (NumberFormatException ignored) {
            }
        }
        return out;
    }

    static String formatLimits(Map<String, Integer> limits) {
        StringBuilder b = new StringBuilder();
        for (Map.Entry<String, Integer> e : limits.entrySet()) {
            if (b.length() > 0) b.append('\n');
            b.append(e.getKey()).append(' ').append(e.getValue());
        }
        return b.toString();
    }

    /** The apps whose limit a change would raise or remove: those need the password. */
    static List<String> loosened(Map<String, Integer> before, Map<String, Integer> after) {
        List<String> out = new ArrayList<>();
        for (Map.Entry<String, Integer> e : before.entrySet()) {
            Integer now = after.get(e.getKey());
            if (now == null || now > e.getValue()) out.add(e.getKey());
        }
        return out;
    }

    static synchronized Map<String, Integer> limits(Context c) {
        return parseLimits(Gate.prefs(c).getString(K_LIMITS, ""));
    }

    /**
     * Saves the limits. Without the password, any change that raises or removes a limit is
     * refused and that app keeps its old limit; the refused packages are returned.
     */
    static List<String> setLimits(Context c, Map<String, Integer> wanted, boolean withPassword) {
        List<String> refused;
        synchronized (Limits.class) {
            Map<String, Integer> before = limits(c);
            refused = withPassword ? new ArrayList<>() : loosened(before, wanted);
            Map<String, Integer> result = new LinkedHashMap<>();
            for (Map.Entry<String, Integer> e : wanted.entrySet()) {
                int m = Math.max(0, Math.min(MAX_MINUTES, e.getValue()));
                result.put(e.getKey(), m);
            }
            for (String p : refused) result.put(p, before.get(p));
            Gate.prefs(c).edit().putString(K_LIMITS, formatLimits(result)).commit();
            Log.i(Gate.TAG, "daily limits saved" + (withPassword ? " with the password" : "")
                    + (refused.isEmpty() ? "" : "; refused without the password: " + refused));
        }
        enforce(c);
        return refused;
    }

    /** Apps that can't have a limit: Settings Gate, protected apps, the paused list, home and phone. */
    static Set<String> notLimitable(Context c) {
        Set<String> out = new LinkedHashSet<>();
        out.add(c.getPackageName());
        out.addAll(Gate.protectedPackages(c));
        out.addAll(Gate.guardedPackages(c));
        try {
            ResolveInfo home = c.getPackageManager().resolveActivity(
                    new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
                    PackageManager.MATCH_DEFAULT_ONLY);
            if (home != null && home.activityInfo != null) out.add(home.activityInfo.packageName);
        } catch (RuntimeException ignored) {
        }
        try {
            TelecomManager tm = c.getSystemService(TelecomManager.class);
            String dialer = tm == null ? null : tm.getDefaultDialerPackage();
            if (dialer != null) out.add(dialer);
        } catch (RuntimeException ignored) {
        }
        return out;
    }

    /** Apps with a launcher icon that can have a limit. */
    static List<String> limitableApps(Context c) {
        Set<String> skip = notLimitable(c);
        Set<String> out = new LinkedHashSet<>();
        for (ResolveInfo ri : c.getPackageManager().queryIntentActivities(
                new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER),
                PackageManager.MATCH_ALL)) {
            String p = ri.activityInfo.packageName;
            if (!skip.contains(p)) out.add(p);
        }
        return new ArrayList<>(out);
    }

    // ---- usage -------------------------------------------------------------------------------

    /**
     * The day usage counts toward. It never goes back: moving the clock or time zone backward
     * keeps counting toward the day already started instead of opening a fresh one.
     */
    static String countingDay(String stored, String today) {
        return stored == null || today.compareTo(stored) > 0 ? today : stored;
    }

    private static Map<String, Long> parseUsage(String text) {
        Map<String, Long> out = new LinkedHashMap<>();
        for (String line : text.split("\n")) {
            String[] parts = line.trim().split("\\s+");
            if (parts.length != 2) continue;
            try {
                out.put(parts[0], Long.parseLong(parts[1]));
            } catch (NumberFormatException ignored) {
            }
        }
        return out;
    }

    private static void load(Context c) {
        if (usage != null) return;
        SharedPreferences p = Gate.prefs(c);
        day = p.getString(K_DAY, null);
        usage = parseUsage(p.getString(K_USAGE, ""));
    }

    private static void rollDay(Context c) {
        String d = countingDay(day, LocalDate.now().toString());
        if (d.equals(day)) return;
        day = d;
        usage.clear();
        Gate.prefs(c).edit().putString(K_DAY, d).putString(K_USAGE, "").remove(K_WARNED).commit();
        Log.i(Gate.TAG, "daily limits: new day " + d);
    }

    private static void save(Context c) {
        save(c, false);
    }

    /** Writes today's usage. Usage is otherwise written every 20 seconds, so a restart can lose that much. */
    private static void save(Context c, boolean now) {
        StringBuilder b = new StringBuilder();
        for (Map.Entry<String, Long> e : usage.entrySet()) {
            if (b.length() > 0) b.append('\n');
            b.append(e.getKey()).append(' ').append(e.getValue());
        }
        SharedPreferences.Editor ed = Gate.prefs(c).edit().putString(K_DAY, day).putString(K_USAGE, b.toString());
        if (now) ed.commit(); else ed.apply();
        lastSave = SystemClock.elapsedRealtime();
    }

    /**
     * Called by the watchdog every few seconds with the apps that have a window on screen. Credits
     * the time since the last sample to each of them, then pauses any app whose time is up.
     */
    static void sample(Context c, Collection<String> onScreenApps, boolean screenOn) {
        synchronized (Limits.class) {
            load(c);
            rollDay(c);
            long now = SystemClock.elapsedRealtime();
            long step = lastSample == 0 ? 0 : Math.min(now - lastSample, MAX_STEP_MS);
            lastSample = now;
            if (screenOn && step > 0) {
                for (String p : new LinkedHashSet<>(onScreenApps)) {
                    if (!p.equals(c.getPackageName())) usage.merge(p, step, Long::sum);
                }
            }
            if (now - lastSave >= SAVE_EVERY_MS) save(c);
        }
        enforce(c);
    }

    static synchronized long usedMs(Context c, String pkg) {
        load(c);
        rollDay(c);
        Long v = usage.get(pkg);
        return v == null ? 0 : v;
    }

    static synchronized Map<String, Long> usageToday(Context c) {
        load(c);
        rollDay(c);
        return new LinkedHashMap<>(usage);
    }

    /** Read on every window event by the watchdog, so kept in memory. */
    static boolean isBlocked(String pkg) {
        return blockedNow.contains(pkg);
    }

    static Set<String> computeBlocked(Context c) {
        Map<String, Integer> lim = limits(c);
        if (lim.isEmpty()) return Collections.emptySet();
        Set<String> skip = notLimitable(c);
        Set<String> out = new LinkedHashSet<>();
        for (Map.Entry<String, Integer> e : lim.entrySet()) {
            if (skip.contains(e.getKey())) continue;
            if (usedMs(c, e.getKey()) >= e.getValue() * 60_000L) out.add(e.getKey());
        }
        return out;
    }

    /** Pauses apps whose time is up and unpauses those that have time again. */
    static void enforce(Context c) {
        boolean active = Gate.isDeviceOwner(c) && Gate.hasPassword(c);
        Set<String> want = active ? computeBlocked(c) : Collections.emptySet();
        blockedNow = want;
        Set<String> newlyBlocked = new LinkedHashSet<>();
        synchronized (Gate.class) { // suspension bookkeeping is shared with the lockdown
            Set<String> ours = Gate.getSet(c, K_SUSPENDED);
            DevicePolicyManager dpm = Gate.dpm(c);
            ComponentName admin = Gate.admin(c);
            // Android keeps a new pause in memory for several seconds before writing it down, so a
            // forced restart straight after one can lose it. Check after each start of the app,
            // and every minute, that the apps out of time are still paused.
            Set<String> lost = new LinkedHashSet<>();
            long now = SystemClock.elapsedRealtime();
            if (!want.isEmpty() && (lastVerified == 0 || now - lastVerified >= VERIFY_EVERY_MS)) {
                lastVerified = now;
                for (String p : want) {
                    if (!ours.contains(p) || refused.contains(p)) continue;
                    try {
                        if (!dpm.isPackageSuspended(admin, p)) lost.add(p);
                    } catch (PackageManager.NameNotFoundException | RuntimeException ignored) {
                    }
                }
            }
            if (!ours.equals(want) || !lost.isEmpty()) {
                Set<String> add = new LinkedHashSet<>(want);
                add.removeAll(ours);
                add.addAll(lost);
                Set<String> drop = new LinkedHashSet<>(ours);
                drop.removeAll(want);
                drop.removeAll(Gate.heldByOthers(c, K_SUSPENDED));
                if (!add.isEmpty()) {
                    try {
                        String[] failed = dpm.setPackagesSuspended(admin, add.toArray(new String[0]), true);
                        if (failed != null && failed.length > 0) {
                            Collections.addAll(refused, failed);
                            Log.w(Gate.TAG, "daily limits: Android won't pause "
                                    + String.join(", ", failed) + "; the watchdog closes them instead");
                        }
                    } catch (RuntimeException e) {
                        Log.w(Gate.TAG, "daily limits: pause failed", e);
                    }
                    newlyBlocked.addAll(add);
                    newlyBlocked.removeAll(lost); // already told
                    if (!lost.isEmpty()) {
                        Log.w(Gate.TAG, "daily limits: Android no longer had " + lost
                                + " paused (a restart?); paused again");
                    }
                }
                if (!drop.isEmpty()) {
                    try {
                        dpm.setPackagesSuspended(admin, drop.toArray(new String[0]), false);
                        Gate.noteUnpaused(c, drop);
                    } catch (RuntimeException e) {
                        Log.w(Gate.TAG, "daily limits: unpause failed", e);
                    }
                }
                Gate.putSet(c, K_SUSPENDED, want);
                if (!add.isEmpty() || !drop.isEmpty()) {
                    Log.i(Gate.TAG, "daily limits: paused " + add + ", unpaused " + drop);
                }
            }
        }
        if (!active) return;
        if (!newlyBlocked.isEmpty()) {
            // Written at once, so a restart straight after can't give back the last few seconds
            // and unpause the app.
            synchronized (Limits.class) {
                if (usage != null) save(c, true);
            }
        }
        for (String p : newlyBlocked) Notifier.showLimit(c, p, label(c, p) + ": time's up for today",
                "Its daily limit is used up. It's paused until midnight.");
        warn(c, want);
    }

    private static void warn(Context c, Set<String> blocked) {
        Map<String, Integer> lim = limits(c);
        if (lim.isEmpty()) return;
        Set<String> warned = Gate.getSet(c, K_WARNED);
        boolean changed = false;
        for (Map.Entry<String, Integer> e : lim.entrySet()) {
            String p = e.getKey();
            if (blocked.contains(p) || warned.contains(p) || e.getValue() * 60_000L <= WARN_MS) continue;
            long left = e.getValue() * 60_000L - usedMs(c, p);
            if (left > 0 && left <= WARN_MS) {
                Notifier.showLimit(c, p, label(c, p) + ": 5 minutes left today",
                        "Its daily limit runs out in about " + Math.max(1, left / 60_000) + " min.");
                warned.add(p);
                changed = true;
            }
        }
        if (changed) Gate.putSet(c, K_WARNED, warned);
    }

    /** Unpauses everything paused for a limit (device owner being removed). */
    static void releaseAll(Context c) {
        synchronized (Gate.class) {
            Set<String> ours = Gate.getSet(c, K_SUSPENDED);
            if (!ours.isEmpty()) {
                try {
                    Gate.dpm(c).setPackagesSuspended(Gate.admin(c), ours.toArray(new String[0]), false);
                } catch (RuntimeException ignored) {
                }
            }
            Gate.putSet(c, K_SUSPENDED, Collections.emptySet());
        }
        blockedNow = Collections.emptySet();
        synchronized (Limits.class) {
            usage = null;
            day = null;
            lastSample = 0;
        }
    }

    static String label(Context c, String pkg) {
        try {
            PackageManager pm = c.getPackageManager();
            return pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString();
        } catch (PackageManager.NameNotFoundException e) {
            return pkg;
        }
    }

    static String minutes(long ms) {
        long m = ms / 60_000;
        if (m < 60) return m + " min";
        return (m / 60) + " h " + (m % 60) + " min";
    }
}
