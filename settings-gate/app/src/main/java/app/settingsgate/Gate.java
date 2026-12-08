package app.settingsgate;

import android.Manifest;
import android.app.ActivityManager;
import android.app.AlarmManager;
import android.app.PendingIntent;
import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.PermissionInfo;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.os.UserManager;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Base64;
import android.util.Log;

import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * All policy logic. Two things can be unlocked with the password, each on its own timer:
 *   SETTINGS - the guarded apps (Settings and Settings search) and the settings-type rules;
 *   APPS     - installing, uninstalling and managing apps.
 * Everything else (hardening, protected apps, pinning response) is always on.
 */
final class Gate {
    static final String TAG = "SettingsGate";

    enum Scope { SETTINGS, APPS }

    /**
     * Opened only while SETTINGS is unlocked. Settings search is its own app on stock Android;
     * Samsung keeps battery/background limits in Device care and automations in Modes and
     * Routines. Packages that aren't installed are simply ignored.
     */
    static final String DEFAULT_GUARDED = "com.android.settings\n"
            + "com.android.settings.intelligence\n"
            + "com.google.android.settings.intelligence\n"
            + "com.samsung.android.lool\n"
            + "com.samsung.android.app.routines";

    private static final String PREFS = "gate";
    private static final String K_SALT = "pw_salt";
    private static final String K_HASH = "pw_hash";
    private static final String K_ITER = "pw_iter";
    private static final String K_PACKAGES = "packages";           // guarded packages
    private static final String K_PROTECTED = "protected";         // protected apps
    private static final String K_KEEP_A11Y = "keep_a11y";         // accessibility components to keep on
    private static final String K_SUSPENDED = "suspended_by_us";
    private static final String K_FAILED = "suspend_failed";
    private static final String K_FAILS = "fails";
    private static final String K_LOCKOUT = "lockout_until_wall";
    private static final String K_RULE = "restrict:";               // per-rule on/off
    private static final String K_OPT = "opt:";                     // feature toggles
    private static final String K_PIN_EVENTS = "pin_events";
    private static final String K_LAST_PIN = "last_pin";

    static final String OPT_GUARD = "guard";
    static final String OPT_PIN_REBOOT = "pin_reboot";
    static final String OPT_PERMIT_A11Y = "permit_a11y";
    static final String OPT_ADMIN_TRIP = "admin_trip";
    private static final String K_KEEP_ADMINS = "keep_admins";       // protected apps' device admins
    private static final String K_LAST_ADMIN_OFF = "last_admin_off";

    static final int MIN_PASSWORD_LENGTH = 8;
    private static final int FREE_ATTEMPTS = 5;
    private static final long FIRST_LOCKOUT_MS = 60_000L;
    private static final long MAX_LOCKOUT_MS = 60 * 60_000L;

    // ---- rules -------------------------------------------------------------------------------

    /** Always on (switchable in Admin options). */
    static final String[] HARDENING = {
            UserManager.DISALLOW_DEBUGGING_FEATURES,
            UserManager.DISALLOW_SAFE_BOOT,
            UserManager.DISALLOW_FACTORY_RESET,
            UserManager.DISALLOW_ADD_USER,
            UserManager.DISALLOW_ADD_MANAGED_PROFILE,
            "no_add_clone_profile",     // UserManager.DISALLOW_ADD_CLONE_PROFILE, Android 14
            "no_add_private_profile",   // UserManager.DISALLOW_ADD_PRIVATE_PROFILE, Android 15
    };

    /** On while APPS is locked; lifted during an APPS unlock window. */
    static final String[] APP_RULES = {
            UserManager.DISALLOW_INSTALL_APPS,
            UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY,
            UserManager.DISALLOW_UNINSTALL_APPS,
            UserManager.DISALLOW_APPS_CONTROL,
    };

    /** On while SETTINGS is locked; lifted during a SETTINGS unlock window. */
    static final String[] SETTINGS_RULES = {
            UserManager.DISALLOW_CONFIG_DATE_TIME,
            "disallow_config_default_apps", // UserManager.DISALLOW_CONFIG_DEFAULT_APPS, Android 14
    };

    static String ruleLabel(String r) {
        switch (r) {
            case UserManager.DISALLOW_DEBUGGING_FEATURES:
                return "No USB debugging or Developer options (closes adb bypasses)";
            case UserManager.DISALLOW_SAFE_BOOT:
                return "No safe mode (it would switch off accessibility apps)";
            case UserManager.DISALLOW_FACTORY_RESET:
                return "No factory reset from Settings";
            case UserManager.DISALLOW_ADD_USER:
                return "No new users or guests";
            case UserManager.DISALLOW_ADD_MANAGED_PROFILE:
                return "No work profiles or Secure Folder";
            case "no_add_clone_profile":
                return "No app clones (Dual Messenger style)";
            case "no_add_private_profile":
                return "No Private space";
            case UserManager.DISALLOW_INSTALL_APPS:
                return "No installing or updating apps, Play Store included";
            case UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY:
                return "No sideloading APKs";
            case UserManager.DISALLOW_UNINSTALL_APPS:
                return "No uninstalling apps";
            case UserManager.DISALLOW_APPS_CONTROL:
                return "No force stop, disable or clear data";
            case UserManager.DISALLOW_CONFIG_DATE_TIME:
                return "No changing date, time or time zone";
            case "disallow_config_default_apps":
                return "No changing default apps (launcher, browser...)";
            default:
                return r;
        }
    }

    static int ruleMinSdk(String r) {
        switch (r) {
            case "no_add_clone_profile":
            case "disallow_config_default_apps":
                return 34;
            case "no_add_private_profile":
                return 35;
            default:
                return 29;
        }
    }

    private static final Pattern PACKAGE_NAME =
            Pattern.compile("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+");

    /** Read by GuardService on every window event, so kept in memory. */
    private static volatile Set<String> guardedNow = null;
    private static long adminAuthAt = -1;

    private Gate() {}

    // ---- basics ------------------------------------------------------------------------------

    static ComponentName admin(Context c) {
        return new ComponentName(c, AdminReceiver.class);
    }

    static ComponentName guardComponent(Context c) {
        return new ComponentName(c, GuardService.class);
    }

    static DevicePolicyManager dpm(Context c) {
        return c.getSystemService(DevicePolicyManager.class);
    }

    static boolean isDeviceOwner(Context c) {
        DevicePolicyManager dpm = dpm(c);
        return dpm != null && dpm.isDeviceOwnerApp(c.getPackageName());
    }

    /** Device-protected storage: readable right after a reboot, before the phone is unlocked. */
    private static SharedPreferences prefs(Context c) {
        Context de = c.getApplicationContext().createDeviceProtectedStorageContext();
        return de.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static int bootCount(Context c) {
        try {
            return Settings.Global.getInt(c.getContentResolver(), Settings.Global.BOOT_COUNT);
        } catch (Settings.SettingNotFoundException e) {
            return -1;
        }
    }

    static boolean canWriteSecureSettings(Context c) {
        return c.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS)
                == PackageManager.PERMISSION_GRANTED;
    }

    static boolean isPinningEnabled(Context c) {
        return Settings.System.getInt(c.getContentResolver(), "lock_to_app_enabled", 0) != 0;
    }

    // ---- password ----------------------------------------------------------------------------

    static synchronized boolean hasPassword(Context c) {
        return prefs(c).contains(K_HASH);
    }

    /** Slow (about a second): call off the main thread. */
    static void setPassword(Context c, char[] password) throws GeneralSecurityException {
        int iterations = PasswordHasher.calibrate();
        byte[] salt = PasswordHasher.newSalt();
        byte[] hash = PasswordHasher.hash(password, salt, iterations);
        storePassword(c, salt, hash, iterations);
    }

    private static synchronized void storePassword(Context c, byte[] salt, byte[] hash,
            int iterations) {
        prefs(c).edit()
                .putString(K_SALT, Base64.encodeToString(salt, Base64.NO_WRAP))
                .putString(K_HASH, Base64.encodeToString(hash, Base64.NO_WRAP))
                .putInt(K_ITER, iterations)
                .putInt(K_FAILS, 0)
                .remove(K_LOCKOUT)
                .commit();
    }

    enum Verdict { OK, WRONG, LOCKED_OUT, ERROR }

    /** Slow (about a second): call off the main thread. The UI runs one check at a time. */
    static Verdict verify(Context c, char[] password) {
        String salt, hash;
        int iterations;
        synchronized (Gate.class) {
            if (lockoutRemainingMs(c) > 0) return Verdict.LOCKED_OUT;
            SharedPreferences p = prefs(c);
            salt = p.getString(K_SALT, null);
            hash = p.getString(K_HASH, null);
            iterations = p.getInt(K_ITER, 0);
        }
        if (salt == null || hash == null || iterations <= 0) return Verdict.ERROR;
        boolean ok;
        try {
            ok = PasswordHasher.matches(password,
                    Base64.decode(salt, Base64.NO_WRAP), iterations,
                    Base64.decode(hash, Base64.NO_WRAP));
        } catch (GeneralSecurityException e) {
            Log.e(TAG, "hash failed", e);
            return Verdict.ERROR;
        }
        return recordAttempt(c, ok);
    }

    private static synchronized Verdict recordAttempt(Context c, boolean ok) {
        SharedPreferences p = prefs(c);
        if (ok) {
            p.edit().putInt(K_FAILS, 0).remove(K_LOCKOUT).commit();
            return Verdict.OK;
        }
        int fails = p.getInt(K_FAILS, 0) + 1;
        SharedPreferences.Editor e = p.edit().putInt(K_FAILS, fails);
        if (fails >= FREE_ATTEMPTS) {
            int doublings = Math.min(fails - FREE_ATTEMPTS, 10);
            long wait = Math.min(MAX_LOCKOUT_MS, FIRST_LOCKOUT_MS << doublings);
            e.putLong(K_LOCKOUT, System.currentTimeMillis() + wait);
        }
        e.commit();
        return Verdict.WRONG;
    }

    static synchronized long lockoutRemainingMs(Context c) {
        long left = prefs(c).getLong(K_LOCKOUT, 0) - System.currentTimeMillis();
        return Math.max(0, Math.min(left, MAX_LOCKOUT_MS));
    }

    static synchronized int failedAttempts(Context c) {
        return prefs(c).getInt(K_FAILS, 0);
    }

    static synchronized void markAdminAuthorized() {
        adminAuthAt = SystemClock.elapsedRealtime();
    }

    /** True once, within a minute of a successful password check. */
    static synchronized boolean consumeAdminAuthorization() {
        boolean ok = adminAuthAt > 0 && SystemClock.elapsedRealtime() - adminAuthAt < 60_000;
        adminAuthAt = -1;
        return ok;
    }

    // ---- package lists -----------------------------------------------------------------------

    static List<String> parsePackages(String text) {
        Set<String> out = new LinkedHashSet<>();
        for (String s : text.split("[\\s,;]+")) {
            s = s.trim();
            if (!s.isEmpty()) out.add(s);
        }
        return new ArrayList<>(out);
    }

    /** Returns an error message, or null if the list is acceptable. */
    static String validatePackages(Context c, List<String> pkgs, boolean allowEmpty) {
        if (pkgs.isEmpty() && !allowEmpty) return "The list is empty.";
        for (String p : pkgs) {
            if (!PACKAGE_NAME.matcher(p).matches()) return "Not a package name: " + p;
            if (p.equals(c.getPackageName())) return "Settings Gate is always protected; leave it out.";
        }
        return null;
    }

    static synchronized List<String> guardedPackages(Context c) {
        return parsePackages(prefs(c).getString(K_PACKAGES, DEFAULT_GUARDED));
    }

    static synchronized void setGuardedPackages(Context c, List<String> pkgs) {
        prefs(c).edit().putString(K_PACKAGES, String.join("\n", pkgs)).commit();
        enforce(c);
    }

    static synchronized List<String> protectedPackages(Context c) {
        return parsePackages(prefs(c).getString(K_PROTECTED, ""));
    }

    /**
     * Saves the protected-app list. The accessibility services those apps have switched on right
     * now are remembered and kept on from then on.
     */
    static synchronized void setProtectedPackages(Context c, List<String> pkgs) {
        List<String> old = protectedPackages(c);
        Set<String> keep = new LinkedHashSet<>();
        for (ComponentName cn : enabledAccessibility(c)) {
            if (pkgs.contains(cn.getPackageName())) keep.add(cn.flattenToString());
        }
        prefs(c).edit()
                .putString(K_PROTECTED, String.join("\n", pkgs))
                .putString(K_KEEP_A11Y, String.join("\n", keep))
                .putString(K_KEEP_ADMINS, String.join("\n", activeAdminsOf(c, pkgs)))
                .commit();
        DevicePolicyManager dpm = dpm(c);
        for (String p : old) {
            if (!pkgs.contains(p)) {
                step("unblock uninstall " + p, () -> dpm.setUninstallBlocked(admin(c), p, false));
                step("release permissions " + p, () -> setGrantedPermissionsFixed(c, p, false));
            }
        }
        enforce(c);
    }

    static synchronized List<String> keptAccessibility(Context c) {
        return parsePackages(prefs(c).getString(K_KEEP_A11Y, ""));
    }

    static boolean isInstalled(Context c, String pkg) {
        try {
            c.getPackageManager().getApplicationInfo(pkg, PackageManager.MATCH_UNINSTALLED_PACKAGES
                    | PackageManager.MATCH_DIRECT_BOOT_AWARE | PackageManager.MATCH_DIRECT_BOOT_UNAWARE);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    // ---- options and rules -------------------------------------------------------------------

    static synchronized boolean isRuleOn(Context c, String r) {
        return prefs(c).getBoolean(K_RULE + r, true);
    }

    static synchronized void setRuleOn(Context c, String r, boolean on) {
        prefs(c).edit().putBoolean(K_RULE + r, on).commit();
        enforce(c);
    }

    static synchronized boolean isOptOn(Context c, String opt) {
        return prefs(c).getBoolean(K_OPT + opt, true);
    }

    static synchronized void setOptOn(Context c, String opt, boolean on) {
        prefs(c).edit().putBoolean(K_OPT + opt, on).commit();
        enforce(c);
    }

    // ---- unlock windows ----------------------------------------------------------------------

    private static String k(Scope s, String what) {
        return "unlock_" + s.name().toLowerCase() + "_" + what;
    }

    static synchronized boolean isUnlocked(Context c, Scope s) {
        SharedPreferences p = prefs(c);
        if (!p.contains(k(s, "elapsed"))) return false;
        if (p.getInt(k(s, "boot"), Integer.MIN_VALUE) != bootCount(c)) return false;
        return SystemClock.elapsedRealtime() < p.getLong(k(s, "elapsed"), 0)
                && System.currentTimeMillis() < p.getLong(k(s, "wall"), 0);
    }

    static synchronized long unlockedUntilWall(Context c, Scope s) {
        return prefs(c).getLong(k(s, "wall"), 0);
    }

    static synchronized void unlockFor(Context c, Scope s, int minutes) {
        long ms = minutes * 60_000L;
        prefs(c).edit()
                .putLong(k(s, "elapsed"), SystemClock.elapsedRealtime() + ms)
                .putLong(k(s, "wall"), System.currentTimeMillis() + ms)
                .putInt(k(s, "boot"), bootCount(c))
                .commit();
        enforce(c);
    }

    /** Ends every open window now. */
    static synchronized void lockNow(Context c) {
        SharedPreferences.Editor e = prefs(c).edit();
        for (Scope s : Scope.values()) {
            if (prefs(c).contains(k(s, "elapsed"))) {
                e.putLong(k(s, "elapsed"), 0).putLong(k(s, "wall"), 0);
            }
        }
        e.commit();
        enforce(c);
    }

    private static void clearWindow(Context c, Scope s) {
        prefs(c).edit().remove(k(s, "elapsed")).remove(k(s, "wall")).remove(k(s, "boot")).commit();
    }

    /** A reboot always ends unlock windows opened before it. */
    static synchronized void onBoot(Context c) {
        int boot = bootCount(c);
        for (Scope s : Scope.values()) {
            if (boot == -1 || prefs(c).getInt(k(s, "boot"), Integer.MIN_VALUE) != boot) {
                clearWindow(c, s);
            }
        }
        enforce(c);
    }

    // ---- guard (read by GuardService) --------------------------------------------------------

    /** Packages the guard must keep closed right now (empty while Settings is unlocked). */
    static Set<String> guardedNow(Context c) {
        Set<String> g = guardedNow;
        if (g == null) {
            synchronized (Gate.class) {
                g = computeGuarded(c);
                guardedNow = g;
            }
        }
        return g;
    }

    private static Set<String> computeGuarded(Context c) {
        if (!isDeviceOwner(c) || !hasPassword(c) || !isOptOn(c, OPT_GUARD)
                || isUnlocked(c, Scope.SETTINGS)) {
            return Collections.emptySet();
        }
        return new LinkedHashSet<>(guardedPackages(c));
    }

    // ---- accessibility watchdog --------------------------------------------------------------

    static List<ComponentName> enabledAccessibility(Context c) {
        List<ComponentName> out = new ArrayList<>();
        String s = Settings.Secure.getString(c.getContentResolver(),
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (TextUtils.isEmpty(s)) return out;
        for (String part : s.split(":")) {
            ComponentName cn = ComponentName.unflattenFromString(part);
            if (cn != null) out.add(cn);
        }
        return out;
    }

    static boolean isGuardEnabled(Context c) {
        return enabledAccessibility(c).contains(guardComponent(c));
    }

    /**
     * Puts back any kept accessibility service (Settings Gate's guard and the protected apps')
     * that was switched off. Needs WRITE_SECURE_SETTINGS, granted once over adb at setup.
     * Returns true if it had to change something.
     */
    static synchronized boolean restoreAccessibility(Context c) {
        if (!isDeviceOwner(c) || !hasPassword(c) || !canWriteSecureSettings(c)) return false;
        List<ComponentName> enabled = enabledAccessibility(c);
        List<ComponentName> wanted = new ArrayList<>();
        if (isOptOn(c, OPT_GUARD)) wanted.add(guardComponent(c));
        for (String s : keptAccessibility(c)) {
            ComponentName cn = ComponentName.unflattenFromString(s);
            if (cn != null && isInstalled(c, cn.getPackageName())) wanted.add(cn);
        }
        List<ComponentName> merged = new ArrayList<>(enabled);
        boolean changed = false;
        for (ComponentName cn : wanted) {
            if (!merged.contains(cn)) {
                merged.add(cn);
                changed = true;
            }
        }
        ContentResolver cr = c.getContentResolver();
        try {
            if (changed) {
                List<String> parts = new ArrayList<>();
                for (ComponentName cn : merged) parts.add(cn.flattenToString());
                Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                        String.join(":", parts));
                Log.w(TAG, "re-enabled accessibility services: " + wanted);
            }
            if (!wanted.isEmpty()
                    && Settings.Secure.getInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 0) != 1) {
                Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1);
                changed = true;
            }
        } catch (SecurityException e) {
            Log.e(TAG, "no permission to write secure settings", e);
        }
        return changed;
    }

    // ---- pinning -----------------------------------------------------------------------------

    /** Called when anything gets pinned (screen pinning) or enters lock task mode. */
    static void onPinned(Context c, String pkg) {
        if (!isDeviceOwner(c) || !hasPassword(c) || !isOptOn(c, OPT_PIN_REBOOT)) return;
        if (isUnlocked(c, Scope.SETTINGS) || c.getPackageName().equals(pkg)) return;
        synchronized (Gate.class) {
            SharedPreferences p = prefs(c);
            p.edit().putInt(K_PIN_EVENTS, p.getInt(K_PIN_EVENTS, 0) + 1)
                    .putString(K_LAST_PIN, System.currentTimeMillis() + " " + pkg).commit();
        }
        Log.w(TAG, "pinned while locked: " + pkg + " - restarting");
        try {
            dpm(c).reboot(admin(c));
        } catch (RuntimeException e) {
            // e.g. during a phone call; at least lock the screen.
            Log.e(TAG, "reboot refused", e);
            step("lock screen", () -> dpm(c).lockNow());
        }
    }

    static synchronized String lastPinEvent(Context c) {
        return prefs(c).getString(K_LAST_PIN, null);
    }

    // ---- device-admin tripwire ---------------------------------------------------------------

    /** Active device-admin components (flattened) that belong to the given packages. */
    static Set<String> activeAdminsOf(Context c, List<String> pkgs) {
        Set<String> out = new LinkedHashSet<>();
        List<ComponentName> active = dpm(c).getActiveAdmins();
        if (active == null) return out;
        for (ComponentName cn : active) {
            if (pkgs.contains(cn.getPackageName())) out.add(cn.flattenToString());
        }
        return out;
    }

    static synchronized List<String> keptAdmins(Context c) {
        return parsePackages(prefs(c).getString(K_KEEP_ADMINS, ""));
    }

    /**
     * Android lets no app keep another app's device admin switched on, so this watches instead:
     * if a protected app's admin goes off while Settings is locked, the event is recorded and the
     * phone restarts (ending whatever Settings session got through). Admins switched on later
     * are added; changes made while Settings is unlocked are accepted.
     */
    static void checkAdmins(Context c) {
        if (!isDeviceOwner(c) || !hasPassword(c)) return;
        Set<String> missing = new LinkedHashSet<>();
        synchronized (Gate.class) {
            Set<String> active = activeAdminsOf(c, protectedPackages(c));
            Set<String> kept = new LinkedHashSet<>(keptAdmins(c));
            Set<String> next;
            if (isUnlocked(c, Scope.SETTINGS)) {
                next = active;
            } else {
                for (String k : kept) if (!active.contains(k)) missing.add(k);
                next = new LinkedHashSet<>(kept);
                next.removeAll(missing); // report each removal once
                next.addAll(active);
            }
            if (!next.equals(kept)) {
                SharedPreferences.Editor e = prefs(c).edit()
                        .putString(K_KEEP_ADMINS, String.join("\n", next));
                if (!missing.isEmpty()) {
                    e.putString(K_LAST_ADMIN_OFF, System.currentTimeMillis() + " "
                            + String.join(", ", missing));
                }
                e.commit();
            }
        }
        if (missing.isEmpty() || !isOptOn(c, OPT_ADMIN_TRIP)) return;
        Log.w(TAG, "device admin switched off while locked: " + missing + " - restarting");
        try {
            dpm(c).reboot(admin(c));
        } catch (RuntimeException e) {
            Log.e(TAG, "reboot refused", e);
            step("lock screen", () -> dpm(c).lockNow());
        }
    }

    static synchronized String lastAdminOffEvent(Context c) {
        return prefs(c).getString(K_LAST_ADMIN_OFF, null);
    }

    // ---- suspension (works on Android 14 and earlier) ----------------------------------------

    private static Set<String> getSet(Context c, String key) {
        return new LinkedHashSet<>(parsePackages(prefs(c).getString(key, "")));
    }

    private static void putSet(Context c, String key, Set<String> set) {
        prefs(c).edit().putString(key, String.join("\n", set)).commit();
    }

    private static void applySuspension(Context c, boolean lock) {
        DevicePolicyManager dpm = dpm(c);
        ComponentName admin = admin(c);
        Set<String> wanted = new LinkedHashSet<>();
        for (String p : guardedPackages(c)) if (isInstalled(c, p)) wanted.add(p);
        Set<String> ours = getSet(c, K_SUSPENDED);
        Set<String> release = new LinkedHashSet<>(ours);
        if (lock) release.removeAll(wanted);
        if (!lock) release.addAll(wanted);
        if (!release.isEmpty()) {
            String[] stuck = dpm.setPackagesSuspended(admin, release.toArray(new String[0]), false);
            ours.removeAll(release);
            if (stuck != null) Collections.addAll(ours, stuck);
        }
        Set<String> failed = new LinkedHashSet<>();
        if (lock && !wanted.isEmpty()) {
            String[] f = dpm.setPackagesSuspended(admin, wanted.toArray(new String[0]), true);
            if (f != null) Collections.addAll(failed, f);
            for (String p : wanted) if (!failed.contains(p)) ours.add(p);
        }
        putSet(c, K_SUSPENDED, ours);
        putSet(c, K_FAILED, failed);
    }

    static synchronized List<String> suspensionRefused(Context c) {
        return new ArrayList<>(getSet(c, K_FAILED));
    }

    // ---- enforcement -------------------------------------------------------------------------

    /**
     * Brings the device in line with the stored state. Safe to call any time. Each step is
     * independent, so one failure (say an OEM rejecting a call) can't skip the others.
     */
    static synchronized void enforce(Context c) {
        if (!isDeviceOwner(c) || !hasPassword(c)) {
            guardedNow = Collections.emptySet();
            return;
        }
        boolean hadSettingsWindow = prefs(c).contains(k(Scope.SETTINGS, "elapsed"));
        boolean settingsOpen = isUnlocked(c, Scope.SETTINGS);
        boolean appsOpen = isUnlocked(c, Scope.APPS);
        if (!settingsOpen) clearWindow(c, Scope.SETTINGS);
        if (!appsOpen) clearWindow(c, Scope.APPS);

        guardedNow = computeGuarded(c);
        step("suspension", () -> applySuspension(c, !settingsOpen));
        if (hadSettingsWindow && !settingsOpen) {
            // An already-open Settings screen sends no new event: have the guard look now, or
            // (guard not running) leave to the home screen.
            step("leave settings", () -> {
                if (!GuardService.requestCheck() && !MainActivity.isInForeground()) goHome(c);
            });
        }
        if (!settingsOpen) {
            // Something pinned during an unlock stays pinned after it ends and can't be left.
            step("pinned check", () -> {
                ActivityManager am = c.getSystemService(ActivityManager.class);
                if (am.getLockTaskModeState() != ActivityManager.LOCK_TASK_MODE_NONE) {
                    onPinned(c, "pinned at relock");
                }
            });
        }
        step("hardening", () -> applyRules(c, HARDENING, true));
        step("app rules", () -> applyRules(c, APP_RULES, !appsOpen));
        step("settings rules", () -> applyRules(c, SETTINGS_RULES, !settingsOpen));
        step("protected apps", () -> protectApps(c));
        step("accessibility", () -> restoreAccessibility(c));
        step("admin tripwire", () -> checkAdmins(c));
        step("timers", () -> {
            scheduleRelock(c);
            if (settingsOpen || appsOpen) {
                Notifier.showUnlocked(c, settingsOpen ? unlockedUntilWall(c, Scope.SETTINGS) : 0,
                        appsOpen ? unlockedUntilWall(c, Scope.APPS) : 0);
            } else {
                Notifier.cancel(c);
            }
        });
        step("backup job", () -> EnforceJob.schedule(c));
    }

    private static void applyRules(Context c, String[] rules, boolean lockedNow) {
        DevicePolicyManager dpm = dpm(c);
        ComponentName admin = admin(c);
        Bundle current = dpm.getUserRestrictions(admin);
        for (String r : rules) {
            if (Build.VERSION.SDK_INT < ruleMinSdk(r)) continue;
            boolean want = lockedNow && isRuleOn(c, r);
            boolean have = current != null && current.getBoolean(r, false);
            try {
                if (want && !have) dpm.addUserRestriction(admin, r);
                if (!want && have) dpm.clearUserRestriction(admin, r);
            } catch (RuntimeException e) {
                Log.w(TAG, "rule " + r, e);
            }
        }
    }

    private static void protectApps(Context c) {
        DevicePolicyManager dpm = dpm(c);
        ComponentName admin = admin(c);
        List<String> prot = new ArrayList<>();
        for (String p : protectedPackages(c)) if (isInstalled(c, p)) prot.add(p);

        List<String> noUserControl = new ArrayList<>(prot);
        noUserControl.add(c.getPackageName());
        if (Build.VERSION.SDK_INT >= 30) {
            // No "Force stop" or "Clear data" for these, from Settings or the launcher.
            dpm.setUserControlDisabledPackages(admin, noUserControl);
        }
        for (String p : prot) {
            step("block uninstall " + p, () -> dpm.setUninstallBlocked(admin, p, true));
            step("lock permissions " + p, () -> setGrantedPermissionsFixed(c, p, true));
        }
        dpm.setShortSupportMessage(admin, c.getString(R.string.support_message));
        if (Build.VERSION.SDK_INT >= 33) {
            step("notification grant", () -> dpm.setPermissionGrantState(admin, c.getPackageName(),
                    Manifest.permission.POST_NOTIFICATIONS,
                    DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED));
        }
        if (isOptOn(c, OPT_PERMIT_A11Y) && !isUnlocked(c, Scope.SETTINGS)) {
            // Only these apps (plus Android's own) may have accessibility services switched on.
            // Android refuses a list that leaves out a service that is on, so those stay allowed.
            Set<String> allowed = new LinkedHashSet<>();
            allowed.add(c.getPackageName());
            allowed.addAll(prot);
            for (ComponentName cn : enabledAccessibility(c)) allowed.add(cn.getPackageName());
            step("permit accessibility", () ->
                    dpm.setPermittedAccessibilityServices(admin, new ArrayList<>(allowed)));
        } else {
            step("permit accessibility", () -> dpm.setPermittedAccessibilityServices(admin, null));
        }
    }

    /**
     * Fixes (or releases) the runtime permissions a protected app currently holds, so they can't
     * be revoked from the permission screens (which live outside Settings).
     */
    private static void setGrantedPermissionsFixed(Context c, String pkg, boolean fixed) {
        PackageManager pm = c.getPackageManager();
        PackageInfo pi;
        try {
            pi = pm.getPackageInfo(pkg, PackageManager.GET_PERMISSIONS
                    | PackageManager.MATCH_DIRECT_BOOT_AWARE | PackageManager.MATCH_DIRECT_BOOT_UNAWARE);
        } catch (PackageManager.NameNotFoundException e) {
            return;
        }
        if (pi.requestedPermissions == null) return;
        DevicePolicyManager dpm = dpm(c);
        for (int i = 0; i < pi.requestedPermissions.length; i++) {
            String perm = pi.requestedPermissions[i];
            boolean granted = (pi.requestedPermissionsFlags[i]
                    & PackageInfo.REQUESTED_PERMISSION_GRANTED) != 0;
            try {
                PermissionInfo info = pm.getPermissionInfo(perm, 0);
                if (info.getProtection() != PermissionInfo.PROTECTION_DANGEROUS) continue;
            } catch (PackageManager.NameNotFoundException e) {
                continue;
            }
            if (fixed && !granted) continue;
            int state = fixed ? DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED
                    : DevicePolicyManager.PERMISSION_GRANT_STATE_DEFAULT;
            if (dpm.getPermissionGrantState(admin(c), pkg, perm) == state) continue;
            step("grant state " + perm, () -> dpm.setPermissionGrantState(admin(c), pkg, perm, state));
        }
    }

    private static void goHome(Context c) {
        c.startActivity(new Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_HOME)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    static void step(String what, Runnable r) {
        try {
            r.run();
        } catch (RuntimeException e) {
            Log.e(TAG, what + " failed", e);
        }
    }

    // ---- timers ------------------------------------------------------------------------------

    private static PendingIntent relockIntent(Context c) {
        Intent i = new Intent(c, RelockReceiver.class).setAction(RelockReceiver.ACTION_TIMEOUT);
        return PendingIntent.getBroadcast(c, 1, i,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    /** One alarm at the earliest window end. */
    private static void scheduleRelock(Context c) {
        AlarmManager am = c.getSystemService(AlarmManager.class);
        long next = Long.MAX_VALUE;
        for (Scope s : Scope.values()) {
            if (isUnlocked(c, s)) next = Math.min(next, prefs(c).getLong(k(s, "elapsed"), 0));
        }
        PendingIntent pi = relockIntent(c);
        if (next == Long.MAX_VALUE) {
            am.cancel(pi);
            return;
        }
        long at = Math.max(SystemClock.elapsedRealtime(), next);
        if (Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()) {
            am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi);
        } else {
            am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi);
        }
    }

    // ---- removal -----------------------------------------------------------------------------

    /** Undoes everything and gives up device-owner status. Admin options only. */
    static synchronized void releaseDeviceOwner(Context c) {
        DevicePolicyManager dpm = dpm(c);
        ComponentName admin = admin(c);
        guardedNow = Collections.emptySet();
        for (Scope s : Scope.values()) clearWindow(c, s);
        step("unsuspend", () -> applySuspension(c, false));
        List<String> all = new ArrayList<>();
        Collections.addAll(all, HARDENING);
        Collections.addAll(all, APP_RULES);
        Collections.addAll(all, SETTINGS_RULES);
        for (String r : all) step("clear " + r, () -> dpm.clearUserRestriction(admin, r));
        for (String p : protectedPackages(c)) {
            step("unblock " + p, () -> dpm.setUninstallBlocked(admin, p, false));
            step("release permissions " + p, () -> setGrantedPermissionsFixed(c, p, false));
        }
        if (Build.VERSION.SDK_INT >= 30) {
            step("user control", () ->
                    dpm.setUserControlDisabledPackages(admin, Collections.emptyList()));
        }
        step("permit accessibility", () -> dpm.setPermittedAccessibilityServices(admin, null));
        step("support message", () -> dpm.setShortSupportMessage(admin, null));
        step("cancel alarm", () -> c.getSystemService(AlarmManager.class).cancel(relockIntent(c)));
        step("cancel notification", () -> Notifier.cancel(c));
        step("cancel job", () -> EnforceJob.cancel(c));
        prefs(c).edit().clear().commit();
        if (canWriteSecureSettings(c)) {
            // Switch Settings Gate's own guard off, leave everything else as it is.
            step("guard off", () -> {
                List<String> parts = new ArrayList<>();
                for (ComponentName cn : enabledAccessibility(c)) {
                    if (!cn.equals(guardComponent(c))) parts.add(cn.flattenToString());
                }
                Settings.Secure.putString(c.getContentResolver(),
                        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, String.join(":", parts));
            });
        }
        clearDeviceOwner(dpm, c.getPackageName());
    }

    @SuppressWarnings("deprecation")
    private static void clearDeviceOwner(DevicePolicyManager dpm, String pkg) {
        dpm.clearDeviceOwnerApp(pkg);
    }
}
