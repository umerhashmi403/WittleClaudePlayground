package app.settingsgate;

import android.Manifest;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.ActivityManager;
import android.app.AlarmManager;
import android.app.AppOpsManager;
import android.telecom.TelecomManager;
import android.telephony.TelephonyManager;
import android.app.PendingIntent;
import android.app.admin.DeviceAdminReceiver;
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
import android.os.PowerManager;
import android.os.SystemClock;
import android.os.UserManager;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Base64;
import android.util.Log;
import android.view.accessibility.AccessibilityManager;

import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * All policy logic. Two things can be unlocked with the password, each on its own timer:
 *   SETTINGS - the paused-app list, the settings-type rules and the tamper checks (lockdown,
 *              device-admin tripwire, restart on pinning);
 *   APPS     - installing, uninstalling and managing apps.
 * Everything else (hardening, protected apps, pinning response) is always on.
 */
final class Gate {
    static final String TAG = "SettingsGate";

    enum Scope { SETTINGS, APPS }

    /**
     * Paused (where Android allows it) while SETTINGS is locked. Since 2.8 nothing closes them:
     * Android 15 and later refuse to pause Settings itself, so it stays usable.
     * Settings search is its own app on stock Android;
     * Samsung keeps battery/background limits in Device care and automations in Modes and
     * Routines; Digital Wellbeing (Google's and Samsung's) can pause apps with Focus mode and
     * app timers. Packages that aren't installed are simply ignored.
     */
    static final String[] WELLBEING = {"com.google.android.apps.wellbeing", "com.samsung.android.forest"};
    static final String DEFAULT_GUARDED = "com.android.settings\n"
            + "com.android.settings.intelligence\n"
            + "com.google.android.settings.intelligence\n"
            + "com.samsung.android.lool\n"
            + "com.samsung.android.app.routines\n"
            + WELLBEING[0] + "\n"
            + WELLBEING[1];

    /** Tells Google Play services that the reset-protection accounts changed. */
    static final String ACTION_FRP_CONFIG_CHANGED = "com.google.android.gms.auth.FRP_CONFIG_CHANGED";
    static final String GMS = "com.google.android.gms";

    private static final String PREFS = "gate";
    private static final String K_SALT = "pw_salt";
    private static final String K_HASH = "pw_hash";
    private static final String K_ITER = "pw_iter";
    private static final String K_PACKAGES = "packages";           // paused while Settings is locked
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
    static final String OPT_LOCKDOWN = "tamper_lockdown";
    /** 2.11: app updates go through while app installs are locked; new apps are hidden (Installs). */
    static final String OPT_UPDATES = "updates_while_locked";
    private static final String K_BATTERY_SEEN = "battery_exempt_seen"; // exempt when last looked (auto-expect)
    private static final String K_BATTERY_LIFT = "battery_lift";        // "pkg elapsed-until": battery helper
    private static final String K_EXPECTED = "expected";            // permissions expected on, one per line
    static final String OP_AUTO_REVOKE = "android:auto_revoke_permissions_if_unused";
    static final String OP_EXACT_ALARM = "android:schedule_exact_alarm";
    static final String OP_WRITE_SETTINGS = "android:write_settings";
    private static final String K_LOCKDOWN = "lockdown";            // "time" then what went missing
    private static final String K_LOCKDOWN_SUSPENDED = "lockdown_suspended";
    private static final String K_RESTORE_BOOT = "restore_boot";        // no-password restore session
    static final String[] LOCKDOWN_RULES = {
            UserManager.DISALLOW_OUTGOING_CALLS, // emergency calls still work
            UserManager.DISALLOW_SMS,
    };
    private static final String K_KEEP_ADMINS = "keep_admins";       // protected apps' device admins
    private static final String K_MIGRATED = "migrated";             // last version whose upgrade ran
    private static final String K_LAST_ADMIN_OFF = "last_admin_off";
    private static final String K_ADMIN_REPORTED = "admin_reported";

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
                return "No installing apps, Play Store included (updates too, unless app updates are "
                        + "allowed under Protections)";
            case UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY:
                return "No sideloading APKs (to sideload, also switch off the installing rule above; the app "
                        + "you install from needs Install unknown apps in Settings)";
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
    static SharedPreferences prefs(Context c) {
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

    /**
     * On Android's battery-optimisation exemption list. Samsung's Device care can't put an exempt
     * app to sleep. Settings can show "Unrestricted", greyed out, for an app with a device admin
     * that isn't on the list, so the page itself isn't proof.
     */
    static boolean batteryExempt(Context c, String pkg) {
        try {
            PowerManager power = c.getSystemService(PowerManager.class);
            return power != null && power.isIgnoringBatteryOptimizations(pkg);
        } catch (RuntimeException e) {
            return false;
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
     * Saves the protected-app list. A newly protected app starts with its default expectations
     * (what it has on now, plus unrestricted battery and keeping permissions when unused);
     * apps that stay protected keep theirs; apps no longer protected lose theirs.
     */
    static synchronized void setProtectedPackages(Context c, List<String> pkgs, boolean onlyMet) {
        List<String> old = protectedPackages(c);
        prefs(c).edit().putString(K_PROTECTED, String.join("\n", pkgs)).commit();
        Set<String> exp = new LinkedHashSet<>();
        for (String e : expected(c)) if (pkgs.contains(itemPackage(e))) exp.add(e);
        Set<String> cur = onlyMet ? currentWatch(c, pkgs) : null;
        for (String p : pkgs) {
            if (old.contains(p)) continue;
            for (String d : defaultExpectations(c, p)) if (cur == null || cur.contains(d)) exp.add(d);
        }
        setExpectedInternal(c, exp);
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

    // ---- expectations: what each protected app must keep switched on ------------------------

    static synchronized List<String> expected(Context c) {
        return lines(prefs(c).getString(K_EXPECTED, ""));
    }

    /** The package an expectation line belongs to. */
    static String itemPackage(String item) {
        String last = item.substring(item.lastIndexOf(' ') + 1);
        if (item.startsWith("permission ")) {
            String[] parts = item.split(" ");
            return parts.length > 1 ? parts[1] : last;
        }
        int slash = last.indexOf('/');
        return slash > 0 ? last.substring(0, slash) : last;
    }

    /** Required right now: the expectations plus the watchdog itself (when it can be restored). */
    static Set<String> required(Context c) {
        Set<String> r = new LinkedHashSet<>();
        if (isOptOn(c, OPT_GUARD) && canWriteSecureSettings(c)) r.add(a11yItem(guardComponent(c)));
        for (String e : expected(c)) if (isInstalled(c, itemPackage(e))) r.add(e);
        return r;
    }

    /** Expected items that are off right now. */
    static List<String> unmetExpectations(Context c) {
        Set<String> cur = currentWatch(c);
        List<String> out = new ArrayList<>();
        for (String r : required(c)) if (!cur.contains(r)) out.add(r);
        return out;
    }

    /** Everything that can be expected of a package (what it declares or asks for). */
    static List<String> candidates(Context c, String pkg) {
        List<String> out = new ArrayList<>();
        PackageManager pm = c.getPackageManager();
        int flags = PackageManager.GET_META_DATA | PackageManager.MATCH_DIRECT_BOOT_AWARE
                | PackageManager.MATCH_DIRECT_BOOT_UNAWARE | PackageManager.MATCH_DISABLED_COMPONENTS;
        for (android.content.pm.ResolveInfo ri : pm.queryIntentServices(
                new Intent("android.accessibilityservice.AccessibilityService").setPackage(pkg), flags)) {
            ComponentName cn = new ComponentName(pkg, ri.serviceInfo.name);
            out.add(a11yItem(cn));
            out.add(runningItem(cn));
        }
        for (android.content.pm.ResolveInfo ri : pm.queryBroadcastReceivers(
                new Intent(DeviceAdminReceiver.ACTION_DEVICE_ADMIN_ENABLED).setPackage(pkg), flags)) {
            if (Manifest.permission.BIND_DEVICE_ADMIN.equals(ri.activityInfo.permission)) {
                out.add("device admin " + new ComponentName(pkg, ri.activityInfo.name).flattenToShortString());
            }
        }
        for (android.content.pm.ResolveInfo ri : pm.queryIntentServices(
                new Intent("android.service.notification.NotificationListenerService").setPackage(pkg), flags)) {
            out.add("notification access " + new ComponentName(pkg, ri.serviceInfo.name).flattenToShortString());
        }
        Set<String> requested = new LinkedHashSet<>();
        try {
            PackageInfo pi = pm.getPackageInfo(pkg, PackageManager.GET_PERMISSIONS
                    | PackageManager.MATCH_DIRECT_BOOT_AWARE | PackageManager.MATCH_DIRECT_BOOT_UNAWARE);
            if (pi.requestedPermissions != null) Collections.addAll(requested, pi.requestedPermissions);
        } catch (PackageManager.NameNotFoundException e) {
            return out;
        }
        if (requested.contains(Manifest.permission.SYSTEM_ALERT_WINDOW)) out.add("display over other apps " + pkg);
        if (requested.contains(Manifest.permission.PACKAGE_USAGE_STATS)) out.add("usage access " + pkg);
        if (requested.contains(Manifest.permission.SCHEDULE_EXACT_ALARM)) out.add("exact alarms " + pkg);
        if (requested.contains(Manifest.permission.WRITE_SETTINGS)) out.add("modify system settings " + pkg);
        out.add("not paused " + pkg);
        out.add("unrestricted battery " + pkg);
        out.add("keeps permissions if unused " + pkg);
        for (String perm : requested) {
            try {
                if (pm.getPermissionInfo(perm, 0).getProtection() == PermissionInfo.PROTECTION_DANGEROUS) {
                    out.add("permission " + pkg + " " + perm);
                }
            } catch (PackageManager.NameNotFoundException ignored) {
            }
        }
        return out;
    }

    /** Default expectations of packages not yet protected that are off right now. */
    static List<String> unmetDefaults(Context c, List<String> pkgs) {
        List<String> old = protectedPackages(c);
        List<String> out = new ArrayList<>();
        for (String p : pkgs) {
            if (old.contains(p) || !isInstalled(c, p)) continue;
            Set<String> cur = currentWatch(c, Collections.singletonList(p));
            for (String d : defaultExpectations(c, p)) if (!cur.contains(d)) out.add(d);
        }
        return out;
    }

    /** A readable name for an expectation line, without the package. */
    static String itemLabel(String item) {
        String pkg = itemPackage(item);
        if (item.startsWith("running ")) return "Running: accessibility service connected (not asleep or stopped)";
        String s = item.replace(" " + pkg + "/", " ").replace(" " + pkg, "");
        if (s.startsWith("permission ")) s = "Permission " + s.substring(11).replace("android.permission.", "");
        else if (s.startsWith("unrestricted battery")) s = "Battery: exempt from optimisation (a greyed-out \"Unrestricted\" in App info may not be)";
        else if (s.startsWith("not paused")) s = "Not paused (Focus mode, app timers, Pause app)";
        else if (s.startsWith("keeps permissions if unused")) s = "Keeps its permissions when unused (\"Remove permissions if unused\" is off)";
        else if (s.startsWith("exact alarms")) s = "Alarms & reminders";
        else if (!s.isEmpty()) s = Character.toUpperCase(s.charAt(0)) + s.substring(1);
        return s;
    }

    /**
     * What a newly protected app is expected to keep: what's on now, not being paused,
     * unrestricted battery and keeping its permissions when unused.
     */
    static Set<String> defaultExpectations(Context c, String pkg) {
        Set<String> cur = currentWatch(c, Collections.singletonList(pkg));
        Set<String> out = new LinkedHashSet<>();
        for (String cand : candidates(c, pkg)) {
            // Running is ticked by hand: on the test emulators Android sometimes reported a
            // blocker's service as not connected for minutes for no reason that could be found.
            if (cand.startsWith("running ")) continue;
            if (cur.contains(cand) || cand.startsWith("not paused ")
                    || cand.startsWith("unrestricted battery ")
                    || cand.startsWith("keeps permissions if unused ")) {
                out.add(cand);
            }
        }
        return out;
    }

    /** Saves the expectations (from Admin options). */
    static void setExpected(Context c, Set<String> exp) {
        synchronized (Gate.class) {
            setExpectedInternal(c, exp);
        }
        enforce(c);
    }

    private static void setExpectedInternal(Context c, Set<String> exp) {
        Set<String> a11y = new LinkedHashSet<>(), admins = new LinkedHashSet<>();
        for (String e : exp) {
            String last = e.substring(e.lastIndexOf(' ') + 1);
            ComponentName cn = ComponentName.unflattenFromString(last);
            if (cn == null) continue;
            if (e.startsWith("accessibility service ")) a11y.add(cn.flattenToString());
            if (e.startsWith("device admin ")) admins.add(cn.flattenToString());
        }
        prefs(c).edit()
                .putString(K_EXPECTED, String.join("\n", exp))
                .putString(K_KEEP_A11Y, String.join("\n", a11y))   // the watchdog keeps these on
                .putString(K_KEEP_ADMINS, String.join("\n", admins)) // the tripwire watches these
                .commit();
    }

    /** Expected runtime permissions are granted by policy (and then can't be revoked). */
    static void grantExpectedPermissions(Context c) {
        DevicePolicyManager dpm = dpm(c);
        for (String e : expected(c)) {
            if (!e.startsWith("permission ")) continue;
            String[] parts = e.split(" ");
            if (parts.length < 3 || !isInstalled(c, parts[1])) continue;
            step("grant " + e, () -> dpm.setPermissionGrantState(admin(c), parts[1], parts[2],
                    DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED));
        }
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
    /**
     * What relocking Settings now would start the lockdown for: everything expected that's off,
     * as "App (item)". A service that isn't running is left out: it's reconnected first, and only
     * counts after minutes. Empty when the lockdown is switched off.
     */
    static List<String> relockWarnings(Context c) {
        List<String> out = new ArrayList<>();
        if (!isDeviceOwner(c) || !hasPassword(c) || !isOptOn(c, OPT_LOCKDOWN)) return out;
        for (String i : unmetExpectations(c)) {
            if (i.startsWith("running ")) continue;
            out.add(Limits.label(c, itemPackage(i)) + " (" + itemLabel(i).replaceFirst(" \\(.*\\)$", "") + ")");
        }
        return out;
    }

    private static volatile String shownWarnings;

    /**
     * The watchdog's check, every 3 seconds during a Settings unlock: the countdown notification
     * names what's expected but off, since relocking with it off starts the lockdown.
     */
    static void refreshUnlockWarnings(Context c) {
        if (!isUnlocked(c, Scope.SETTINGS)) {
            shownWarnings = null;
            return;
        }
        List<String> warn = relockWarnings(c);
        String key = String.join("\n", warn);
        if (key.equals(shownWarnings)) return;
        shownWarnings = key;
        Notifier.showUnlocked(c, unlockedUntilWall(c, Scope.SETTINGS),
                isUnlocked(c, Scope.APPS) ? unlockedUntilWall(c, Scope.APPS) : 0, warn);
    }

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
        step("unpauses lost to the restart", () -> checkUnpaused(c));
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
     * Puts back any kept accessibility service (Settings Gate's watchdog and the protected apps')
     * that was switched off. Needs WRITE_SECURE_SETTINGS, granted once over adb at setup.
     * Returns true if it had to change something.
     */
    private static final java.util.Map<String, List<Long>> reAdds = new java.util.HashMap<>();

    private static boolean mayReAdd(String cn, long now) {
        List<Long> times = reAdds.computeIfAbsent(cn, k -> new ArrayList<>());
        times.removeIf(t -> now - t > 60_000);
        if (times.size() >= 3) {
            if (times.size() == 3) Log.w(TAG, "Android keeps switching off " + cn + "; not putting it back for now");
            times.add(now); // logged once per minute
            return false;
        }
        times.add(now);
        return true;
    }

    static synchronized boolean restoreAccessibility(Context c) {
        if (!isDeviceOwner(c) || !hasPassword(c) || !canWriteSecureSettings(c)) return false;
        List<ComponentName> enabled = enabledAccessibility(c);
        List<ComponentName> wanted = new ArrayList<>();
        if (isOptOn(c, OPT_GUARD)) wanted.add(guardComponent(c));
        for (String s : keptAccessibility(c)) {
            ComponentName cn = ComponentName.unflattenFromString(s);
            if (cn != null && isInstalled(c, cn.getPackageName())) wanted.add(cn);
        }
        // Watched services switched off right now. The master value (accessibility_enabled) doesn't
        // count: Android itself writes 0 while services are still binding, as after every restart,
        // and no screen lets a person change it. It's still put back to 1 below.
        Set<String> tampered = new LinkedHashSet<>();
        if (!isUnlocked(c, Scope.SETTINGS)) {
            Set<String> req = required(c);
            for (ComponentName cn : wanted) {
                String item = a11yItem(cn);
                if (req.contains(item) && !enabled.contains(cn) && !rebindingNow(cn)) tampered.add(item);
            }
        }
        List<ComponentName> merged = new ArrayList<>(enabled);
        boolean changed = false;
        long now = SystemClock.elapsedRealtime();
        for (ComponentName cn : wanted) {
            if (!merged.contains(cn)) {
                // If Android itself keeps removing a blocker's service (it can refuse apps from
                // unknown sources), putting it back in a loop would keep rebinding the watchdog too.
                // After three tries in a minute, leave it to the lockdown.
                if (!cn.equals(guardComponent(c)) && !mayReAdd(cn.flattenToString(), now)) continue;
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
        if (!tampered.isEmpty()) onTamper(c, tampered); // switched straight back on, but noted
        return changed;
    }

    // ---- pinning -----------------------------------------------------------------------------

    /** Called when anything gets pinned (screen pinning) or enters lock task mode. */
    static void onPinned(Context c, String pkg) {
        if (!isDeviceOwner(c) || !hasPassword(c) || !isOptOn(c, OPT_PIN_REBOOT)) return;
        if (isUnlocked(c, Scope.SETTINGS) || c.getPackageName().equals(pkg)) return;
        if (restoreSessionActive(c)) return; // our own pinned recovery session
        synchronized (Gate.class) {
            SharedPreferences p = prefs(c);
            p.edit().putInt(K_PIN_EVENTS, p.getInt(K_PIN_EVENTS, 0) + 1)
                    .putString(K_LAST_PIN, System.currentTimeMillis() + " " + pkg).commit();
        }
        Log.w(TAG, "pinned while locked: " + pkg + " - restarting");
        forceRestart(c);
    }

    // ---- calls and forced restarts -----------------------------------------------------------

    /** Ends a ringing or ongoing call (not an emergency call: Android refuses). */
    static boolean endCalls(Context c) {
        try {
            TelecomManager tm = c.getSystemService(TelecomManager.class);
            if (tm != null && tm.isInCall()) {
                boolean ended = tm.endCall();
                Log.w(TAG, "ended a call: " + ended);
                return ended;
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "can't end calls", e);
        }
        return false;
    }

    private static boolean callIdle(Context c) {
        try {
            TelephonyManager t = c.getSystemService(TelephonyManager.class);
            return t == null || t.getCallState() == TelephonyManager.CALL_STATE_IDLE;
        } catch (RuntimeException e) {
            return true;
        }
    }

    private static final java.util.concurrent.atomic.AtomicBoolean restarting =
            new java.util.concurrent.atomic.AtomicBoolean();

    /**
     * Restarts the phone. Android won't restart a phone during a call, so any call is ended
     * first; an emergency call can't be ended, so then the restart waits for it to finish.
     */
    static void forceRestart(Context c) {
        if (!restarting.compareAndSet(false, true)) return;
        Context app = c.getApplicationContext();
        new Thread(() -> {
            // An unpause from the last few seconds (the lockdown just released) isn't written down
            // yet; give Android the moment it needs, so the restart doesn't bring the pause back.
            long settle = unpauseSettleLeft();
            if (settle > 0) SystemClock.sleep(settle);
            long until = SystemClock.elapsedRealtime() + 60 * 60_000L;
            boolean screenLocked = false;
            while (SystemClock.elapsedRealtime() < until) {
                endCalls(app);
                for (int i = 0; i < 16 && !callIdle(app); i++) SystemClock.sleep(500);
                try {
                    dpm(app).reboot(admin(app));
                    return;
                } catch (RuntimeException e) {
                    Log.w(TAG, "restart refused, retrying", e);
                    if (!screenLocked && callIdle(app)) {
                        screenLocked = true;
                        step("lock screen", () -> dpm(app).lockNow());
                    }
                }
                SystemClock.sleep(5000);
            }
            restarting.set(false);
        }, "forced-restart").start();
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
        Set<String> fresh = new LinkedHashSet<>();
        synchronized (Gate.class) {
            Set<String> active = activeAdminsOf(c, protectedPackages(c));
            Set<String> missing = new LinkedHashSet<>();
            for (String k : keptAdmins(c)) {
                ComponentName cn = ComponentName.unflattenFromString(k);
                if (cn != null && isInstalled(c, cn.getPackageName()) && !active.contains(k)) missing.add(k);
            }
            // Report each switch-off once; it's reported again only after it was back on.
            Set<String> reported = new LinkedHashSet<>(lines(prefs(c).getString(K_ADMIN_REPORTED, "")));
            if (!isUnlocked(c, Scope.SETTINGS)) {
                for (String m : missing) if (!reported.contains(m)) fresh.add(m);
            }
            SharedPreferences.Editor e = prefs(c).edit()
                    .putString(K_ADMIN_REPORTED, String.join("\n", missing));
            if (!fresh.isEmpty()) {
                e.putString(K_LAST_ADMIN_OFF, System.currentTimeMillis() + " " + String.join(", ", fresh));
            }
            e.commit();
        }
        if (fresh.isEmpty() || !isOptOn(c, OPT_ADMIN_TRIP)) return;
        Log.w(TAG, "device admin switched off while locked: " + fresh + " - restarting");
        forceRestart(c);
    }

    static synchronized String lastAdminOffEvent(Context c) {
        return prefs(c).getString(K_LAST_ADMIN_OFF, null);
    }

    // ---- tamper lockdown ---------------------------------------------------------------------

    private static List<String> lines(String s) {
        List<String> out = new ArrayList<>();
        if (s == null) return out;
        for (String l : s.split("\n")) if (!l.trim().isEmpty()) out.add(l.trim());
        return out;
    }

    private static boolean opAllowed(AppOpsManager ops, PackageManager pm, String op, int uid,
            String pkg, String permission) {
        int mode = ops.unsafeCheckOpNoThrow(op, uid, pkg);
        if (mode == AppOpsManager.MODE_ALLOWED || mode == AppOpsManager.MODE_FOREGROUND) return true;
        return mode == AppOpsManager.MODE_DEFAULT
                && pm.checkPermission(permission, pkg) == PackageManager.PERMISSION_GRANTED;
    }

    private static String a11yItem(ComponentName cn) {
        return "accessibility service " + cn.flattenToShortString();
    }

    /** Expected: the service is connected to Android, not only switched on (2.9). */
    static String runningItem(ComponentName cn) {
        return "running " + cn.flattenToShortString();
    }

    /**
     * Accessibility services connected right now. Android builds this list from the services it
     * has bound, so one that is switched on but asleep, frozen, crashed or killed is missing.
     */
    static List<ComponentName> boundAccessibility(Context c) {
        List<ComponentName> out = new ArrayList<>();
        try {
            AccessibilityManager am = c.getSystemService(AccessibilityManager.class);
            if (am == null) return out;
            for (AccessibilityServiceInfo i
                    : am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)) {
                if (i.getResolveInfo() == null || i.getResolveInfo().serviceInfo == null) continue;
                out.add(new ComponentName(i.getResolveInfo().serviceInfo.packageName,
                        i.getResolveInfo().serviceInfo.name));
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "can't read running accessibility services", e);
        }
        return out;
    }

    /** Components being switched off and on by Settings Gate itself (not tampering), until when. */
    private static final java.util.Map<String, Long> rebinding = new java.util.concurrent.ConcurrentHashMap<>();

    private static boolean rebindingNow(ComponentName cn) {
        Long until = rebinding.get(cn.flattenToString());
        return until != null && SystemClock.elapsedRealtime() < until;
    }

    /**
     * Wakes a service that is switched on but not running: switches it off and on again, which
     * makes Android bind it (and start its app) afresh. Nothing shows on screen.
     */
    static void rebindAccessibility(Context c, ComponentName cn) {
        if (!canWriteSecureSettings(c)) return;
        new Thread(() -> {
            rebinding.put(cn.flattenToString(), SystemClock.elapsedRealtime() + 10_000);
            ContentResolver cr = c.getContentResolver();
            try {
                List<String> without = new ArrayList<>();
                for (ComponentName e : enabledAccessibility(c)) if (!e.equals(cn)) without.add(e.flattenToString());
                Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, String.join(":", without));
                SystemClock.sleep(700);
                List<String> with = new ArrayList<>();
                for (ComponentName e : enabledAccessibility(c)) with.add(e.flattenToString());
                if (!with.contains(cn.flattenToString())) with.add(cn.flattenToString());
                Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, String.join(":", with));
                Log.w(TAG, "reconnected " + cn.flattenToShortString());
            } catch (SecurityException e) {
                Log.e(TAG, "can't reconnect " + cn, e);
            }
        }, "rebind").start();
    }

    /**
     * What protected apps (and the watchdog) hold right now that matters for blocking: accessibility
     * services, device admins, notification access, display over other apps, usage access,
     * unrestricted battery and runtime permissions. One readable line per item.
     */
    static Set<String> currentWatch(Context c) {
        return currentWatch(c, protectedPackages(c));
    }

    /** The same, for any packages (e.g. ones about to be protected). */
    static Set<String> currentWatch(Context c, List<String> pkgs) {
        Set<String> out = new LinkedHashSet<>();
        if (batteryExempt(c, c.getPackageName())) out.add("unrestricted battery " + c.getPackageName());
        List<String> prot = new ArrayList<>();
        for (String p : pkgs) if (isInstalled(c, p)) prot.add(p);
        ContentResolver cr = c.getContentResolver();
        // The enabled list only: Android sets the master value to 0 while services bind (see above).
        for (ComponentName cn : enabledAccessibility(c)) {
            if (cn.equals(guardComponent(c)) || prot.contains(cn.getPackageName())) {
                out.add(a11yItem(cn));
            }
        }
        for (ComponentName cn : boundAccessibility(c)) {
            if (prot.contains(cn.getPackageName())) out.add(runningItem(cn));
        }
        for (String a : activeAdminsOf(c, prot)) {
            ComponentName cn = ComponentName.unflattenFromString(a);
            out.add("device admin " + (cn == null ? a : cn.flattenToShortString()));
        }
        try {
            for (String part : TextUtils.split(String.valueOf(
                    Settings.Secure.getString(cr, "enabled_notification_listeners")), ":")) {
                ComponentName cn = ComponentName.unflattenFromString(part);
                if (cn != null && prot.contains(cn.getPackageName())) {
                    out.add("notification access " + cn.flattenToShortString());
                }
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "can't read notification access", e);
        }
        PackageManager pm = c.getPackageManager();
        AppOpsManager ops = c.getSystemService(AppOpsManager.class);
        PowerManager power = c.getSystemService(PowerManager.class);
        // On Android 13 and later a phone with a device owner counts as company-owned, and Android
        // switches "Remove permissions / pause app activity if unused" off for every app there. The
        // per-app setting it then ignores can still say otherwise.
        boolean unusedLockedOff = Build.VERSION.SDK_INT >= 33 && isDeviceOwner(c);
        // Apps Settings Gate pauses itself (lockdown, limits, its list) don't count as paused by someone else.
        Set<String> ours = getSet(c, K_LOCKDOWN_SUSPENDED);
        ours.addAll(getSet(c, Limits.K_SUSPENDED));
        ours.addAll(guardedPackages(c));
        for (String p : prot) {
            try {
                // Digital Wellbeing's Focus mode and app timers, and the launcher's Pause app,
                // suspend the app: it can't open its screens and its notifications are hidden.
                try {
                    if (ours.contains(p) || !pm.isPackageSuspended(p)) out.add("not paused " + p);
                } catch (PackageManager.NameNotFoundException e) {
                    Log.w(TAG, "can't read whether " + p + " is paused", e);
                }
                PackageInfo pi = pm.getPackageInfo(p, PackageManager.GET_PERMISSIONS
                        | PackageManager.MATCH_DIRECT_BOOT_AWARE
                        | PackageManager.MATCH_DIRECT_BOOT_UNAWARE);
                int uid = pi.applicationInfo.uid;
                if (opAllowed(ops, pm, AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW, uid, p,
                        Manifest.permission.SYSTEM_ALERT_WINDOW)) {
                    out.add("display over other apps " + p);
                }
                if (opAllowed(ops, pm, AppOpsManager.OPSTR_GET_USAGE_STATS, uid, p,
                        Manifest.permission.PACKAGE_USAGE_STATS)) {
                    out.add("usage access " + p);
                }
                if (power != null && power.isIgnoringBatteryOptimizations(p)) {
                    out.add("unrestricted battery " + p);
                }
                if (opAllowed(ops, pm, OP_EXACT_ALARM, uid, p, Manifest.permission.SCHEDULE_EXACT_ALARM)) {
                    out.add("exact alarms " + p);
                }
                if (opAllowed(ops, pm, OP_WRITE_SETTINGS, uid, p, Manifest.permission.WRITE_SETTINGS)) {
                    out.add("modify system settings " + p);
                }
                try {
                    // "Remove permissions / pause app activity if unused" switched off = ignored.
                    if (unusedLockedOff
                            || ops.unsafeCheckOpNoThrow(OP_AUTO_REVOKE, uid, p) == AppOpsManager.MODE_IGNORED) {
                        out.add("keeps permissions if unused " + p);
                    }
                } catch (RuntimeException e) {
                    Log.w(TAG, "can't read the unused-app setting of " + p, e);
                }
                if (pi.requestedPermissions != null) {
                    for (int i = 0; i < pi.requestedPermissions.length; i++) {
                        String perm = pi.requestedPermissions[i];
                        if ((pi.requestedPermissionsFlags[i]
                                & PackageInfo.REQUESTED_PERMISSION_GRANTED) == 0) continue;
                        try {
                            PermissionInfo info = pm.getPermissionInfo(perm, 0);
                            if (info.getProtection() == PermissionInfo.PROTECTION_DANGEROUS) {
                                out.add("permission " + p + " " + perm);
                            }
                        } catch (PackageManager.NameNotFoundException ignored) {
                        }
                    }
                }
            } catch (PackageManager.NameNotFoundException | RuntimeException e) {
                Log.w(TAG, "watch " + p, e);
            }
        }
        return out;
    }

    /**
     * While Settings is locked, any expected item that is off starts the tamper lockdown (if
     * switched on). While Settings is unlocked nothing is enforced.
     */
    /** What the last enforce() applied: whether Settings and app installs were unlocked. */
    private static volatile boolean appliedSettingsOpen, appliedAppsOpen;

    /**
     * The watchdog's check, every 3 seconds: an unlock that has ended re-applies the rules now,
     * not only when the relock alarm fires. Samsung can hold back a sleeping app's alarms.
     */
    static void relockIfEnded(Context c) {
        if (prefs(c).contains(K_BATTERY_LIFT) && batteryLift(c) == null) endBatteryLift(c);
        if ((appliedSettingsOpen && !isUnlocked(c, Scope.SETTINGS))
                || (appliedAppsOpen && !isUnlocked(c, Scope.APPS))) {
            Log.i(TAG, "an unlock ended: re-applying the rules");
            enforce(c);
        }
    }

    static final long BATTERY_LIFT_MS = 3 * 60_000L;

    /** The protected app the battery helper has taken off the no-user-control list, or null. */
    static String batteryLift(Context c) {
        String v = prefs(c).getString(K_BATTERY_LIFT, "");
        int sp = v.indexOf(' ');
        if (sp <= 0) return null;
        try {
            if (SystemClock.elapsedRealtime() >= Long.parseLong(v.substring(sp + 1))) return null;
        } catch (NumberFormatException e) {
            return null;
        }
        return isUnlocked(c, Scope.SETTINGS) ? v.substring(0, sp) : null;
    }

    /**
     * Battery helper (2.9.2), during a Settings unlock only: takes {@code pkg} off the
     * no-user-control list for up to 3 minutes so its Battery page can be set to Unrestricted.
     */
    static boolean startBatteryLift(Context c, String pkg) {
        if (!isDeviceOwner(c) || !isUnlocked(c, Scope.SETTINGS) || !protectedPackages(c).contains(pkg)) {
            return false;
        }
        prefs(c).edit().putString(K_BATTERY_LIFT, pkg + " " + (SystemClock.elapsedRealtime() + BATTERY_LIFT_MS))
                .commit();
        step("battery helper lift", () -> protectApps(c));
        Log.i(TAG, "battery helper: " + pkg + " off the no-user-control list for up to 3 minutes");
        return true;
    }

    /** Puts the app back on the no-user-control list. */
    static void endBatteryLift(Context c) {
        if (!prefs(c).contains(K_BATTERY_LIFT)) return;
        prefs(c).edit().remove(K_BATTERY_LIFT).commit();
        if (isDeviceOwner(c) && hasPassword(c)) step("battery helper end", () -> protectApps(c));
        Log.i(TAG, "battery helper: back on the no-user-control list");
    }

    /** The app's device-admin component, if it has one (active or not). */
    static ComponentName adminOf(Context c, String pkg) {
        for (String item : candidates(c, pkg)) {
            if (item.startsWith("device admin ")) {
                return ComponentName.unflattenFromString(item.substring("device admin ".length()));
            }
        }
        return null;
    }

    private static long lastBatteryLook;

    /**
     * Auto-expect (2.9.2): a protected app, or Settings Gate itself, that becomes exempt from
     * battery optimisation gets "Battery: exempt" ticked, so losing the exemption while Settings
     * is locked starts the lockdown. Each app is ticked once per exemption: unticking it in Admin
     * options sticks until it loses the exemption and gets it again.
     */
    static void autoExpectBattery(Context c) {
        long now = SystemClock.elapsedRealtime();
        synchronized (Gate.class) {
            if (lastBatteryLook != 0 && now - lastBatteryLook < 30_000) return;
            lastBatteryLook = now;
        }
        if (!isDeviceOwner(c) || !hasPassword(c)) return;
        List<String> pkgs = new ArrayList<>();
        pkgs.add(c.getPackageName());
        for (String p : protectedPackages(c)) if (isInstalled(c, p)) pkgs.add(p);
        synchronized (Gate.class) {
            Set<String> seen = new LinkedHashSet<>(lines(prefs(c).getString(K_BATTERY_SEEN, "")));
            Set<String> exp = new LinkedHashSet<>(expected(c));
            boolean seenChanged = false, expChanged = false;
            for (String p : pkgs) {
                String item = "unrestricted battery " + p;
                if (batteryExempt(c, p)) {
                    if (seen.add(p)) {
                        seenChanged = true;
                        if (exp.add(item)) {
                            expChanged = true;
                            BlockerLog.add(c, Limits.label(c, p) + ": exempt from battery optimisation, now "
                                    + "expected (losing it while Settings is locked starts the lockdown)");
                        }
                    }
                } else if (!exp.contains(item) && seen.remove(p)) {
                    seenChanged = true;
                }
            }
            seen.retainAll(pkgs);
            if (expChanged) setExpectedInternal(c, exp);
            if (seenChanged || expChanged) {
                prefs(c).edit().putString(K_BATTERY_SEEN, String.join("\n", seen)).apply();
            }
        }
    }

    static void checkWatch(Context c) {
        autoExpectBattery(c);
        if (!isDeviceOwner(c) || !hasPassword(c) || isUnlocked(c, Scope.SETTINGS)) {
            synchronized (Gate.class) {
                offSince.clear();
                backSince.clear();
                reconnects.clear();
            }
            return;
        }
        List<String> missing = unmetExpectations(c);
        // Only what stays off for a few seconds counts: while an app is being updated Android
        // briefly reports it as missing, which must not start a lockdown. A service that isn't
        // running gets longer (restarts and updates rebind slowly), and is reconnected twice
        // first. It only counts as back once it has kept running for a while, so a service
        // that crashes and restarts over and over doesn't keep resetting the clock.
        Set<String> confirmed = new LinkedHashSet<>();
        List<String> reconnect = new ArrayList<>();
        long now = SystemClock.elapsedRealtime();
        synchronized (Gate.class) {
            for (String k : new ArrayList<>(offSince.keySet())) {
                if (missing.contains(k)) {
                    backSince.remove(k);
                    continue;
                }
                if (k.startsWith("running ")) {
                    Long back = backSince.get(k);
                    if (back == null) { backSince.put(k, now); continue; }
                    if (now - back < RUNNING_BACK_MS) continue;
                }
                offSince.remove(k);
                backSince.remove(k);
                reconnects.remove(k);
            }
            for (String m : missing) {
                Long since = offSince.get(m);
                if (since == null) { offSince.put(m, now); continue; }
                long off = now - since;
                if (m.startsWith("running ")) {
                    int done = reconnects.getOrDefault(m, 0);
                    if (done < RECONNECT_AT_MS.length && off >= RECONNECT_AT_MS[done]) {
                        reconnects.put(m, done + 1);
                        reconnect.add(m);
                    }
                    if (off >= RUNNING_CONFIRM_MS) confirmed.add(m);
                } else if (off >= WATCH_CONFIRM_MS) {
                    confirmed.add(m);
                }
            }
        }
        for (String m : reconnect) {
            ComponentName cn = ComponentName.unflattenFromString(m.substring(m.lastIndexOf(' ') + 1));
            if (cn == null) continue;
            BlockerLog.add(c, Limits.label(c, cn.getPackageName()) + ": not running, reconnecting it");
            rebindAccessibility(c, cn);
        }
        if (!confirmed.isEmpty()) onTamper(c, confirmed);
    }

    /** How long something expected must stay off before the lockdown starts. */
    static final long WATCH_CONFIRM_MS = 8000;
    /** A service not running: reconnected at these times, lockdown after RUNNING_CONFIRM_MS. */
    static final long[] RECONNECT_AT_MS = {30_000, 100_000};
    static final long RUNNING_CONFIRM_MS = 180_000;
    /** How long a service must keep running to count as back. */
    static final long RUNNING_BACK_MS = 30_000;
    private static final java.util.Map<String, Long> offSince = new java.util.HashMap<>();
    private static final java.util.Map<String, Long> backSince = new java.util.HashMap<>();
    private static final java.util.Map<String, Integer> reconnects = new java.util.HashMap<>();

    /** Something watched went missing while Settings was locked. */
    static void onTamper(Context c, Set<String> missing) {
        if (!isOptOn(c, OPT_LOCKDOWN)) return;
        synchronized (Gate.class) {
            List<String> ld = lines(prefs(c).getString(K_LOCKDOWN, ""));
            boolean was = !ld.isEmpty();
            if (ld.isEmpty()) ld.add(String.valueOf(System.currentTimeMillis()));
            boolean added = false;
            for (String m : missing) if (!ld.contains(m)) { ld.add(m); added = true; }
            if (was && !added) return; // already locked down for these
            Log.w(TAG, "off while locked: " + missing);
            prefs(c).edit().putString(K_LOCKDOWN, String.join("\n", ld)).commit();
        }
        step("lockdown", () -> applyLockdown(c, true));
        step("end calls", () -> endCalls(c));
        step("lockdown notice", () -> Notifier.showLockdown(c, lockdownItems(c)));
    }

    // ---- restore session: lockdown recovery without the password ------------------------------

    static synchronized boolean restoreSessionActive(Context c) {
        SharedPreferences p = prefs(c);
        // No time limit: it lasts until everything is back on (then the phone restarts), until
        // Leave is tapped, or until the phone restarts for any other reason.
        return p.contains(K_RESTORE_BOOT) && p.getInt(K_RESTORE_BOOT, Integer.MIN_VALUE) == bootCount(c);
    }

    /** Packages reachable during a restore session. */
    static String[] restorePackages(Context c) {
        Set<String> s = new LinkedHashSet<>();
        s.add(c.getPackageName());
        s.add("com.android.settings");
        for (String p : protectedPackages(c)) if (isInstalled(c, p)) s.add(p);
        // Where a paused app is unpaused (Focus mode off, app timer deleted).
        for (String p : WELLBEING) if (isInstalled(c, p)) s.add(p);
        return s.toArray(new String[0]);
    }

    /**
     * Opens a session, pinned by the device owner, in which only Settings and the
     * protected apps can be used, so the missing permissions can be switched back on without
     * the password. Settings search and every other app stay out of reach.
     */
    static boolean startRestoreSession(Context c) {
        if (!inLockdown(c)) return false;
        synchronized (Gate.class) {
            prefs(c).edit().putInt(K_RESTORE_BOOT, bootCount(c)).commit();
        }
        DevicePolicyManager dpm = dpm(c);
        step("lock task packages", () -> dpm.setLockTaskPackages(admin(c), restorePackages(c)));
        step("lock task features", () -> dpm.setLockTaskFeatures(admin(c),
                DevicePolicyManager.LOCK_TASK_FEATURE_GLOBAL_ACTIONS));
        // Unpause the list (Digital Wellbeing, and on Android 14 and earlier Settings).
        step("unpause listed apps", () -> {
            synchronized (Gate.class) {
                applySuspension(c, false);
            }
        });
        return true;
    }

    static void endRestoreSession(Context c) {
        synchronized (Gate.class) {
            prefs(c).edit().remove(K_RESTORE_BOOT).commit();
        }
        // Emptying the list ends the pinned session.
        step("clear lock task packages", () -> dpm(c).setLockTaskPackages(admin(c), new String[0]));
        step("pause listed apps", () -> {
            synchronized (Gate.class) {
                if (!isUnlocked(c, Scope.SETTINGS)) applySuspension(c, true);
            }
        });
    }

    /** Ends a restore session whose time is up (the pinned Settings session closes). */
    static void expireRestoreSession(Context c) {
        boolean stale;
        synchronized (Gate.class) {
            stale = prefs(c).contains(K_RESTORE_BOOT) && !restoreSessionActive(c);
        }
        if (stale) endRestoreSession(c);
    }

    /** All switched back on during a restore session: end the lockdown and restart. */
    static boolean checkRestoreComplete(Context c) {
        if (!restoreSessionActive(c) || !inLockdown(c)) return false;
        if (!lockdownStillMissing(c).isEmpty()) return false;
        Log.w(TAG, "everything restored - ending the lockdown and restarting");
        releaseLockdown(c);
        endRestoreSession(c);
        forceRestart(c);
        return true;
    }

    static synchronized boolean inLockdown(Context c) {
        return !lines(prefs(c).getString(K_LOCKDOWN, "")).isEmpty();
    }

    static synchronized long lockdownSince(Context c) {
        List<String> ld = lines(prefs(c).getString(K_LOCKDOWN, ""));
        try {
            return ld.isEmpty() ? 0 : Long.parseLong(ld.get(0));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** What was switched off (to start or extend the lockdown). */
    static synchronized List<String> lockdownItems(Context c) {
        List<String> ld = lines(prefs(c).getString(K_LOCKDOWN, ""));
        return ld.isEmpty() ? ld : new ArrayList<>(ld.subList(1, ld.size()));
    }

    /** What still has to be switched on before the lockdown can end: every unmet expectation. */
    static List<String> lockdownStillMissing(Context c) {
        return unmetExpectations(c);
    }

    /**
     * Ends the lockdown. If something expected is still off (the password holder chose
     * Release anyway), it is no longer expected, or the lockdown would start again at once.
     */
    static void releaseLockdown(Context c) {
        synchronized (Gate.class) {
            Set<String> exp = new LinkedHashSet<>(expected(c));
            exp.removeAll(unmetExpectations(c));
            setExpectedInternal(c, exp);
            prefs(c).edit().remove(K_LOCKDOWN).commit();
        }
        step("release lockdown", () -> applyLockdown(c, false));
        step("lockdown notice", () -> Notifier.cancelLockdown(c));
    }

    /** Every app with a launcher icon, minus Settings Gate, protected apps and the paused list. */
    private static Set<String> lockdownTargets(Context c) {
        Set<String> out = new LinkedHashSet<>();
        Intent launcher = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        for (android.content.pm.ResolveInfo ri : c.getPackageManager().queryIntentActivities(
                launcher, PackageManager.MATCH_ALL)) {
            out.add(ri.activityInfo.packageName);
        }
        out.remove(c.getPackageName());
        out.removeAll(protectedPackages(c));
        out.removeAll(guardedPackages(c)); // Settings stays usable, to put things back on
        return out;
    }

    /**
     * Lockdown on: every other app is paused (Android refuses a few, such as the phone app and
     * the home screen) and calls and texts are blocked except emergency calls.
     */
    static void applyLockdown(Context c, boolean on) {
        DevicePolicyManager dpm = dpm(c);
        ComponentName admin = admin(c);
        for (String r : LOCKDOWN_RULES) {
            step("lockdown rule " + r, () -> {
                if (on) dpm.addUserRestriction(admin, r);
                else dpm.clearUserRestriction(admin, r);
            });
        }
        synchronized (Gate.class) {
            Set<String> ours = getSet(c, K_LOCKDOWN_SUSPENDED);
            if (on) {
                // Every target each time, not only new ones: Android keeps a new pause in memory
                // for several seconds before writing it down, so a forced restart straight after
                // the lockdown starts can lose it. Pausing an app that's already paused changes nothing.
                Set<String> want = lockdownTargets(c);
                if (!want.isEmpty()) {
                    String[] failed = dpm.setPackagesSuspended(admin, want.toArray(new String[0]), true);
                    Set<String> f = new LinkedHashSet<>();
                    if (failed != null) Collections.addAll(f, failed);
                    for (String p : want) if (!f.contains(p)) ours.add(p);
                }
            } else if (!ours.isEmpty()) {
                Set<String> release = new LinkedHashSet<>(ours);
                release.removeAll(heldByOthers(c, K_LOCKDOWN_SUSPENDED)); // e.g. out of time today
                String[] stuck = release.isEmpty() ? null
                        : dpm.setPackagesSuspended(admin, release.toArray(new String[0]), false);
                ours.clear();
                if (stuck != null) Collections.addAll(ours, stuck);
                release.removeAll(ours);
                noteUnpaused(c, release);
            }
            putSet(c, K_LOCKDOWN_SUSPENDED, ours);
        }
    }

    // ---- suspension (works on Android 14 and earlier) ----------------------------------------

    static Set<String> getSet(Context c, String key) {
        return new LinkedHashSet<>(parsePackages(prefs(c).getString(key, "")));
    }

    static void putSet(Context c, String key, Set<String> set) {
        prefs(c).edit().putString(key, String.join("\n", set)).commit();
    }

    /**
     * Apps Settings Gate pauses for other reasons than {@code key} (the list paused while Settings
     * is locked, the lockdown, daily limits), which must stay paused when {@code key}'s are released.
     */
    static Set<String> heldByOthers(Context c, String key) {
        Set<String> out = new LinkedHashSet<>();
        for (String k : new String[] {K_SUSPENDED, K_LOCKDOWN_SUSPENDED, Limits.K_SUSPENDED, Sites.K_SUSPENDED}) {
            if (!k.equals(key)) out.addAll(getSet(c, k));
        }
        return out;
    }

    // ---- unpauses that a restart could undo ----------------------------------------------------

    private static final String K_UNPAUSED = "unpaused_recently";
    private static final String K_UNPAUSED_BOOT = "unpaused_boot";
    private static final String K_UNPAUSED_AT = "unpaused_at";
    /** How long an unpause is kept in mind: Android writes it down within about 10 seconds. */
    private static final long UNPAUSE_SETTLE_MS = 60_000;
    private static volatile long lastUnpause;

    /**
     * Android keeps a lifted pause in memory for several seconds before writing it down, so a
     * restart straight after one (a finished restore session restarts the phone at once) can bring
     * the pause back after the restart, with nothing left that knows to lift it. Remembers what was
     * unpaused until it has had time to stick; {@link #checkUnpaused} lifts it again if needed.
     */
    static synchronized void noteUnpaused(Context c, Collection<String> pkgs) {
        if (pkgs == null || pkgs.isEmpty()) return;
        Set<String> s = getSet(c, K_UNPAUSED);
        s.addAll(pkgs);
        putSet(c, K_UNPAUSED, s);
        lastUnpause = SystemClock.elapsedRealtime();
        prefs(c).edit().putInt(K_UNPAUSED_BOOT, bootCount(c)).putLong(K_UNPAUSED_AT, lastUnpause).commit();
    }

    /**
     * After a restart, unpauses again any recently unpaused app that came back paused and that
     * nothing (the lockdown, Pause apps, a daily limit) wants paused now. At boot and every few seconds.
     */
    static void checkUnpaused(Context c) {
        List<String> back = new ArrayList<>();
        synchronized (Gate.class) {
            Set<String> s = getSet(c, K_UNPAUSED);
            if (s.isEmpty()) return;
            SharedPreferences p = prefs(c);
            long now = SystemClock.elapsedRealtime();
            int boot = bootCount(c);
            if (boot != -1 && p.getInt(K_UNPAUSED_BOOT, Integer.MIN_VALUE) == boot) {
                if (now - p.getLong(K_UNPAUSED_AT, 0) >= UNPAUSE_SETTLE_MS) putSet(c, K_UNPAUSED, new LinkedHashSet<>());
                return;
            }
            if (!isDeviceOwner(c)) {
                putSet(c, K_UNPAUSED, new LinkedHashSet<>());
                return;
            }
            Set<String> held = heldByOthers(c, "");
            DevicePolicyManager dpm = dpm(c);
            ComponentName admin = admin(c);
            for (String pkg : s) {
                if (held.contains(pkg)) continue;
                try {
                    if (dpm.isPackageSuspended(admin, pkg)) back.add(pkg);
                } catch (PackageManager.NameNotFoundException | RuntimeException ignored) {
                }
            }
            if (!back.isEmpty()) {
                try {
                    dpm.setPackagesSuspended(admin, back.toArray(new String[0]), false);
                } catch (RuntimeException e) {
                    Log.w(TAG, "unpause after restart failed", e);
                }
            }
            // Kept for another minute in this boot, in case this unpause is lost to a restart too.
            lastUnpause = now;
            p.edit().putInt(K_UNPAUSED_BOOT, boot).putLong(K_UNPAUSED_AT, now).commit();
        }
        if (!back.isEmpty()) {
            Log.w(TAG, "the restart brought back the pause on " + back + "; unpaused again");
        }
    }

    /** How long to hold a forced restart so a fresh unpause is written down first. */
    static long unpauseSettleLeft() {
        long t = lastUnpause;
        return t == 0 ? 0 : Math.max(0, t + 12_000 - SystemClock.elapsedRealtime());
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
        ours.removeAll(release);
        release.removeAll(heldByOthers(c, K_SUSPENDED));
        if (!release.isEmpty()) {
            String[] stuck = dpm.setPackagesSuspended(admin, release.toArray(new String[0]), false);
            if (stuck != null) Collections.addAll(ours, stuck);
            release.removeAll(ours);
            noteUnpaused(c, release);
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
        if (!isDeviceOwner(c) || !hasPassword(c)) return;
        step("upgrade", () -> migrate(c));
        step("daily limits", () -> Limits.enforce(c));
        boolean settingsOpen = isUnlocked(c, Scope.SETTINGS);
        boolean appsOpen = isUnlocked(c, Scope.APPS);
        appliedSettingsOpen = settingsOpen;
        appliedAppsOpen = appsOpen;
        if (!settingsOpen) clearWindow(c, Scope.SETTINGS);
        if (!appsOpen) clearWindow(c, Scope.APPS);

        // Not during a restore session: Digital Wellbeing (listed) must open to unpause an app.
        boolean restoring = restoreSessionActive(c);
        step("suspension", () -> applySuspension(c, !settingsOpen && !restoring));
        if (!settingsOpen && !restoreSessionActive(c)) {
            if (prefs(c).contains(K_RESTORE_BOOT)) step("restore session over", () -> endRestoreSession(c));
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
        step("new apps", () -> Installs.apply(c));
        step("settings rules", () -> applyRules(c, SETTINGS_RULES, !settingsOpen));
        step("protected apps", () -> protectApps(c));
        step("blocked sites", () -> Sites.apply(c));
        step("accessibility", () -> restoreAccessibility(c));
        step("expected permissions", () -> grantExpectedPermissions(c));
        step("watch", () -> checkWatch(c));
        step("admin tripwire", () -> checkAdmins(c));
        step("lockdown", () -> {
            if (inLockdown(c)) {
                applyLockdown(c, true);
                endCalls(c);
            }
        });
        step("timers", () -> {
            scheduleRelock(c);
            if (settingsOpen || appsOpen) {
                List<String> warn = settingsOpen ? relockWarnings(c) : new ArrayList<>();
                shownWarnings = settingsOpen ? String.join("\n", warn) : null;
                Notifier.showUnlocked(c, settingsOpen ? unlockedUntilWall(c, Scope.SETTINGS) : 0,
                        appsOpen ? unlockedUntilWall(c, Scope.APPS) : 0, warn);
            } else {
                Notifier.cancel(c);
            }
        });
        step("backup job", () -> EnforceJob.schedule(c));
    }

    /**
     * One-time upgrade steps. 2.6: Digital Wellbeing joins a saved list, and protected apps that
     * aren't paused right now are expected to stay that way. 2.9: see migrate29.
     */
    private static void migrate(Context c) {
        SharedPreferences p = prefs(c);
        int from = p.getInt(K_MIGRATED, 0);
        if (from >= 29) return;
        if (from >= 26) {
            migrate29(c);
            return;
        }
        SharedPreferences.Editor e = p.edit();
        if (p.contains(K_PACKAGES)) {
            List<String> g = guardedPackages(c);
            for (String w : WELLBEING) if (!g.contains(w)) g.add(w);
            e.putString(K_PACKAGES, String.join("\n", g));
        }
        e.putInt(K_MIGRATED, 26).commit();
        List<String> prot = protectedPackages(c);
        if (prot.isEmpty()) return;
        Set<String> cur = currentWatch(c, prot);
        Set<String> exp = new LinkedHashSet<>(expected(c));
        for (String pkg : prot) if (cur.contains("not paused " + pkg)) exp.add("not paused " + pkg);
        setExpectedInternal(c, exp);
        migrate29(c);
    }

    /** 2.9: nothing to change (Running is offered, unticked). */
    private static void migrate29(Context c) {
        prefs(c).edit().putInt(K_MIGRATED, 29).commit();
    }

    // ---- reset protection (enterprise factory reset protection) ------------------------------

    static boolean resetProtectionSupported(Context c) {
        if (Build.VERSION.SDK_INT < 30) return false;
        try {
            // Throws UnsupportedOperationException where the phone has no reset-protection storage.
            dpm(c).getFactoryResetProtectionPolicy(admin(c));
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** The Google account IDs that can set the phone up after a recovery-mode reset. */
    static List<String> resetProtectionAccounts(Context c) {
        if (!resetProtectionSupported(c)) return new ArrayList<>();
        try {
            android.app.admin.FactoryResetProtectionPolicy p =
                    dpm(c).getFactoryResetProtectionPolicy(admin(c));
            if (p == null || !p.isFactoryResetProtectionEnabled()) return new ArrayList<>();
            return new ArrayList<>(p.getFactoryResetProtectionAccounts());
        } catch (RuntimeException e) {
            Log.w(TAG, "can't read reset protection", e);
            return new ArrayList<>();
        }
    }

    static final java.util.regex.Pattern ACCOUNT_ID = java.util.regex.Pattern.compile("[0-9]{6,32}");

    /**
     * Sets the accounts (an empty list switches reset protection off). Returns an error message,
     * or null when Android accepted it.
     */
    static String setResetProtection(Context c, List<String> ids) {
        if (!resetProtectionSupported(c)) {
            return "This phone doesn't let apps set reset protection.";
        }
        for (String id : ids) {
            if (!ACCOUNT_ID.matcher(id).matches()) {
                return "Not a Google account ID: " + id + ". It's a long number (see the guide).";
            }
        }
        try {
            dpm(c).setFactoryResetProtectionPolicy(admin(c), ids.isEmpty() ? null
                    : new android.app.admin.FactoryResetProtectionPolicy.Builder()
                            .setFactoryResetProtectionAccounts(ids)
                            .setFactoryResetProtectionEnabled(true)
                            .build());
        } catch (RuntimeException e) {
            return "Android refused: " + e.getMessage();
        }
        // Google Play services keeps the list the setup wizard checks after a reset.
        step("tell Play services", () -> c.sendBroadcast(new Intent(ACTION_FRP_CONFIG_CHANGED).setPackage(GMS)));
        return null;
    }

    private static void applyRules(Context c, String[] rules, boolean lockedNow) {
        DevicePolicyManager dpm = dpm(c);
        ComponentName admin = admin(c);
        Bundle current = dpm.getUserRestrictions(admin);
        for (String r : rules) {
            if (Build.VERSION.SDK_INT < ruleMinSdk(r)) continue;
            boolean want = lockedNow && isRuleOn(c, r);
            // Android's installing rule also stops updates; with updates allowed it stays lifted,
            // sideloading stays blocked, and a new app is hidden as soon as it appears.
            if (r.equals(UserManager.DISALLOW_INSTALL_APPS) && isOptOn(c, OPT_UPDATES)) want = false;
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
        // The battery helper takes one app off for a few minutes during a Settings unlock: being on
        // this list greys out its Battery page. Force stop and clear data stay blocked by the rules.
        String lifted = batteryLift(c);
        if (lifted != null) noUserControl.remove(lifted);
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
        for (String perm : new String[] {Manifest.permission.ANSWER_PHONE_CALLS,
                Manifest.permission.READ_PHONE_STATE}) {
            step("grant " + perm, () -> dpm.setPermissionGrantState(admin, c.getPackageName(),
                    perm, DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED));
        }
        if (isOptOn(c, OPT_PERMIT_A11Y) && !isUnlocked(c, Scope.SETTINGS)) {
            // Only these apps (plus Android's own) may have accessibility services switched on.
            // Android refuses a list that leaves out a service that is on, so those stay allowed.
            Set<String> allowed = new LinkedHashSet<>();
            allowed.add(c.getPackageName());
            allowed.addAll(prot);
            for (ComponentName cn : enabledAccessibility(c)) allowed.add(cn.getPackageName());
            // Only when it changes: setting it makes Android re-check (and can rebind) every
            // accessibility service, which would otherwise happen on every enforce.
            step("permit accessibility", () -> {
                List<String> now = dpm.getPermittedAccessibilityServices(admin);
                if (now == null || !new LinkedHashSet<>(now).equals(allowed)) {
                    dpm.setPermittedAccessibilityServices(admin, new ArrayList<>(allowed));
                }
            });
        } else {
            step("permit accessibility", () -> {
                if (dpm.getPermittedAccessibilityServices(admin) != null) {
                    dpm.setPermittedAccessibilityServices(admin, null);
                }
            });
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
        for (Scope s : Scope.values()) clearWindow(c, s);
        step("unsuspend", () -> applySuspension(c, false));
        step("end lockdown", () -> applyLockdown(c, false));
        step("daily limits", () -> Limits.releaseAll(c));
        step("end restore session", () -> dpm.setLockTaskPackages(admin, new String[0]));
        step("lockdown notice", () -> Notifier.cancelLockdown(c));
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
        if (resetProtectionSupported(c) && !resetProtectionAccounts(c).isEmpty()) {
            step("reset protection off", () -> setResetProtection(c, Collections.emptyList()));
        }
        step("support message", () -> dpm.setShortSupportMessage(admin, null));
        step("cancel alarm", () -> c.getSystemService(AlarmManager.class).cancel(relockIntent(c)));
        step("cancel notification", () -> Notifier.cancel(c));
        step("cancel job", () -> EnforceJob.cancel(c));
        prefs(c).edit().clear().commit();
        if (canWriteSecureSettings(c)) {
            // Switch Settings Gate's own watchdog off, leave everything else as it is.
            step("watchdog off", () -> {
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
