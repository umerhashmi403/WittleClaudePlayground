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

import java.time.Duration;
import java.time.ZonedDateTime;
import java.util.List;

/** Opt-in, reversible foreground redirection. No input injection or screen-text access. */
public final class StudyGuard extends AccessibilityService {
    private final Handler main = new Handler(Looper.getMainLooper());
    private Plan plan;
    private long lastRedirect;
    private boolean registered;
    static volatile boolean connected;
    private final Runnable inspect = this::inspectWindows;
    private final Runnable rollover = this::scheduleCheck;
    private final BroadcastReceiver changes = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) { scheduleCheck(); }
    };

    @Override protected void onServiceConnected() {
        super.onServiceConnected();
        plan = new Plan(this);
        if (!registered) {
            IntentFilter f = new IntentFilter();
            f.addAction(Intent.ACTION_SCREEN_ON);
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
        ZonedDateTime now = ZonedDateTime.now();
        ZonedDateTime next = now.toLocalDate().atTime(Policy.RESET_HOUR, 0).atZone(now.getZone());
        if (!next.isAfter(now)) next = next.plusDays(1);
        main.postDelayed(rollover, Duration.between(now, next).toMillis() + 100);
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent e) {
        if (plan == null || !plan.locked()) return;
        CharSequence pkg = e.getPackageName();
        if (e.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                && pkg != null && plan.blocked(pkg.toString())) {
            redirect(pkg.toString());
        }
        // A separate window may be visible even if another app keeps focus.
        main.removeCallbacks(inspect);
        main.postDelayed(inspect, 120);
    }

    private void inspectWindows() {
        if (plan == null || !plan.locked()) return;
        String target = null;
        boolean reviewing = false;
        List<AccessibilityWindowInfo> windows = getWindows();
        for (AccessibilityWindowInfo win : windows) {
            if (win.getType() == AccessibilityWindowInfo.TYPE_APPLICATION) {
                AccessibilityNodeInfo root = win.getRoot();
                if (root != null) {
                    CharSequence pkg = root.getPackageName();
                    if (pkg != null && plan.blocked(pkg.toString())) target = pkg.toString();
                    if (win.isFocused() && pkg != null && (getPackageName().contentEquals(pkg)
                            || "com.android.settings".contentEquals(pkg))) reviewing = true;
                    root.recycle();
                }
            }
            win.recycle();
        }
        // Avoid a redirect loop on devices that retain floating windows over the reviewer.
        if (target != null && !reviewing) redirect(target);
    }

    private void redirect(String pkg) {
        long now = SystemClock.uptimeMillis();
        if (now - lastRedirect < 650) {
            main.removeCallbacks(inspect);
            main.postDelayed(inspect, 700);
            return;
        }
        lastRedirect = now;
        performGlobalAction(GLOBAL_ACTION_HOME);
        Intent i = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra("blocked", pkg);
        startActivity(i);
    }

    @Override public void onInterrupt() {}
    @Override public void onDestroy() {
        connected = false;
        if (registered) unregisterReceiver(changes);
        main.removeCallbacksAndMessages(null);
        super.onDestroy();
    }
}
