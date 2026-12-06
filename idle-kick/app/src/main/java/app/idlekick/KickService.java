package app.idlekick;

import android.accessibilityservice.AccessibilityService;
import android.app.KeyguardManager;
import android.content.Intent;
import android.graphics.Rect;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Primary enforcer (accessibility service). Strongest version of the rule:
 *  - "in front" = top-most full app window, ignoring status bar / notification shade / keyboard /
 *    overlays, so a locked app still counts as in front behind the pulled-down shade;
 *  - touches on the expanded shade don't count;
 *  - split screen / pop-up view / another app's PiP next to a locked app → kicked;
 *  - kick = close shade + HOME.
 * Touches come from a 1x1 FLAG_WATCH_OUTSIDE_TOUCH overlay; injected taps (device id <= 0:
 * auto-clickers, AutoInput, adb input) are ignored.
 *
 * If this service is off, GuardService's backup enforcer takes over.
 */
public class KickService extends AccessibilityService {

    private static final String TAG = "IdleKick";

    static volatile KickService running;

    private final Handler h = new Handler(Looper.getMainLooper());
    private final Map<Integer, String> winPkg = new HashMap<>();
    private final Rect rect = new Rect();
    private final IdleLogic logic = new IdleLogic();

    private WindowManager wm;
    private PowerManager pm;
    private KeyguardManager km;
    private View watcher;
    private Overlays.Pill pill;
    private volatile boolean covered;
    private boolean evalPosted;
    private long lastGuardCheck;
    private String lastTop;
    private String pausedWhy = "";
    /** Last app seen in front; used while the pulled-down shade hides it from the window list. */
    private String appUnderShade;

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            safeEvaluate();
            h.postDelayed(this, 1000);
        }
    };

    private final Runnable evalSoon = () -> {
        evalPosted = false;
        safeEvaluate();
    };

    @Override
    protected void onServiceConnected() {
        running = this;
        Util.log("accessibility enforcer connected");
        wm = getSystemService(WindowManager.class);
        pm = getSystemService(PowerManager.class);
        km = getSystemService(KeyguardManager.class);
        pill = new Overlays.Pill(this, wm, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, 1f);
        addWatcher();
        GuardService.start(this);
        h.removeCallbacks(tick);
        h.post(tick);
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent ev) {
        if (ev.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                && ev.getPackageName() != null && ev.getWindowId() != -1) {
            winPkg.put(ev.getWindowId(), ev.getPackageName().toString());
        }
        if (!evalPosted) {
            evalPosted = true;
            h.postDelayed(evalSoon, 120);
        }
    }

    @Override public void onInterrupt() { }

    @Override
    public boolean onUnbind(Intent intent) {
        shutdown();
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        shutdown();
        super.onDestroy();
    }

    private void shutdown() {
        h.removeCallbacksAndMessages(null);
        if (pill != null) pill.hide();
        Overlays.remove(wm, watcher);
        watcher = null;
        Rules.get(this).save();
        if (running == this) {
            running = null;
            Util.log("accessibility enforcer stopped");
        }
    }

    private void addWatcher() {
        if (watcher == null) {
            watcher = Overlays.addWatcher(this, wm,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, this::onTouchStart);
            Util.log("accessibility touch watcher " + (watcher != null ? "added" : "FAILED"));
        }
    }

    /* package-private for tests */
    void onTouchStart(MotionEvent e) {
        if (e.getDeviceId() <= 0) {           // injected: auto-clicker, AutoInput, adb input
            Util.syntheticTouches++;
            Util.debug("touch synthetic dev=" + e.getDeviceId());
            return;
        }
        if (covered) {                        // touching the notification shade, not the app
            Util.coveredTouches++;
            Util.debug("touch covered dev=" + e.getDeviceId());
            return;
        }
        Util.realTouches++;
        Util.debug("touch real dev=" + e.getDeviceId());
        logic.touched(SystemClock.elapsedRealtime());
    }

    private void safeEvaluate() {
        try {
            evaluate();
        } catch (Throwable t) {
            Log.w(TAG, "evaluate failed", t);
        }
    }

    /* package-private for tests */
    void evaluate() {
        long now = SystemClock.elapsedRealtime();
        if (watcher == null) addWatcher();
        if (GuardService.running == null && now - lastGuardCheck > 30_000) {
            lastGuardCheck = now;
            GuardService.start(this);
        }

        Map<String, Integer> lim = Rules.get(this).limits();
        if (lim.isEmpty() || !pm.isInteractive() || km.isKeyguardLocked()) {
            String why = lim.isEmpty() ? "no rules" : !pm.isInteractive() ? "screen off" : "keyguard";
            if (!why.equals(pausedWhy)) {
                Util.debug("paused: " + why);
                pausedWhy = why;
            }
            logic.reset(now);
            covered = false;
            pill.hide();
            return;
        }

        if (!pausedWhy.isEmpty()) {
            Util.debug("resumed (was " + pausedWhy + ")");
            pausedWhy = "";
        }

        List<AccessibilityWindowInfo> ws = new ArrayList<>(getWindows());
        StringBuilder sum = BuildConfig.DEBUG ? new StringBuilder() : null;
        ws.sort((x, y) -> Integer.compare(y.getLayer(), x.getLayer())); // top-most first
        long screen = screenArea();

        String topPkg = null;
        String visibleTarget = null;
        boolean otherApp = false;
        boolean bigSystemOnTop = false;
        boolean sawApp = false;   // passed the top-most app window (even one we can't identify)

        for (AccessibilityWindowInfo w : ws) {
            int type = w.getType();
            if (sum != null) {
                w.getBoundsInScreen(rect);
                sum.append(' ').append(type).append(':')
                        .append(type == AccessibilityWindowInfo.TYPE_APPLICATION ? pkgOf(w) : "-")
                        .append(':').append((long) rect.width() * rect.height() * 100 / Math.max(1, screen))
                        .append('%').append(w.isFocused() ? "F" : "");
            }
            if (type == AccessibilityWindowInfo.TYPE_APPLICATION) {
                if (!w.isInPictureInPictureMode()) sawApp = true;
                String p = pkgOf(w);
                if (p == null) continue;
                boolean pip = w.isInPictureInPictureMode();
                w.getBoundsInScreen(rect);
                long area = (long) rect.width() * rect.height();
                if (topPkg == null && !pip) topPkg = p;
                if (lim.containsKey(p)) {
                    if (visibleTarget == null) visibleTarget = p;
                } else if (!p.equals(getPackageName()) && !Util.IGNORE_OTHER.contains(p)
                        && (pip || area * 20 >= screen)) {
                    otherApp = true;
                }
            } else if (type == AccessibilityWindowInfo.TYPE_SYSTEM && !sawApp) {
                // Above the top app. Counts as covering only when big (>= 40% of screen) and
                // focused, i.e. the expanded shade, not the thin status bar.
                w.getBoundsInScreen(rect);
                long area = (long) rect.width() * rect.height();
                if (area * 10 >= screen * 4 && (w.isFocused() || w.isActive())) bigSystemOnTop = true;
            }
        }
        if (Build.VERSION.SDK_INT < 33) for (AccessibilityWindowInfo w : ws) w.recycle();

        // When the shade is fully down, Android drops the app behind it from the window list
        // (verified on the API 35 emulator). It's still resumed underneath, so keep treating the
        // last app we saw as the one in front, which keeps its idle clock running.
        if (topPkg != null) {
            appUnderShade = topPkg;
        } else if (bigSystemOnTop) {
            topPkg = appUnderShade;
        } else {
            appUnderShade = null;
        }
        if (covered != bigSystemOnTop) Util.debug("covered=" + bigSystemOnTop);
        covered = bigSystemOnTop;
        if (!java.util.Objects.equals(topPkg, lastTop)) {
            Util.debug("top=" + topPkg + " target=" + visibleTarget + " other=" + otherApp
                    + (sum != null ? " windows=[" + sum.toString().trim() + "]" : ""));
            lastTop = topPkg;
        }
        logic.step(now, lim, topPkg, visibleTarget, otherApp);

        switch (logic.action) {
            case IdleLogic.KICK:
                pill.hide();
                if (Build.VERSION.SDK_INT >= 31) {
                    performGlobalAction(GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE);
                }
                performGlobalAction(GLOBAL_ACTION_HOME);
                Util.recordKick(this, logic.pkg, logic.reason, "accessibility");
                break;
            case IdleLogic.WARN:
                pill.show("No touch → leaving " + Util.label(this, logic.pkg) + " in "
                        + logic.secsLeft + "s");
                break;
            default:
                pill.hide();
        }
    }

    private String pkgOf(AccessibilityWindowInfo w) {
        String p = winPkg.get(w.getId());
        if (p != null) return p;
        AccessibilityNodeInfo root = w.getRoot();
        if (root == null) return null;
        CharSequence cs = root.getPackageName();
        if (Build.VERSION.SDK_INT < 33) root.recycle();
        if (cs == null) return null;
        p = cs.toString();
        if (winPkg.size() > 300) winPkg.clear();
        winPkg.put(w.getId(), p);
        return p;
    }

    private long screenArea() {
        if (Build.VERSION.SDK_INT >= 30) {
            Rect b = wm.getMaximumWindowMetrics().getBounds();
            return (long) b.width() * b.height();
        }
        DisplayMetrics dm = new DisplayMetrics();
        //noinspection deprecation
        wm.getDefaultDisplay().getRealMetrics(dm);
        return (long) dm.widthPixels * dm.heightPixels;
    }
}
