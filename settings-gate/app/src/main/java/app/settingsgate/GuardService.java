package app.settingsgate;

import android.accessibilityservice.AccessibilityService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import android.app.ActivityManager;
import android.app.KeyguardManager;
import android.os.PowerManager;
import java.util.ArrayList;
import java.util.List;
import android.content.Context;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import android.widget.Toast;

import java.util.Set;

/**
 * The Settings guard. While Settings is locked, any window from a guarded app (Settings,
 * Settings search) is closed at once: Back until it is gone, then Home. Android 15 and later
 * won't let a device owner suspend Settings, so this is the lock there.
 *
 * It also watches the accessibility settings and switches kept services straight back on.
 */
public class GuardService extends AccessibilityService {
    private static volatile GuardService instance;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private ContentObserver observer;
    private long lastKick;
    private long lastAdminCheck;
    private final ExecutorService adminChecks = Executors.newSingleThreadExecutor();
    /** Also look every few seconds: an admin can be switched off without any screen change. */
    private final Runnable adminPoll = new Runnable() {
        @Override
        public void run() {
            // Daily limits: what's on screen now (read here, on the main thread).
            final List<String> onScreen = appWindowPackages();
            final boolean screenOn = isScreenOn();
            adminChecks.execute(() -> {
                Context app = getApplicationContext();
                Limits.sample(app, onScreen, screenOn);
                if (Gate.checkRestoreComplete(app)) return;
                Gate.expireRestoreSession(app);
                Gate.checkWatch(app);
                Gate.checkAdmins(app);
                if (Gate.inLockdown(app)) Gate.endCalls(app);
            });
            // A guarded screen that survived its close (a slow start can swallow the Back
            // press and then send no further event) is closed here.
            checkActiveWindow();
            // Every second while a restore session is open, so the restart follows the last
            // switch almost at once; every 3 seconds otherwise.
            handler.postDelayed(this, Gate.restoreSessionActive(getApplicationContext()) ? 1000 : 3000);
        }
    };
    private long lastToast;

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        observer = new ContentObserver(handler) {
            @Override
            public void onChange(boolean selfChange, Uri uri) {
                Gate.restoreAccessibility(GuardService.this);
            }
        };
        getContentResolver().registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES),
                false, observer);
        getContentResolver().registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.ACCESSIBILITY_ENABLED), false, observer);
        instance = this;
        handler.removeCallbacks(adminPoll);
        handler.postDelayed(adminPoll, 3000);
        Log.i(Gate.TAG, "guard connected at uptime " + SystemClock.uptimeMillis() / 1000 + " s");
        Gate.enforce(this);
        checkActiveWindow();
    }

    /** Asks the running guard to look at the screen now (e.g. a Settings unlock just ended). */
    static boolean requestCheck() {
        GuardService s = instance;
        if (s == null) return false;
        s.handler.post(s::checkActiveWindow);
        return true;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        long now = SystemClock.uptimeMillis();
        if (now - lastAdminCheck > 700) {
            // Switching off a device admin ends on a Settings screen change, so window changes
            // are when to look (off the main thread: it's a system call).
            lastAdminCheck = now;
            adminChecks.execute(() -> {
                Context app = getApplicationContext();
                if (Gate.checkRestoreComplete(app)) return;
                Gate.checkWatch(app);
                Gate.checkAdmins(app);
            });
        }
        CharSequence pkg = event.getPackageName();
        int type = event.getEventType();
        // A guarded app's notifications and announcements aren't screens (Digital Wellbeing
        // posts them); only window events count.
        if (pkg != null && isGuarded(pkg.toString())
                && type != AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED
                && type != AccessibilityEvent.TYPE_ANNOUNCEMENT) {
            kick(pkg.toString());
            return;
        }
        if (event.getEventType() == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            checkActiveWindow();
        }
    }

    /** Closed on sight: guarded apps while Settings is locked, and apps out of time today. */
    private boolean isGuarded(String pkg) {
        Set<String> g = Gate.guardedNow(this);
        return (!g.isEmpty() && g.contains(pkg)) || Limits.isBlocked(pkg);
    }

    /** Packages with an app window on screen (split screen, pop-up view and PiP included). */
    private List<String> appWindowPackages() {
        List<String> out = new ArrayList<>();
        try {
            for (AccessibilityWindowInfo w : getWindows()) {
                if (w.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
                AccessibilityNodeInfo r = w.getRoot();
                if (r != null && r.getPackageName() != null) out.add(r.getPackageName().toString());
            }
        } catch (RuntimeException ignored) {
        }
        return out;
    }

    private boolean isScreenOn() {
        try {
            PowerManager pm = getSystemService(PowerManager.class);
            KeyguardManager km = getSystemService(KeyguardManager.class);
            return pm != null && pm.isInteractive() && (km == null || !km.isKeyguardLocked());
        } catch (RuntimeException e) {
            return false;
        }
    }

    private String activePackage() {
        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root == null) return null;
            CharSequence p = root.getPackageName();
            return p == null ? null : p.toString();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private void checkActiveWindow() {
        String p = activePackage();
        if (p != null && isGuarded(p)) {
            kick(p);
            return;
        }
        // A guarded screen can also sit under another window, such as a system dialog.
        String under = guardedWindowPackage();
        if (under != null) kick(under);
    }

    /** True if any window on screen (split screen, pop-up view included) is a guarded app's. */
    private boolean guardedWindowShown() {
        return guardedWindowPackage() != null;
    }

    private String guardedWindowPackage() {
        try {
            for (AccessibilityWindowInfo w : getWindows()) {
                // App screens only, so an app's own floating overlay can't cause a loop of Backs.
                if (w.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
                AccessibilityNodeInfo r = w.getRoot();
                if (r != null && r.getPackageName() != null
                        && isGuarded(r.getPackageName().toString())) {
                    return r.getPackageName().toString();
                }
            }
        } catch (RuntimeException ignored) {
        }
        return null;
    }

    private boolean anythingPinned() {
        try {
            ActivityManager am = getSystemService(ActivityManager.class);
            return am.getLockTaskModeState() != ActivityManager.LOCK_TASK_MODE_NONE;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Back until the guarded window is gone, then Home if any guarded window is still showing
     * (pop-up or split-screen). A pinned screen can't be left, so then the phone restarts.
     */
    private void kick(String pkg) {
        if (anythingPinned()) {
            Gate.onPinned(this, pkg);
            return;
        }
        long now = SystemClock.uptimeMillis();
        if (now - lastKick < 250) return;
        lastKick = now;
        performGlobalAction(GLOBAL_ACTION_BACK);
        handler.postDelayed(new Runnable() {
            int tries = 0;

            @Override
            public void run() {
                String p = activePackage();
                if (p != null && isGuarded(p) && tries++ < 6) {
                    performGlobalAction(GLOBAL_ACTION_BACK);
                    handler.postDelayed(this, 120);
                } else if (p == null || isGuarded(p) || guardedWindowShown()) {
                    performGlobalAction(GLOBAL_ACTION_HOME);
                }
            }
        }, 120);
        if (now - lastToast > 4000) {
            lastToast = now;
            Set<String> g = Gate.guardedNow(this);
            if (Limits.isBlocked(pkg) && !g.contains(pkg)) {
                Toast.makeText(this, Limits.label(this, pkg) + ": time's up for today",
                        Toast.LENGTH_SHORT).show();
            } else {
                Toast.makeText(this, R.string.support_message, Toast.LENGTH_SHORT).show();
            }
        }
        // Look again shortly: a screen that was still starting may only appear after the Back.
        for (long d : RECHECK_MS) handler.postDelayed(recheck, d);
        Log.i(Gate.TAG, "guard closed a locked window");
    }

    private static final long[] RECHECK_MS = {700, 1500, 3000, 6000};
    private final Runnable recheck = this::checkActiveWindow;

    @Override
    public void onInterrupt() {
    }

    @Override
    public boolean onUnbind(android.content.Intent intent) {
        // Switched off: put it back (if allowed) while this process is still alive.
        handler.post(() -> Gate.restoreAccessibility(getApplicationContext()));
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        if (instance == this) instance = null;
        handler.removeCallbacks(adminPoll);
        adminChecks.shutdown();
        if (observer != null) getContentResolver().unregisterContentObserver(observer);
        Gate.restoreAccessibility(getApplicationContext());
        super.onDestroy();
    }
}
