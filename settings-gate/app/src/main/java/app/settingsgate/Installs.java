package app.settingsgate;

import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.os.SystemClock;
import android.os.UserManager;
import android.util.Log;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * App updates while app installs are locked (2.11). Android can't tell an update from a new install
 * (one rule covers both), so with this option on the installing rule is lifted while app installs
 * are locked, sideloading stays blocked, and any new app that appears is hidden at once: it can't be
 * opened and isn't shown, until the password holder unlocks app installs. Updates of apps already
 * on the phone go through, from the Play Store or the Galaxy Store.
 */
final class Installs {
    static final String K_KNOWN = "installs_known";
    static final String K_HELD = "installs_held";
    /** A backup look; the watchdog also hears about each new package as it arrives. */
    private static final long CHECK_EVERY_MS = 60_000;
    private static long lastCheck;

    private Installs() {}

    /** True while new installs get hidden: the option on, the installing rule on, installs locked. */
    static boolean holding(Context c) {
        return Gate.isDeviceOwner(c) && Gate.hasPassword(c)
                && Gate.isOptOn(c, Gate.OPT_UPDATES)
                && Gate.isRuleOn(c, UserManager.DISALLOW_INSTALL_APPS)
                && !Gate.isUnlocked(c, Gate.Scope.APPS);
    }

    /** True when the installing rule is lifted only so updates can go through. */
    static boolean updatesOnly(Context c) {
        return Gate.isOptOn(c, Gate.OPT_UPDATES);
    }

    /** From the watchdog every few seconds, and as soon as Android says a package was added. */
    static void check(Context c, boolean now) {
        long t = SystemClock.elapsedRealtime();
        if (!now && lastCheck != 0 && t - lastCheck < CHECK_EVERY_MS) return;
        lastCheck = t;
        apply(c);
    }

    /** Part of every enforce: hides new apps while holding, lets them out when installs unlock. */
    static void apply(Context c) {
        if (!Gate.isDeviceOwner(c) || !Gate.hasPassword(c)) return;
        Set<String> installed = installedNow(c);
        if (installed.isEmpty()) return;
        boolean holding = holding(c);
        Set<String> hidden = new LinkedHashSet<>();
        Set<String> released = new LinkedHashSet<>();
        synchronized (Gate.class) {
            Set<String> known = Gate.getSet(c, K_KNOWN);
            Set<String> held = Gate.getSet(c, K_HELD);
            DevicePolicyManager dpm = Gate.dpm(c);
            ComponentName admin = Gate.admin(c);
            if (known.isEmpty()) {
                // First run: everything on the phone now counts as already there.
                Gate.putSet(c, K_KNOWN, installed);
                return;
            }
            if (holding) {
                for (String p : installed) {
                    if (known.contains(p) || held.contains(p)) continue;
                    if (p.equals(c.getPackageName()) || isSystem(c, p)) {
                        known.add(p);
                        continue;
                    }
                    try {
                        if (dpm.setApplicationHidden(admin, p, true)) {
                            held.add(p);
                            hidden.add(p);
                        } else {
                            known.add(p);
                        }
                    } catch (RuntimeException e) {
                        Log.w(Gate.TAG, "new app " + p + ": couldn't hide", e);
                    }
                }
            } else if (Gate.isUnlocked(c, Gate.Scope.APPS) || !Gate.isRuleOn(c, UserManager.DISALLOW_INSTALL_APPS)) {
                // Installs are allowed now: what was held comes back, and whatever is installed is known.
                for (String p : held) {
                    try {
                        dpm.setApplicationHidden(admin, p, false);
                        released.add(p);
                    } catch (RuntimeException e) {
                        Log.w(Gate.TAG, "new app " + p + ": couldn't unhide", e);
                    }
                }
                held.removeAll(released);
                known.clear();
                known.addAll(installed);
                known.addAll(released);
            } else {
                // The option is off and installs are locked: Android itself refuses new installs.
                known.addAll(installed);
            }
            Gate.putSet(c, K_KNOWN, known);
            Gate.putSet(c, K_HELD, held);
        }
        for (String p : hidden) {
            String label = Limits.label(c, p);
            Log.w(Gate.TAG, "new app " + p + " installed while app installs are locked: hidden");
            BlockerLog.add(c, label + " was installed while app installs were locked: hidden until they're unlocked");
        }
        for (String p : released) {
            Log.w(Gate.TAG, "new app " + p + ": shown again (app installs unlocked)");
            BlockerLog.add(c, Limits.label(c, p) + ": shown again now that app installs are unlocked");
        }
    }

    /** Apps hidden because they were installed while installs were locked. */
    static Set<String> held(Context c) {
        return Gate.getSet(c, K_HELD);
    }

    private static Set<String> installedNow(Context c) {
        Set<String> out = new LinkedHashSet<>();
        try {
            List<PackageInfo> pkgs = c.getPackageManager().getInstalledPackages(0);
            for (PackageInfo pi : pkgs) out.add(pi.packageName);
        } catch (RuntimeException e) {
            Log.w(Gate.TAG, "installed apps: couldn't list", e);
        }
        return out;
    }

    private static boolean isSystem(Context c, String p) {
        try {
            ApplicationInfo ai = c.getPackageManager().getApplicationInfo(p, 0);
            return (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
        } catch (Exception e) {
            return false;
        }
    }
}
