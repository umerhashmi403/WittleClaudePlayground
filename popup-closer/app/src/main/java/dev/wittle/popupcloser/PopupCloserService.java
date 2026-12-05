package dev.wittle.popupcloser;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.Context;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.graphics.Path;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.DisplayCutout;
import android.view.MotionEvent;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

import dev.wittle.popupcloser.core.NodeSnap;
import dev.wittle.popupcloser.core.PopupDetector;
import dev.wittle.popupcloser.core.Screen;
import dev.wittle.popupcloser.core.WinSnap;

/**
 * Watches the window list. When an app is open in a pop-up view (freeform) window it presses that window's
 * close (X) button: directly if visible, otherwise by first tapping the pop-up's bar/handle to reveal it.
 */
public class PopupCloserService extends AccessibilityService {
    static volatile PopupCloserService instance;

    /** Give up on one window after this long, then leave it alone for {@link #RETRY_COOLDOWN_MS}. */
    static final long MAX_EPISODE_MS = 5000;
    static final long RETRY_COOLDOWN_MS = 10_000;
    static final long ACTION_SPACING_MS = 450;

    private final Handler h = new Handler(Looper.getMainLooper());
    private final Map<Integer, WinState> states = new HashMap<>();
    private TouchBlocker blocker;
    private long nextScanAt = Long.MAX_VALUE;
    private final Runnable scanRunnable = () -> {
        nextScanAt = Long.MAX_VALUE;
        try {
            scan();
        } catch (RuntimeException e) {
            DiagLog.log(this, "scan crashed: " + e);
            if (blocker != null) blocker.hide();
        }
    };

    /** CI-only switch (set by the debug build's receiver): observe and log, but don't close anything. */
    volatile boolean debugPaused;

    static final class WinState {
        String pkg;
        long firstSeen;
        long episodeStart;
        long lastActionAt;
        long cooldownUntil;
        long lastAnalyzedAt;
        String lastBounds = "";
        boolean lastActionable;
        boolean loggedSkip;
        boolean revealedDumped;
        int closeActions, closeClicks, closeTaps, handleClicks, handleTaps, backs;
        String lastStep = "";

        void resetEpisode() {
            episodeStart = 0;
            closeActions = closeClicks = closeTaps = handleClicks = handleTaps = backs = 0;
            revealedDumped = false;
            lastStep = "";
        }

        boolean inProgress() { return episodeStart != 0; }
    }

    // ------------------------------------------------------------------ lifecycle

    @Override
    protected void onServiceConnected() {
        instance = this;
        blocker = new TouchBlocker(this);
        DiagLog.log(this, "service connected (sdk " + Build.VERSION.SDK_INT + ", " + Build.MANUFACTURER + " "
                + Build.MODEL + ")");
        scheduleScan(300);
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        int t = event.getEventType();
        if (t == AccessibilityEvent.TYPE_WINDOWS_CHANGED || t == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            scheduleScan(120);
        }
    }

    @Override
    public void onInterrupt() { }

    @Override
    public void onMotionEvent(MotionEvent event) {
        if (blocker != null) blocker.onClaimedMotion(event);
    }

    @Override
    public void onDestroy() {
        if (blocker != null) blocker.release();
        h.removeCallbacksAndMessages(null);
        instance = null;
        super.onDestroy();
    }

    private void scheduleScan(long delayMs) {
        long at = SystemClock.uptimeMillis() + delayMs;
        if (at >= nextScanAt) return; // an earlier scan is already pending
        h.removeCallbacks(scanRunnable);
        nextScanAt = at;
        h.postAtTime(scanRunnable, at);
    }

    // ------------------------------------------------------------------ main loop

    private void scan() {
        List<AccessibilityWindowInfo> wins = getWindows();
        Screen screen = currentScreen();
        Snapshotter snap = new Snapshotter(wins);
        List<WinSnap> all = snap.windows;
        long now = SystemClock.uptimeMillis();

        List<WinSnap> floating = PopupDetector.floatingWindows(all, screen);

        // Windows that disappeared: report successful closes.
        Set<Integer> present = new HashSet<>();
        for (WinSnap f : floating) present.add(f.id);
        for (Iterator<Map.Entry<Integer, WinState>> it = states.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<Integer, WinState> e = it.next();
            if (present.contains(e.getKey())) continue;
            WinState st = e.getValue();
            if (st.inProgress()) {
                DiagLog.log(this, "RESULT closed pop-up " + st.pkg + " in " + (now - st.episodeStart) + " ms (last step: "
                        + st.lastStep + ")");
            } else {
                DiagLog.log(this, "pop-up window gone: " + st.pkg);
            }
            it.remove();
        }

        if (floating.isEmpty()) {
            if (blocker.isShown()) blocker.hide();
            return;
        }

        WinSnap busy = PopupDetector.busyWindow(all, screen);
        if (busy != null) {
            // Notification shade / lock screen / similar on top: wait.
            if (blocker.isShown()) blocker.hide();
            for (WinState st : states.values()) {
                if (st.inProgress() && !st.lastStep.startsWith("waiting: screen busy")) {
                    st.lastStep = "waiting: screen busy";
                    DiagLog.log(this, "  waiting: screen busy because of " + busy);
                }
            }
            scheduleScan(800);
            return;
        }

        boolean acting = false;
        boolean anyPending = false;
        for (WinSnap f : floating) {
            WinState st = states.get(f.id);
            if (st == null) {
                st = new WinState();
                st.pkg = f.pkg;
                st.firstSeen = now;
                states.put(f.id, st);
            }
            // Re-analysing a window we already judged not actionable is wasted work unless it moved or time passed.
            if (!st.lastActionable && st.lastBounds.equals(f.bounds.toString()) && now - st.lastAnalyzedAt < 1500
                    && !st.inProgress()) {
                anyPending = true;
                continue;
            }
            snap.loadNodes(f);
            for (WinSnap o : all) {
                if (o.id != f.id && PopupDetector.shouldInspectForCaption(o, f, screen)) snap.loadNodes(o);
            }
            PopupDetector.Analysis a = PopupDetector.analyze(f, all, screen);
            boolean firstLook = st.lastAnalyzedAt == 0;
            st.lastAnalyzedAt = now;
            st.lastBounds = f.bounds.toString();
            st.lastActionable = a.actionable();

            if (firstLook) {
                DiagLog.log(this, "FLOATING " + f.pkg + " bounds=" + f.bounds + " focused=" + f.focused
                        + " actionable=" + a.actionable() + " close=" + (a.close != null) + " handle=" + (a.handle != null)
                        + " evidence=" + a.evidence);
                DiagLog.dump(this, "last-seen", screen + "\n" + a + "\n\n" + snap.describe());
            }
            if (!a.actionable()) {
                if (!st.loggedSkip) {
                    st.loggedSkip = true;
                    DiagLog.log(this, "SKIP " + f.pkg + ": no pop-up caption evidence (could be a dialog)");
                }
                anyPending = true;
                continue;
            }
            if (debugPaused) {
                anyPending = true;
                continue;
            }
            if (act(f, a, st, snap, screen, now)) {
                acting = true;
                break; // one window at a time
            }
            if (st.inProgress() || now < st.cooldownUntil) anyPending = true;
        }

        if (!acting && blocker.isShown()) blocker.hide();
        if (acting) scheduleScan(350);
        else if (anyPending) scheduleScan(1600);
    }

    /** Takes the next step for one pop-up window. Returns true while it is still working on it. */
    private boolean act(WinSnap f, PopupDetector.Analysis a, WinState st, Snapshotter snap, Screen screen, long now) {
        if (now < st.cooldownUntil) return false;
        if (!st.inProgress()) {
            st.episodeStart = now;
            DiagLog.log(this, "CLOSING " + f.pkg);
        }
        if (now - st.episodeStart > MAX_EPISODE_MS) {
            DiagLog.log(this, "RESULT failed to close " + f.pkg + " after " + MAX_EPISODE_MS + " ms; retry in "
                    + RETRY_COOLDOWN_MS / 1000 + " s");
            DiagLog.dump(this, "last-failed", screen + "\n" + a + "\n\n" + snap.describe());
            st.resetEpisode();
            st.cooldownUntil = now + RETRY_COOLDOWN_MS;
            return false;
        }
        blocker.show();
        if (now - st.lastActionAt < ACTION_SPACING_MS) return true;
        st.lastActionAt = now;

        if (a.close != null) {
            if (a.close.action != null && st.closeActions < 2) {
                st.closeActions++;
                AccessibilityNodeInfo n = snap.live(a.close.node);
                boolean ok = n != null && n.performAction(a.close.action.id);
                step(st, "close via action '" + a.close.action.label + "' ok=" + ok);
            } else if (st.closeClicks < 1) {
                st.closeClicks++;
                boolean ok = click(a.close.node, snap, screen);
                step(st, "click close " + describe(a.close.node) + " ok=" + ok);
            } else if (st.closeTaps < 2) {
                st.closeTaps++;
                tap(a.close.tapX, a.close.tapY, screen);
                step(st, "tap close at " + a.close.tapX + "," + a.close.tapY);
            } else {
                backOrWait(f, st);
            }
            return true;
        }

        if (a.handle != null) {
            if (st.handleClicks + st.handleTaps > 0 && !st.revealedDumped) {
                st.revealedDumped = true;
                DiagLog.dump(this, "last-after-handle", screen + "\n" + a + "\n\n" + snap.describe());
            }
            boolean small = a.handle.node.bounds.h() <= screen.dp(80);
            if (st.handleClicks < 1 && small && a.handle.node.clickable) {
                st.handleClicks++;
                AccessibilityNodeInfo n = snap.live(a.handle.node);
                boolean ok = n != null && n.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                step(st, "click handle " + describe(a.handle.node) + " ok=" + ok);
            } else if (st.handleTaps < 2) {
                st.handleTaps++;
                tap(a.handle.tapX, a.handle.tapY, screen);
                step(st, "tap handle at " + a.handle.tapX + "," + a.handle.tapY);
            } else {
                backOrWait(f, st);
            }
            return true;
        }

        backOrWait(f, st);
        return true;
    }

    /** Last resort, and only when the pop-up itself has input focus (Back would otherwise hit the app behind). */
    private void backOrWait(WinSnap f, WinState st) {
        if (f.focused && st.backs < 3) {
            st.backs++;
            performGlobalAction(GLOBAL_ACTION_BACK);
            step(st, "BACK (pop-up focused) #" + st.backs);
        } else {
            step(st, "waiting (no close control found" + (f.focused ? "" : ", pop-up not focused") + ")");
        }
    }

    private void step(WinState st, String what) {
        st.lastStep = what;
        DiagLog.log(this, "  step: " + what);
    }

    private static String describe(NodeSnap n) {
        return (n.viewId.isEmpty() ? "" : n.viewId + " ") + (n.desc.isEmpty() ? "" : "\"" + n.desc + "\" ") + n.bounds;
    }

    /** ACTION_CLICK on the node, or on a small clickable ancestor if the node itself isn't clickable. */
    private boolean click(NodeSnap target, Snapshotter snap, Screen screen) {
        AccessibilityNodeInfo n = snap.live(target);
        if (n == null) return false;
        if (n.isClickable()) return n.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        AccessibilityNodeInfo p = n.getParent();
        android.graphics.Rect r = new android.graphics.Rect();
        for (int i = 0; i < 3 && p != null; i++) {
            p.getBoundsInScreen(r);
            if (p.isClickable() && r.height() <= screen.dp(120)) return p.performAction(AccessibilityNodeInfo.ACTION_CLICK);
            p = p.getParent();
        }
        return false;
    }

    /** A real (injected) tap, through a gap in the touch blocker. */
    private void tap(int x, int y, Screen screen) {
        final int cx = Math.max(1, Math.min(screen.w - 2, x));
        final int cy = Math.max(1, Math.min(screen.h - 2, y));
        blocker.withHole(done -> {
            Path p = new Path();
            p.moveTo(cx, cy);
            GestureDescription g = new GestureDescription.Builder()
                    .addStroke(new GestureDescription.StrokeDescription(p, 0, 60))
                    .build();
            boolean dispatched = dispatchGesture(g, new GestureResultCallback() {
                @Override public void onCompleted(GestureDescription gd) { done.run(); }

                @Override public void onCancelled(GestureDescription gd) {
                    DiagLog.log(PopupCloserService.this, "  tap at " + cx + "," + cy + " was cancelled");
                    done.run();
                }
            }, h);
            if (!dispatched) {
                DiagLog.log(this, "  tap dispatch refused at " + cx + "," + cy);
                done.run();
            }
        });
    }

    // ------------------------------------------------------------------ screen geometry

    Screen currentScreen() {
        DisplayManager dm = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
        Display d = dm.getDisplay(Display.DEFAULT_DISPLAY);
        DisplayMetrics m = new DisplayMetrics();
        d.getRealMetrics(m);
        Resources res = Resources.getSystem();
        int sb = dimen(res, "status_bar_height");
        int nb = dimen(res, "navigation_bar_height");
        int nbLand = dimen(res, "navigation_bar_height_landscape");
        int nbw = dimen(res, "navigation_bar_width");
        int cutL = 0, cutT = 0, cutR = 0, cutB = 0;
        if (Build.VERSION.SDK_INT >= 29) {
            DisplayCutout c = d.getCutout();
            if (c != null) {
                cutL = c.getSafeInsetLeft(); cutT = c.getSafeInsetTop();
                cutR = c.getSafeInsetRight(); cutB = c.getSafeInsetBottom();
            }
        }
        boolean landscape = m.widthPixels > m.heightPixels
                || getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
        int[] side = landscape ? new int[]{nbw, cutL, cutR} : new int[]{cutL, cutR};
        return new Screen(m.widthPixels, m.heightPixels, m.density)
                .insets(side, new int[]{sb, cutT}, side, new int[]{nb, nbLand, cutB});
    }

    private static int dimen(Resources res, String name) {
        int id = res.getIdentifier(name, "dimen", "android");
        return id > 0 ? res.getDimensionPixelSize(id) : 0;
    }

    // ------------------------------------------------------------------ diagnostics hooks

    /** Dumps every window (with node trees for all non-full-screen windows) to dumps/manual.txt. */
    void dumpNow(String name) {
        Snapshotter snap = new Snapshotter(getWindows());
        Screen screen = currentScreen();
        for (WinSnap w : snap.windows) {
            if (w.bounds.area() < screen.area() * 0.9) snap.loadNodes(w);
        }
        List<WinSnap> floating = PopupDetector.floatingWindows(snap.windows, screen);
        StringBuilder sb = new StringBuilder(screen.toString()).append('\n');
        for (WinSnap f : floating) {
            for (WinSnap o : snap.windows) if (PopupDetector.shouldInspectForCaption(o, f, screen)) snap.loadNodes(o);
            sb.append(PopupDetector.analyze(f, snap.windows, screen)).append('\n');
        }
        sb.append('\n').append(snap.describe());
        DiagLog.dump(this, name, sb.toString());
        DiagLog.log(this, "manual dump '" + name + "': " + floating.size() + " floating window(s)");
    }

    void dumpLater(long delayMs) {
        h.postDelayed(() -> dumpNow("manual"), delayMs);
    }

    TouchBlocker blocker() { return blocker; }

    /** CI only: one of this app's own injected taps, through the blocker's pass-through gap. */
    void debugTap(int x, int y) {
        DiagLog.log(this, "debug self-tap at " + x + "," + y);
        tap(x, y, currentScreen());
    }
}
