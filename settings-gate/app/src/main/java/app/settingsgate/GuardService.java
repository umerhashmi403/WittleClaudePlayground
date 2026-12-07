package app.settingsgate;

import android.accessibilityservice.AccessibilityService;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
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
    private final Handler handler = new Handler(Looper.getMainLooper());
    private ContentObserver observer;
    private long lastKick;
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
        Gate.enforce(this);
        checkActiveWindow();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        CharSequence pkg = event.getPackageName();
        if (pkg != null && isGuarded(pkg.toString())) {
            kick();
            return;
        }
        if (event.getEventType() == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            checkActiveWindow();
        }
    }

    private boolean isGuarded(String pkg) {
        Set<String> g = Gate.guardedNow(this);
        return !g.isEmpty() && g.contains(pkg);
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
        if (p != null && isGuarded(p)) kick();
    }

    /** Back until the guarded window is gone (also closes pop-up/freeform windows), then Home. */
    private void kick() {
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
                } else {
                    performGlobalAction(GLOBAL_ACTION_HOME);
                }
            }
        }, 120);
        if (now - lastToast > 4000) {
            lastToast = now;
            Toast.makeText(this, R.string.support_message, Toast.LENGTH_SHORT).show();
        }
        Log.i(Gate.TAG, "guard closed a locked window");
    }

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
        if (observer != null) getContentResolver().unregisterContentObserver(observer);
        Gate.restoreAccessibility(getApplicationContext());
        super.onDestroy();
    }
}
