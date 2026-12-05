package dev.wittle.popupcloser;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;

/**
 * Swallows the user's touches while a pop-up is being closed, so taps elsewhere can't dismiss the revealed
 * button menu or drag the window away mid-close.
 *
 * <p>Two layers:
 * <ul>
 *   <li>A full-screen {@code TYPE_ACCESSIBILITY_OVERLAY}. Accessibility overlays sit above every app window
 *   (pop-up view windows included), so touches aimed at the pop-up land on the overlay instead. System gesture
 *   navigation still works, because its gesture monitors receive touches independently of window order.</li>
 *   <li>On Android versions whose accessibility framework lets a service claim
 *   {@code InputDevice.SOURCE_TOUCHSCREEN} motion events, those events are consumed before they reach the window
 *   system at all (this also blocks navigation gestures). It is switched off whenever this app makes its own tap.</li>
 * </ul>
 * Safety: blocking never lasts longer than {@link #MAX_BLOCK_MS}; after that there is a cooldown so the phone
 * can't be locked up by a pop-up that refuses to close.
 */
final class TouchBlocker {
    static final long MAX_BLOCK_MS = 5000;
    static final long COOLDOWN_MS = 4000;
    /** Touchscreen claiming is only attempted where the platform documents it (Android 15+). */
    static final int FILTER_MIN_SDK = 35;

    private final AccessibilityService svc;
    private final Handler h = new Handler(Looper.getMainLooper());
    private final WindowManager wm;
    private FrameLayout view;
    private WindowManager.LayoutParams lp;
    private boolean shown;
    private boolean filterOn;
    private long shownAt;
    private long cooldownUntil;
    private long maxMs = MAX_BLOCK_MS;
    private int holes;
    private long lastTouchLog;
    /** Set by the CI hook: keep blocking for a fixed time regardless of what the service is doing. */
    private boolean held;

    boolean useOverlay = true;
    boolean useFilter = Build.VERSION.SDK_INT >= FILTER_MIN_SDK;

    private final Runnable autoHide = () -> {
        DiagLog.log(svcCtx(), "BLOCK auto-release after " + maxMs + " ms");
        boolean wasHeld = held;
        held = false;
        hide(!wasHeld);
    };

    TouchBlocker(AccessibilityService svc) {
        this.svc = svc;
        this.wm = (WindowManager) svc.getSystemService(AccessibilityService.WINDOW_SERVICE);
    }

    private android.content.Context svcCtx() { return svc; }

    boolean isShown() { return shown; }

    /** Starts blocking. No-op if already blocking or still cooling down. */
    void show() {
        show(MAX_BLOCK_MS);
    }

    void show(long limitMs) {
        long now = SystemClock.uptimeMillis();
        if (shown || now < cooldownUntil) return;
        maxMs = limitMs;
        boolean overlayOk = !useOverlay || addOverlay();
        shown = true;
        shownAt = now;
        holes = 0;
        if (useFilter) setFilter(true);
        h.removeCallbacks(autoHide);
        h.postDelayed(autoHide, maxMs);
        DiagLog.log(svc, "BLOCK on overlay=" + (useOverlay && overlayOk) + " touchscreenFilter=" + filterOn
                + " limit=" + maxMs + "ms");
    }

    /** Stops blocking. */
    void hide() { hide(false); }

    private void hide(boolean timedOut) {
        if (!shown || held) return;
        h.removeCallbacks(autoHide);
        removeOverlay();
        setFilter(false);
        shown = false;
        if (timedOut) cooldownUntil = SystemClock.uptimeMillis() + COOLDOWN_MS;
        DiagLog.log(svc, "BLOCK off after " + (SystemClock.uptimeMillis() - shownAt) + " ms"
                + (timedOut ? " (cooldown " + COOLDOWN_MS + " ms)" : ""));
    }

    /** This app's own gesture; must call {@code done} once the gesture has completed or been cancelled. */
    interface HoleAction {
        void run(Runnable done);
    }

    /**
     * Runs {@code action} (which dispatches this app's own gesture) through a pass-through gap: injected gestures
     * are hit-tested like real touches, so they would otherwise land on our own overlay. Switching the touchscreen
     * claim off makes the system rebuild its accessibility input filter, which cancels any gesture in flight, so
     * the gesture starts only after a settling delay and the gap stays open until the gesture reports back.
     */
    void withHole(HoleAction action) {
        if (!shown) {
            action.run(() -> { });
            return;
        }
        holes++;
        setTouchable(false);
        setFilter(false);
        final boolean[] closed = {false};
        final Runnable close = () -> {
            if (closed[0]) return;
            closed[0] = true;
            if (--holes > 0 || !shown) return;
            setTouchable(true);
            if (useFilter) setFilter(true);
        };
        h.postDelayed(() -> action.run(() -> h.postDelayed(close, 150)), 250);
        h.postDelayed(close, 2000); // safety net if the gesture never reports back
    }

    /** Called from the service's onMotionEvent while touchscreen events are claimed. */
    void onClaimedMotion(MotionEvent e) {
        if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
            DiagLog.log(svc, "BLOCKED touch (touchscreen filter) at " + (int) e.getRawX() + "," + (int) e.getRawY());
        }
    }

    // ------------------------------------------------------------------ overlay

    private boolean addOverlay() {
        if (view != null) return true;
        try {
            view = new FrameLayout(svc);
            view.setBackgroundColor(Color.argb(70, 0, 0, 0));
            TextView tv = new TextView(svc);
            tv.setText("Closing pop-up…");
            tv.setTextColor(Color.WHITE);
            tv.setTextSize(16);
            tv.setPadding(40, 24, 40, 24);
            tv.setBackgroundColor(Color.argb(170, 0, 0, 0));
            FrameLayout.LayoutParams tlp = new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER_HORIZONTAL | Gravity.BOTTOM);
            tlp.bottomMargin = 220;
            view.addView(tv, tlp);
            view.setOnTouchListener((v, ev) -> {
                if (ev.getActionMasked() == MotionEvent.ACTION_DOWN) {
                    long now = SystemClock.uptimeMillis();
                    if (now - lastTouchLog > 150) {
                        lastTouchLog = now;
                        DiagLog.log(svc, "BLOCKED touch (overlay) at " + (int) ev.getRawX() + "," + (int) ev.getRawY());
                    }
                }
                return true; // consume everything
            });
            lp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.START;
            if (Build.VERSION.SDK_INT >= 28) {
                lp.layoutInDisplayCutoutMode = Build.VERSION.SDK_INT >= 30
                        ? WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                        : WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            }
            if (Build.VERSION.SDK_INT >= 30) lp.setFitInsetsTypes(0); // cover the status and navigation bars too
            lp.setTitle("PopupCloserTouchBlocker");
            wm.addView(view, lp);
            return true;
        } catch (RuntimeException e) {
            DiagLog.log(svc, "BLOCK overlay failed: " + e);
            view = null;
            return false;
        }
    }

    private void removeOverlay() {
        if (view == null) return;
        try {
            wm.removeViewImmediate(view);
        } catch (RuntimeException ignored) { }
        view = null;
    }

    private void setTouchable(boolean touchable) {
        if (view == null || lp == null) return;
        if (touchable) lp.flags &= ~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
        else lp.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
        try {
            wm.updateViewLayout(view, lp);
        } catch (RuntimeException ignored) { }
    }

    // ------------------------------------------------------------------ touchscreen claim (Android 15+)

    private void setFilter(boolean on) {
        if (Build.VERSION.SDK_INT < 34) return;
        if (on == filterOn) return;
        try {
            AccessibilityServiceInfo info = svc.getServiceInfo();
            if (info == null) return;
            info.setMotionEventSources(on ? InputDevice.SOURCE_TOUCHSCREEN : 0);
            svc.setServiceInfo(info);
            filterOn = on;
        } catch (RuntimeException e) {
            DiagLog.log(svc, "BLOCK touchscreen filter unavailable: " + e);
            useFilter = false;
            filterOn = false;
        }
    }

    /** CI only: block for {@code ms} with the chosen layers, ignoring the service's own show/hide calls. */
    void debugHold(long ms, boolean overlay, boolean filter) {
        held = false;
        hide(false);
        cooldownUntil = 0;
        useOverlay = overlay;
        useFilter = filter && Build.VERSION.SDK_INT >= 34;
        show(Math.min(ms, 15_000));
        held = true;
    }

    /** CI only: restore the default layers after a hold. */
    void debugReset() {
        held = false;
        hide(false);
        cooldownUntil = 0;
        useOverlay = true;
        useFilter = Build.VERSION.SDK_INT >= FILTER_MIN_SDK;
    }

    /** Releases everything immediately (service shutting down). */
    void release() {
        held = false;
        h.removeCallbacksAndMessages(null);
        removeOverlay();
        setFilter(false);
        shown = false;
    }
}
