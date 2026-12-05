package app.idlekick;

import static org.robolectric.Shadows.shadowOf;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.ResolveInfo;
import android.os.Looper;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import org.robolectric.RuntimeEnvironment;
import org.robolectric.shadows.ShadowSystemClock;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/** Shared helpers for the Robolectric tests. */
final class TestEnv {

    static final long WALL0 = 1_765_000_000_000L; // Dec 2025-ish

    /** Rules clock that follows Robolectric's SystemClock, with a wall clock tests can shift. */
    static final class SyncedClock implements Rules.Clock {
        long wallMinusElapsed = WALL0;
        @Override public long elapsed() { return SystemClock.elapsedRealtime(); }
        @Override public long wall() { return wallMinusElapsed + SystemClock.elapsedRealtime(); }
    }

    static Context ctx() {
        return RuntimeEnvironment.getApplication();
    }

    /** Fresh state: statics survive between Robolectric tests, so clear them. */
    static SyncedClock reset() {
        SyncedClock c = new SyncedClock();
        Rules.clock = c;
        Rules.resetForTest();
        KickService.running = null;
        GuardService.running = null;
        GuardService.mode = "starting";
        Util.realTouches = Util.syntheticTouches = Util.coveredTouches = Util.kicks = 0;
        Util.lastKickText = "";
        return c;
    }

    /** Views currently added to the WindowManager (overlays). */
    static java.util.List<View> overlays(Context c) {
        android.view.WindowManager wm = c.getSystemService(android.view.WindowManager.class);
        org.robolectric.shadows.ShadowWindowManagerImpl s = org.robolectric.shadow.api.Shadow.extract(wm);
        return s.getViews();
    }

    static void advance(long ms) {
        ShadowSystemClock.advanceBy(Duration.ofMillis(ms));
    }

    static void idleMain() {
        shadowOf(Looper.getMainLooper()).idle();
    }

    static void install(String pkg, String label) {
        PackageInfo pi = new PackageInfo();
        pi.packageName = pkg;
        ApplicationInfo ai = new ApplicationInfo();
        ai.packageName = pkg;
        ai.nonLocalizedLabel = label;
        pi.applicationInfo = ai;
        shadowOf(ctx().getPackageManager()).installPackage(pi);
    }

    /** Make pkg show up as a launcher app (for the rule picker). */
    static void addLauncherApp(String pkg, String label) {
        install(pkg, label);
        ResolveInfo ri = new ResolveInfo();
        ri.activityInfo = new ActivityInfo();
        ri.activityInfo.packageName = pkg;
        ri.activityInfo.name = pkg + ".Main";
        ri.activityInfo.applicationInfo = new ApplicationInfo();
        ri.activityInfo.applicationInfo.packageName = pkg;
        ri.activityInfo.applicationInfo.nonLocalizedLabel = label;
        shadowOf(ctx().getPackageManager()).addResolveInfoForIntent(
                new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), ri);
    }

    static void setHomeApp(String pkg) {
        install(pkg, "Home");
        ResolveInfo ri = new ResolveInfo();
        ri.activityInfo = new ActivityInfo();
        ri.activityInfo.packageName = pkg;
        ri.activityInfo.name = pkg + ".Home";
        shadowOf(ctx().getPackageManager()).addResolveInfoForIntent(
                new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), ri);
    }

    /** Start of a touch as the watcher sees it. deviceId > 0 = real finger; -1/-2 = injected. */
    static MotionEvent touch(int deviceId) {
        MotionEvent.PointerProperties[] pp = {new MotionEvent.PointerProperties()};
        pp[0].id = 0;
        pp[0].toolType = MotionEvent.TOOL_TYPE_FINGER;
        MotionEvent.PointerCoords[] pc = {new MotionEvent.PointerCoords()};
        long t = SystemClock.uptimeMillis();
        return MotionEvent.obtain(t, t, MotionEvent.ACTION_OUTSIDE, 1, pp, pc, 0, 0, 1f, 1f,
                deviceId, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
    }

    static Rules.Rule addRule(String pkg, int idleSec, long ms) {
        Rules.Rule r = Rules.create(new String[]{pkg}, new String[]{pkg}, idleSec, ms, "test");
        Rules.get(ctx()).add(r);
        return r;
    }

    /** All text in a view tree, for UI assertions. */
    static String allText(View v) {
        StringBuilder sb = new StringBuilder();
        collect(v, sb);
        return sb.toString();
    }

    private static void collect(View v, StringBuilder sb) {
        if (v instanceof TextView) sb.append(((TextView) v).getText()).append('\n');
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) collect(g.getChildAt(i), sb);
        }
    }

    static <T extends View> List<T> find(View v, Class<T> type) {
        List<T> out = new ArrayList<>();
        findInto(v, type, out);
        return out;
    }

    private static <T extends View> void findInto(View v, Class<T> type, List<T> out) {
        if (type.isInstance(v)) out.add(type.cast(v));
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) findInto(g.getChildAt(i), type, out);
        }
    }
}
