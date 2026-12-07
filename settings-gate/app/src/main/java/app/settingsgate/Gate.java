package app.settingsgate;

import android.Manifest;
import android.app.AlarmManager;
import android.app.PendingIntent;
import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.os.UserManager;
import android.provider.Settings;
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
 * All policy logic lives here: which packages are locked, the timed unlock window,
 * the hardening restrictions, and the password check with brute-force lockout.
 */
final class Gate {
    static final String TAG = "SettingsGate";
    static final String DEFAULT_PACKAGES = "com.android.settings";

    private static final String PREFS = "gate";
    private static final String K_SALT = "pw_salt";
    private static final String K_HASH = "pw_hash";
    private static final String K_ITER = "pw_iter";
    private static final String K_PACKAGES = "packages";
    private static final String K_SUSPENDED = "suspended_by_us";
    private static final String K_FAILED = "suspend_failed";
    private static final String K_UNLOCK_ELAPSED = "unlock_until_elapsed";
    private static final String K_UNLOCK_WALL = "unlock_until_wall";
    private static final String K_UNLOCK_BOOT = "unlock_boot";
    private static final String K_FAILS = "fails";
    private static final String K_LOCKOUT = "lockout_until_wall";
    private static final String K_RESTRICT = "restrict:";

    static final int MIN_PASSWORD_LENGTH = 8;
    private static final int FREE_ATTEMPTS = 5;
    private static final long FIRST_LOCKOUT_MS = 60_000L;
    private static final long MAX_LOCKOUT_MS = 60 * 60_000L;

    /** Hardening restrictions; each can be toggled in Admin options. All default to on. */
    static final String[] RESTRICTIONS = {
            UserManager.DISALLOW_DEBUGGING_FEATURES,
            UserManager.DISALLOW_SAFE_BOOT,
            UserManager.DISALLOW_FACTORY_RESET,
            UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY,
            UserManager.DISALLOW_ADD_USER,
    };

    static String restrictionLabel(String r) {
        switch (r) {
            case UserManager.DISALLOW_DEBUGGING_FEATURES:
                return "Block USB debugging and Developer options (closes adb bypasses)";
            case UserManager.DISALLOW_SAFE_BOOT:
                return "Block booting into safe mode";
            case UserManager.DISALLOW_FACTORY_RESET:
                return "Block factory reset from Settings";
            case UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY:
                return "Block installing apps from outside the Play Store";
            case UserManager.DISALLOW_ADD_USER:
                return "Block adding users";
            default:
                return r;
        }
    }

    private static final Pattern PACKAGE_NAME =
            Pattern.compile("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+");

    /** Set for a short time after the password is verified for Admin options. */
    private static long adminAuthAt = -1;

    private Gate() {}

    // ---------------------------------------------------------------- basics

    static ComponentName admin(Context c) {
        return new ComponentName(c, AdminReceiver.class);
    }

    static DevicePolicyManager dpm(Context c) {
        return c.getSystemService(DevicePolicyManager.class);
    }

    static boolean isDeviceOwner(Context c) {
        DevicePolicyManager dpm = dpm(c);
        return dpm != null && dpm.isDeviceOwnerApp(c.getPackageName());
    }

    /**
     * Device-protected storage, so the lock can be re-applied right after a reboot, before
     * the phone's own lock screen is passed. Still private to this app (root needed to read).
     */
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

    // ---------------------------------------------------------------- password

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
        long until = prefs(c).getLong(K_LOCKOUT, 0);
        long left = until - System.currentTimeMillis();
        // Guard against a clock that jumped far backwards.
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

    // ---------------------------------------------------------------- packages

    static synchronized List<String> lockedPackages(Context c) {
        return parsePackages(prefs(c).getString(K_PACKAGES, DEFAULT_PACKAGES));
    }

    static List<String> parsePackages(String text) {
        Set<String> out = new LinkedHashSet<>();
        for (String s : text.split("[\\s,;]+")) {
            s = s.trim();
            if (!s.isEmpty()) out.add(s);
        }
        return new ArrayList<>(out);
    }

    /** Returns an error message, or null if the list is acceptable. */
    static String validatePackages(Context c, List<String> pkgs) {
        if (pkgs.isEmpty()) return "The list is empty. Add at least com.android.settings.";
        for (String p : pkgs) {
            if (!PACKAGE_NAME.matcher(p).matches()) return "Not a package name: " + p;
            if (p.equals(c.getPackageName())) return "Settings Gate can't lock itself.";
        }
        return null;
    }

    static synchronized void setLockedPackages(Context c, List<String> pkgs) {
        prefs(c).edit().putString(K_PACKAGES, String.join("\n", pkgs)).commit();
        enforce(c);
    }

    static boolean isInstalled(Context c, String pkg) {
        try {
            c.getPackageManager().getApplicationInfo(pkg, PackageManager.MATCH_UNINSTALLED_PACKAGES);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    /** Packages from the list that the system refused to suspend (other than not-installed). */
    static synchronized List<String> refusedPackages(Context c) {
        List<String> out = new ArrayList<>();
        for (String p : parsePackages(prefs(c).getString(K_FAILED, ""))) {
            if (isInstalled(c, p)) out.add(p);
        }
        return out;
    }

    private static Set<String> getSet(Context c, String key) {
        return new LinkedHashSet<>(parsePackages(prefs(c).getString(key, "")));
    }

    private static void putSet(Context c, String key, Set<String> set) {
        prefs(c).edit().putString(key, String.join("\n", set)).commit();
    }

    private static void applySuspension(Context c, boolean lock) {
        DevicePolicyManager dpm = dpm(c);
        ComponentName admin = admin(c);
        Set<String> wanted = new LinkedHashSet<>(lockedPackages(c));
        Set<String> ours = getSet(c, K_SUSPENDED);

        // Anything we suspended earlier that is no longer wanted (or everything, when unlocking).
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
            if (!failed.isEmpty()) Log.w(TAG, "could not suspend: " + failed);
        }
        putSet(c, K_SUSPENDED, ours);
        putSet(c, K_FAILED, failed);
    }

    static boolean isSuspendedNow(Context c, String pkg) {
        try {
            return dpm(c).isPackageSuspended(admin(c), pkg);
        } catch (PackageManager.NameNotFoundException | SecurityException e) {
            return false;
        }
    }

    // ---------------------------------------------------------------- unlock window

    static synchronized boolean isUnlocked(Context c) {
        SharedPreferences p = prefs(c);
        if (!p.contains(K_UNLOCK_ELAPSED)) return false;
        if (p.getInt(K_UNLOCK_BOOT, Integer.MIN_VALUE) != bootCount(c)) return false;
        return SystemClock.elapsedRealtime() < p.getLong(K_UNLOCK_ELAPSED, 0)
                && System.currentTimeMillis() < p.getLong(K_UNLOCK_WALL, 0);
    }

    static synchronized long unlockedUntilWall(Context c) {
        return prefs(c).getLong(K_UNLOCK_WALL, 0);
    }

    static synchronized void unlockFor(Context c, int minutes) {
        long ms = minutes * 60_000L;
        prefs(c).edit()
                .putLong(K_UNLOCK_ELAPSED, SystemClock.elapsedRealtime() + ms)
                .putLong(K_UNLOCK_WALL, System.currentTimeMillis() + ms)
                .putInt(K_UNLOCK_BOOT, bootCount(c))
                .commit();
        enforce(c);
    }

    static synchronized void lockNow(Context c) {
        // Expire (rather than delete) the window, so enforce() sees an unlocked -> locked change.
        if (prefs(c).contains(K_UNLOCK_ELAPSED)) {
            prefs(c).edit().putLong(K_UNLOCK_ELAPSED, 0).putLong(K_UNLOCK_WALL, 0).commit();
        }
        enforce(c);
    }

    private static void clearUnlockWindow(Context c) {
        prefs(c).edit().remove(K_UNLOCK_ELAPSED).remove(K_UNLOCK_WALL).remove(K_UNLOCK_BOOT).commit();
    }

    /** A reboot always ends an unlock window that was opened before it. */
    static synchronized void onBoot(Context c) {
        int boot = bootCount(c);
        if (boot == -1 || prefs(c).getInt(K_UNLOCK_BOOT, Integer.MIN_VALUE) != boot) {
            clearUnlockWindow(c);
        }
        enforce(c);
    }

    // ---------------------------------------------------------------- restrictions

    static synchronized boolean isRestrictionOn(Context c, String r) {
        return prefs(c).getBoolean(K_RESTRICT + r, true);
    }

    static synchronized void setRestrictionOn(Context c, String r, boolean on) {
        prefs(c).edit().putBoolean(K_RESTRICT + r, on).commit();
        applyRestrictions(c);
    }

    private static void applyRestrictions(Context c) {
        DevicePolicyManager dpm = dpm(c);
        ComponentName admin = admin(c);
        Bundle current = dpm.getUserRestrictions(admin);
        for (String r : RESTRICTIONS) {
            boolean want = isRestrictionOn(c, r);
            boolean have = current != null && current.getBoolean(r, false);
            try {
                if (want && !have) dpm.addUserRestriction(admin, r);
                if (!want && have) dpm.clearUserRestriction(admin, r);
            } catch (RuntimeException e) {
                Log.w(TAG, "restriction " + r, e);
            }
        }
    }

    // ---------------------------------------------------------------- enforcement

    /**
     * Brings the device in line with the stored state. Safe to call any time.
     * The lock itself is applied first; each later step is independent, so a failure in
     * one of them (say, an OEM rejecting a call) can never leave Settings unlocked.
     */
    static synchronized void enforce(Context c) {
        if (!isDeviceOwner(c) || !hasPassword(c)) return;
        boolean hadWindow = prefs(c).contains(K_UNLOCK_ELAPSED);
        boolean unlocked = isUnlocked(c);
        if (!unlocked) clearUnlockWindow(c);
        step("suspension", () -> applySuspension(c, !unlocked));
        if (hadWindow && !unlocked && !MainActivity.isInForeground()) {
            // Suspending an app blocks new launches but leaves an already-open screen usable,
            // so leaving Settings open would keep it usable past the timer. Go to the home screen.
            step("leave locked app", () -> goHome(c));
        }
        if (unlocked) {
            long at = prefs(c).getLong(K_UNLOCK_ELAPSED, 0);
            step("relock alarm", () -> scheduleRelock(c, Math.max(SystemClock.elapsedRealtime(), at)));
            step("notification", () -> Notifier.showUnlocked(c, unlockedUntilWall(c)));
        } else {
            step("cancel alarm", () -> cancelRelock(c));
            step("cancel notification", () -> Notifier.cancel(c));
        }
        step("restrictions", () -> applyRestrictions(c));
        step("self-protection", () -> protectSelf(c));
        step("backup job", () -> EnforceJob.schedule(c));
    }

    private static void goHome(Context c) {
        Intent home = new Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_HOME)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        c.startActivity(home); // device owners may start activities from the background
    }

    private static void step(String what, Runnable r) {
        try {
            r.run();
        } catch (RuntimeException e) {
            Log.e(TAG, what + " failed", e);
        }
    }

    private static void protectSelf(Context c) {
        DevicePolicyManager dpm = dpm(c);
        ComponentName admin = admin(c);
        if (Build.VERSION.SDK_INT >= 30) {
            // Stops "Force stop" / "Clear data" on this app from Settings or the launcher.
            dpm.setUserControlDisabledPackages(admin,
                    Collections.singletonList(c.getPackageName()));
        }
        dpm.setShortSupportMessage(admin, c.getString(R.string.support_message));
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                dpm.setPermissionGrantState(admin, c.getPackageName(),
                        Manifest.permission.POST_NOTIFICATIONS,
                        DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED);
            } catch (RuntimeException e) {
                Log.w(TAG, "notification grant", e);
            }
        }
    }

    private static PendingIntent relockIntent(Context c) {
        Intent i = new Intent(c, RelockReceiver.class).setAction(RelockReceiver.ACTION_TIMEOUT);
        return PendingIntent.getBroadcast(c, 1, i,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private static void scheduleRelock(Context c, long atElapsed) {
        AlarmManager am = c.getSystemService(AlarmManager.class);
        PendingIntent pi = relockIntent(c);
        boolean exact = Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms();
        if (exact) {
            am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, atElapsed, pi);
        } else {
            am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, atElapsed, pi);
        }
    }

    private static void cancelRelock(Context c) {
        c.getSystemService(AlarmManager.class).cancel(relockIntent(c));
    }

    // ---------------------------------------------------------------- removal

    /**
     * Undoes everything and gives up device-owner status, after which the app can be
     * uninstalled normally. Only reachable from Admin options (password required).
     */
    static synchronized void releaseDeviceOwner(Context c) {
        DevicePolicyManager dpm = dpm(c);
        ComponentName admin = admin(c);
        clearUnlockWindow(c);
        // Every step is best-effort; giving up device ownership at the end always runs.
        step("unsuspend", () -> applySuspension(c, false));
        for (String r : RESTRICTIONS) {
            step("clear " + r, () -> dpm.clearUserRestriction(admin, r));
        }
        if (Build.VERSION.SDK_INT >= 30) {
            step("user control", () ->
                    dpm.setUserControlDisabledPackages(admin, Collections.emptyList()));
        }
        step("support message", () -> dpm.setShortSupportMessage(admin, null));
        step("cancel alarm", () -> cancelRelock(c));
        step("cancel notification", () -> Notifier.cancel(c));
        step("cancel job", () -> EnforceJob.cancel(c));
        prefs(c).edit().clear().commit();
        clearDeviceOwner(dpm, c.getPackageName());
    }

    @SuppressWarnings("deprecation")
    private static void clearDeviceOwner(DevicePolicyManager dpm, String pkg) {
        dpm.clearDeviceOwnerApp(pkg);
    }
}
