package app.idlekick;

import android.Manifest;
import android.app.AppOpsManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Process;
import android.provider.Settings;
import android.util.Log;
import android.widget.Toast;

import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

final class Util {

    /** Packages whose windows/activities never count as "another app sharing the screen". */
    static final Set<String> IGNORE_OTHER = new HashSet<>(Arrays.asList(
            "android",
            "com.android.systemui",
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.android.packageinstaller",
            "com.google.android.packageinstaller",
            "com.google.android.gms"));

    /**
     * Never lockable: Idle Kick itself, the home screen (kicking to home would loop), and the
     * phone/emergency apps (a call screen must never be kicked away).
     */
    private static final Set<String> NEVER_LOCK = new HashSet<>(Arrays.asList(
            "com.android.systemui",
            "com.android.phone",
            "com.android.server.telecom",
            "com.android.dialer",
            "com.google.android.dialer",
            "com.samsung.android.dialer",
            "com.android.incallui",
            "com.samsung.android.incallui",
            "com.android.emergency",
            "com.google.android.apps.safetyhub",
            "com.samsung.android.emergency"));

    static final String TAG = "IdleKick";

    // Self-test counters shown on the main screen.
    static volatile int realTouches, syntheticTouches, coveredTouches, kicks;
    static volatile String lastKickText = "";

    static void log(String msg) {
        Log.i(TAG, msg);
    }

    /** Verbose logs (every touch) only in debug builds; used by the emulator test suite. */
    static void debug(String msg) {
        if (BuildConfig.DEBUG) Log.i(TAG, msg);
    }

    static boolean isLockable(Context c, String pkg) {
        return pkg != null && !pkg.equals(c.getPackageName()) && !NEVER_LOCK.contains(pkg)
                && !homePackages(c).contains(pkg);
    }

    static Set<String> homePackages(Context c) {
        Set<String> out = new HashSet<>();
        Intent i = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
        for (ResolveInfo ri : c.getPackageManager().queryIntentActivities(i, 0)) {
            out.add(ri.activityInfo.packageName);
        }
        return out;
    }

    /**
     * Secret that Tasker must pass as the "key" extra of ADD_RULE, so no other installed app can
     * stack unremovable rules on this phone. Generated once, shown on the main screen.
     */
    static synchronized String taskerKey(Context c) {
        SharedPreferences sp = c.getSharedPreferences("settings", Context.MODE_PRIVATE);
        String k = sp.getString("tasker_key", null);
        if (k == null) {
            String alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
            SecureRandom rnd = new SecureRandom();
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 8; i++) {
                if (i == 4) sb.append('-');
                sb.append(alphabet.charAt(rnd.nextInt(alphabet.length())));
            }
            k = sb.toString();
            sp.edit().putString("tasker_key", k).commit();
        }
        return k;
    }

    static boolean keyMatches(Context c, String given) {
        if (given == null) return false;
        String norm = given.replace("-", "").trim().toUpperCase(java.util.Locale.ROOT);
        String want = taskerKey(c).replace("-", "");
        return java.security.MessageDigest.isEqual(norm.getBytes(), want.getBytes());
    }

    private static final Map<String, String> labels = new HashMap<>();

    static synchronized String label(Context c, String pkg) {
        String l = labels.get(pkg);
        if (l != null) return l;
        try {
            PackageManager pm = c.getPackageManager();
            ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
            l = pm.getApplicationLabel(ai).toString();
        } catch (Exception e) {
            l = pkg;
        }
        labels.put(pkg, l);
        return l;
    }

    static void recordKick(Context c, String pkg, String why, String engine) {
        kicks++;
        log("KICK pkg=" + pkg + " engine=" + engine + " reason=" + why);
        lastKickText = "Idle Kick: closed " + label(c, pkg) + " (" + why + ")";
        Toast.makeText(c, lastKickText, Toast.LENGTH_SHORT).show();
    }

    static boolean hasUsageAccess(Context c) {
        AppOpsManager ao = c.getSystemService(AppOpsManager.class);
        int m = ao.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(),
                c.getPackageName());
        if (m == AppOpsManager.MODE_DEFAULT) {
            return c.checkSelfPermission(Manifest.permission.PACKAGE_USAGE_STATS)
                    == PackageManager.PERMISSION_GRANTED;
        }
        return m == AppOpsManager.MODE_ALLOWED;
    }

    static boolean canOverlay(Context c) {
        return Settings.canDrawOverlays(c);
    }
}
