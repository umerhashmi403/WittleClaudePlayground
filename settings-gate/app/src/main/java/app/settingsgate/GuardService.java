package app.settingsgate;

import android.accessibilityservice.AccessibilityService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import android.app.ActivityManager;
import android.app.KeyguardManager;
import android.os.PowerManager;
import java.util.ArrayList;
import java.util.List;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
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


/**
 * The watchdog. Every few seconds and on every window change it checks the protected apps'
 * expected permissions and device admins (the lockdown and the tripwire act on what it finds),
 * switches kept accessibility services straight back on, samples screen time for daily limits,
 * and closes apps whose time is up (Back, then Home) if Android won't pause them.
 *
 * Since 2.8 it no longer closes Settings: blocking Settings is left to other blockers, and
 * Settings Gate punishes tampering instead.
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
                BlockerLog.noteRunning(app);
                BlockerLog.checkForegroundServices(app);
                Diagnostics.tick(app);
                if (Gate.checkRestoreComplete(app)) return;
                Gate.expireRestoreSession(app);
                Gate.relockIfEnded(app);
                Gate.checkUnpaused(app);
                Gate.checkWatch(app);
                Gate.refreshUnlockWarnings(app);
                Sites.check(app);
                Installs.check(app, false);
                Gate.checkAdmins(app);
                if (Gate.inLockdown(app)) Gate.endCalls(app);
            });
            // An out-of-time app that survived its close (a slow start can swallow the Back
            // press and then send no further event) is closed here.
            checkActiveWindow();
            // Every second while a restore session is open, so the restart follows the last
            // switch almost at once; every 3 seconds otherwise.
            handler.postDelayed(this, Gate.restoreSessionActive(getApplicationContext()) ? 1000 : 3000);
        }
    };
    private long lastToast;
    /** A new app while app installs are locked is hidden at once (2.11), not at the next look. */
    private final BroadcastReceiver packages = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)) return; // an update
            Context app = getApplicationContext();
            adminChecks.execute(() -> {
                Installs.check(app, true);
                Sites.check(app); // a new browser is paused at once too
            });
        }
    };
    private boolean packagesRegistered;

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
        if (!packagesRegistered) {
            IntentFilter f = new IntentFilter(Intent.ACTION_PACKAGE_ADDED);
            f.addDataScheme("package");
            try {
                registerReceiver(packages, f);
                packagesRegistered = true;
            } catch (RuntimeException e) {
                Log.w(Gate.TAG, "package receiver", e);
            }
        }
        handler.removeCallbacks(adminPoll);
        handler.postDelayed(adminPoll, 3000);
        Log.i(Gate.TAG, "watchdog connected at uptime " + SystemClock.uptimeMillis() / 1000 + " s");
        Gate.enforce(this);
        checkActiveWindow();
    }

    /**
     * Diagnostics: closes the notification shade, then writes down every window on screen with
     * its views. False if the watchdog isn't running.
     */
    static boolean captureScreen(String why) {
        GuardService s = instance;
        if (s == null) return false;
        s.handler.post(() -> {
            if (android.os.Build.VERSION.SDK_INT >= 31) {
                s.performGlobalAction(GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE);
            }
            s.handler.postDelayed(() -> {
                final List<AccessibilityWindowInfo> windows = s.getWindows();
                s.adminChecks.execute(() -> Diagnostics.captureWindows(s.getApplicationContext(), windows, why));
                Toast.makeText(s, "Screen captured for diagnostics", Toast.LENGTH_SHORT).show();
            }, 900);
        });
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
        // An app's notifications and announcements aren't screens; only window events count.
        if (pkg != null && isBlocked(pkg.toString())
                && type != AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED
                && type != AccessibilityEvent.TYPE_ANNOUNCEMENT) {
            kick(pkg.toString());
            return;
        }
        if (event.getEventType() == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            checkActiveWindow();
        }
    }

    /** Closed on sight: apps out of time today (Settings is never closed). */
    private boolean isBlocked(String pkg) {
        return Limits.isBlocked(pkg);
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
        if (p != null && isBlocked(p)) {
            kick(p);
            return;
        }
        // Its screen can also sit under another window, such as a system dialog.
        String under = blockedWindowPackage();
        if (under != null) kick(under);
    }

    /** True if any window on screen (split screen, pop-up view included) is an out-of-time app's. */
    private boolean blockedWindowShown() {
        return blockedWindowPackage() != null;
    }

    private String blockedWindowPackage() {
        try {
            for (AccessibilityWindowInfo w : getWindows()) {
                // App screens only, so an app's own floating overlay can't cause a loop of Backs.
                if (w.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
                AccessibilityNodeInfo r = w.getRoot();
                if (r != null && r.getPackageName() != null
                        && isBlocked(r.getPackageName().toString())) {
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
     * Back until the out-of-time window is gone, then Home if one is still showing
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
                if (p != null && isBlocked(p) && tries++ < 6) {
                    performGlobalAction(GLOBAL_ACTION_BACK);
                    handler.postDelayed(this, 120);
                } else if (p == null || isBlocked(p) || blockedWindowShown()) {
                    performGlobalAction(GLOBAL_ACTION_HOME);
                }
            }
        }, 120);
        if (now - lastToast > 4000) {
            lastToast = now;
            Toast.makeText(this, Limits.label(this, pkg) + ": time's up for today",
                    Toast.LENGTH_SHORT).show();
        }
        // Look again shortly: a screen that was still starting may only appear after the Back.
        for (long d : RECHECK_MS) handler.postDelayed(recheck, d);
        Log.i(Gate.TAG, "watchdog closed an out-of-time app");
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
        if (packagesRegistered) {
            try {
                unregisterReceiver(packages);
            } catch (RuntimeException ignored) {
            }
            packagesRegistered = false;
        }
        Gate.restoreAccessibility(getApplicationContext());
        super.onDestroy();
    }
}
