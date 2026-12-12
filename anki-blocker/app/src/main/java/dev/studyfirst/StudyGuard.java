package dev.studyfirst;

import android.accessibilityservice.AccessibilityService;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import java.util.List;

/** Opt-in, reversible foreground redirection. No input injection or screen-text access. */
public final class StudyGuard extends AccessibilityService {
    private final Handler main = new Handler(Looper.getMainLooper());
    private Plan plan;
    private long lastRedirect;
    private int secondaryWindow = -1;
    private long secondarySince;
    private boolean registered;
    static volatile boolean connected;
    private final Runnable inspect = this::inspectWindows;
    private final Runnable rollover = this::scheduleCheck;
    private final BroadcastReceiver changes = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) {
                Plan.endSession();
                secondaryWindow = -1;
                main.removeCallbacks(inspect);
                main.removeCallbacks(rollover);
            } else scheduleCheck();
        }
    };

    @Override protected void onServiceConnected() {
        super.onServiceConnected();
        plan = new Plan(this);
        if (!registered) {
            IntentFilter f = new IntentFilter();
            f.addAction(Intent.ACTION_SCREEN_ON);
            f.addAction(Intent.ACTION_SCREEN_OFF);
            f.addAction(Intent.ACTION_USER_PRESENT);
            f.addAction(Intent.ACTION_TIME_CHANGED);
            f.addAction(Intent.ACTION_TIMEZONE_CHANGED);
            f.addAction(Intent.ACTION_DATE_CHANGED);
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(changes, f, RECEIVER_NOT_EXPORTED);
            else registerReceiver(changes, f);
            registered = true;
        }
        connected = true;
        scheduleCheck();
    }

    private void scheduleCheck() {
        main.removeCallbacks(rollover);
        main.removeCallbacks(inspect);
        main.post(inspect);
        // Window boundaries occur on the minute. Password sessions can expire mid-minute.
        long untilMinute = 60_000L - Math.floorMod(System.currentTimeMillis(), 60_000L);
        main.postDelayed(rollover, Math.min(untilMinute, Plan.sessionRemaining()) + 50);
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent e) {
        if (plan == null || !plan.active()) return;
        CharSequence pkg = e.getPackageName();
        // A late event from a dismissed activity must not pull the user back from Home.
        // Recheck the current window even for packages that were blocked a moment ago.
        main.removeCallbacks(inspect);
        main.postDelayed(inspect, 120);
        if (e.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                && pkg != null && plan.blocked(pkg.toString()) && e.getEventTime() > lastRedirect
                && stillForeground(pkg.toString(), e.getWindowId())) {
            redirect(pkg.toString());
        }
    }

    private boolean stillForeground(String pkg, int windowId) {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root != null) {
            boolean matches = pkg.equals(String.valueOf(root.getPackageName()));
            root.recycle();
            return matches;
        }
        // In the middle of a transition there may be a window but no root yet.
        boolean focused = false;
        for (AccessibilityWindowInfo win : getWindows()) {
            if (win.getId() == windowId && win.isFocused()) focused = true;
            win.recycle();
        }
        return focused;
    }

    private void inspectWindows() {
        if (plan == null || !plan.active()) return;
        String target = null;
        int windowId = -1;
        boolean focused = false;
        boolean reviewing = false;
        List<AccessibilityWindowInfo> windows = getWindows();
        for (AccessibilityWindowInfo win : windows) {
            if (win.getType() == AccessibilityWindowInfo.TYPE_APPLICATION) {
                AccessibilityNodeInfo root = win.getRoot();
                if (root != null) {
                    CharSequence pkg = root.getPackageName();
                    if (pkg != null && plan.blocked(pkg.toString()) && (target == null || win.isFocused())) {
                        target = pkg.toString();
                        windowId = win.getId();
                        focused = win.isFocused();
                    }
                    if (win.isFocused() && pkg != null && (getPackageName().contentEquals(pkg)
                            || Plan.SETTINGS_GATE.contentEquals(pkg)
                            || "com.android.settings".contentEquals(pkg))) reviewing = true;
                    root.recycle();
                }
            }
            win.recycle();
        }
        if (target == null || reviewing || focused) {
            secondaryWindow = -1;
            if (target != null && !reviewing) redirect(target);
            return;
        }
        // Separately visible apps still count. Confirm the same secondary window
        // persists beyond the transition before acting on an unfocused snapshot.
        long now = SystemClock.uptimeMillis();
        if (secondaryWindow != windowId) {
            secondaryWindow = windowId;
            secondarySince = now;
        }
        long remaining = 350 - (now - secondarySince);
        if (remaining > 0) main.postDelayed(inspect, remaining);
        else redirect(target);
    }

    private void redirect(String pkg) {
        long now = SystemClock.uptimeMillis();
        if (now - lastRedirect < 650) {
            main.removeCallbacks(inspect);
            main.postDelayed(inspect, 700);
            return;
        }
        lastRedirect = now;
        // HOME races the review activity on Android 15. Start the reviewer first,
        // then only use HOME if the blocked app is still focused after the transition.
        Intent i = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra("blocked", pkg);
        startActivity(i);
        main.postDelayed(() -> {
            if (lastRedirect != now || !plan.blocked(pkg)) return;
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root == null) return;
            if (pkg.equals(String.valueOf(root.getPackageName()))) performGlobalAction(GLOBAL_ACTION_HOME);
            root.recycle();
        }, 500);
    }

    @Override public void onInterrupt() {}
    @Override public void onDestroy() {
        connected = false;
        Plan.endSession();
        if (registered) unregisterReceiver(changes);
        main.removeCallbacksAndMessages(null);
        super.onDestroy();
    }
}
