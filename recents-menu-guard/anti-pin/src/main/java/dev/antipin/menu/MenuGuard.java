package dev.antipin.menu;

import android.accessibilityservice.AccessibilityService;
import android.app.ActivityManager;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import java.util.List;
import java.util.regex.Pattern;

public final class MenuGuard extends AccessibilityService {
    static SharedPreferences status(Context context) {
        return context.getSharedPreferences("status", Context.MODE_PRIVATE);
    }

    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean pinned;
    private boolean actionAttempted;
    private long verifyAt;
    private ActivityManager activityManager;
    private final Runnable poll = new Runnable() {
        @Override public void run() {
            inspectPinState(false);
            if (!pinned) inspectActiveMenu();
            inspectActiveAppsPanel(true, "poll");
            handler.postDelayed(this, 750);
        }
    };

    @Override protected void onServiceConnected() {
        activityManager = getSystemService(ActivityManager.class);
        status(this).edit().putLong("connected", System.currentTimeMillis()).apply();
        handler.removeCallbacks(poll);
        handler.post(poll);
    }

    @Override public void onSystemActionsChanged() {
        inspectPinState(true);
    }

    private void inspectPinState(boolean actionsChanged) {
        if (activityManager == null) return;
        boolean active = activityManager.getLockTaskModeState() == ActivityManager.LOCK_TASK_MODE_PINNED;
        if (verifyAt != 0 && (!active || SystemClock.uptimeMillis() >= verifyAt)) {
            savePinResult(active ? "Action accepted; still pinned at follow-up"
                    : "Action accepted; pinning subsequently ended");
            verifyAt = 0;
        }
        if (!active) {
            pinned = false;
            actionAttempted = false;
            return;
        }
        if (actionAttempted || (pinned && !actionsChanged)) return;
        if (!pinned) status(this).edit().putLong("pinSeen", System.currentTimeMillis()).apply();
        pinned = true;
        if (Build.VERSION.SDK_INT < 30) {
            savePinResult("Pinning detected; system action list requires Android 11");
            return;
        }
        for (AccessibilityNodeInfo.AccessibilityAction action : getSystemActions()) {
            CharSequence label = action.getLabel();
            if (equalsLabel("Unpin app", label) || equalsLabel("Unpin this app", label)
                    || equalsLabel("Unpin screen", label) || equalsLabel("Stop screen pinning", label)) {
                actionAttempted = true;
                boolean accepted = performGlobalAction(action.getId());
                savePinResult(accepted ? "Action accepted; checking pin state" : "Unpin action declined");
                if (accepted) verifyAt = SystemClock.uptimeMillis() + 1500;
                return;
            }
        }
        savePinResult("Pinning detected; no recognized system unpin action");
    }

    private void savePinResult(String value) {
        SharedPreferences prefs = status(this);
        if (!value.equals(prefs.getString("pinResult", "")))
            prefs.edit().putString("pinResult", value).apply();
    }

    private String recheckTrigger = "recheck";
    private boolean recheckPending;
    private final Runnable checkAfterLayout = () -> {
        recheckPending = false;
        inspectActiveMenu();
        inspectActiveAppsPanel(true, recheckTrigger);
    };

    // Throttle, not debounce: System UI sends a steady stream of content
    // events while a dialog animates in, and restarting the delay on each
    // one would postpone the check until the stream stops.
    private void scheduleRecheck(String trigger) {
        recheckTrigger = trigger;
        if (recheckPending) return;
        recheckPending = true;
        handler.postDelayed(checkAfterLayout, 65);
    }

    @Override public void onDestroy() {
        handler.removeCallbacks(checkAfterLayout);
        recheckPending = false;
        handler.removeCallbacks(poll);
        activityManager = null;
        super.onDestroy();
    }

    // Never retain window nodes, app names or screen text between events.
    private int lastWindow = -1;
    private long lastRequestTime;

    @Override public void onAccessibilityEvent(AccessibilityEvent event) {
        int type = event.getEventType();
        if (type == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            // Window-change events carry no package (so the service declares no
            // package filter) and can carry an event time of 0, so use arrival time.
            // The Active apps dialog can open over the shade without becoming
            // the active window.
            lastWindowEvent = SystemClock.uptimeMillis();
            scheduleRecheck("window change");
            return;
        }
        // Events from other apps are ignored here, unread.
        if (!isMenuHost(event.getPackageName())) return;
        boolean stateChange = type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED;
        if (stateChange) lastWindowEvent = SystemClock.uptimeMillis();
        inspectActiveMenu();
        // Content changes in System UI are frequent (clock, notifications), so
        // only a window state change pays for a scan of every window.
        inspectActiveAppsPanel(stateChange, stateChange ? "state event" : "content event");
        // The launcher's click event can precede the popup's accessible layout.
        scheduleRecheck("recheck");
    }

    private void inspectActiveMenu() {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return;
        try {
            if (!isMenuHost(root.getPackageName())) return;
            long now = SystemClock.uptimeMillis();
            if (root.getWindowId() == lastWindow && now - lastRequestTime < 180) return;
            if (!isRecentsMenu(root)) return;
            lastWindow = root.getWindowId();
            lastRequestTime = now;
            boolean accepted = performGlobalAction(GLOBAL_ACTION_BACK);
            SharedPreferences prefs = status(this);
            prefs.edit().putInt("requests", prefs.getInt("requests", 0) + 1)
                    .putLong("lastRequest", System.currentTimeMillis())
                    .putBoolean("accepted", accepted).apply();
        } finally {
            root.recycle();
        }
    }

    private static boolean isMenuHost(CharSequence name) {
        if (name == null) return false;
        return "com.sec.android.app.launcher".contentEquals(name)
                || "com.android.systemui".contentEquals(name)
                || "com.android.launcher3".contentEquals(name)
                || "com.google.android.apps.nexuslauncher".contentEquals(name);
    }

    private static boolean isRecentsMenu(AccessibilityNodeInfo root) {
        // Launcher3 exposes a dedicated task menu container even when actions
        // such as Pin or Split screen are unavailable for the selected task.
        String pkg = root.getPackageName().toString();
        if (pkg.equals("com.android.launcher3") || pkg.equals("com.google.android.apps.nexuslauncher")) {
            List<AccessibilityNodeInfo> panels = root.findAccessibilityNodeInfosByViewId(pkg + ":id/menu_option_layout");
            boolean visible = false;
            for (AccessibilityNodeInfo panel : panels) {
                visible |= panel.isVisibleToUser();
                panel.recycle();
            }
            if (visible) return true;
        }
        // App info may be an unlabeled icon on One UI. Two independent
        // Recents commands identify that popup even with screen pinning off.
        int matches = 0;
        if (hasMenuLabel(root, "split", "split screen", "split top", "split left",
                "open in split screen view", "open in split screen")) matches++;
        if (hasMenuLabel(root, "pop", "open in pop up view", "open in popup view")) matches++;
        if (matches >= 2) return true;
        if (hasMenuLabel(root, "open", "keep open", "keep open for quick launching",
                "stop keeping open", "unlock this app")
                || hasMenuLabel(root, "lock", "lock this app", "unlock this app")) matches++;
        if (matches >= 2) return true;
        if (hasMenuLabel(root, "pin", "pin", "pin app", "pin this app", "pin to screen")) matches++;
        return matches >= 2 || (matches == 1 && hasMenuLabel(root, "app info", "app info"));
    }

    private static boolean hasMenuLabel(AccessibilityNodeInfo root, String query, String... labels) {
        List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByText(query);
        boolean found = false;
        for (AccessibilityNodeInfo node : nodes) {
            if (!found && node.isVisibleToUser()) {
                found = matchesMenuLabel(node.getText(), labels)
                        || matchesMenuLabel(node.getContentDescription(), labels);
            }
            node.recycle();
        }
        return found;
    }

    private static boolean matchesMenuLabel(CharSequence value, String[] labels) {
        if (value == null) return false;
        String normalized = value.toString().toLowerCase(java.util.Locale.ROOT)
                .replaceAll("[\\p{Pd}\\s]+", " ").trim();
        for (String part : normalized.split(",")) {
            for (String label : labels) {
                if (label.equals(part.trim())) return true;
            }
        }
        return false;
    }

    // ---- Active apps panel ----
    // Stock System UI (Android 13+) shows a dialog titled "Active apps" whose
    // rows carry a Stop button with a dedicated view id, plus a Done button.
    // One UI's panel is matched by its English title and Done label.
    private static final String STOCK_STOP_ID = "com.android.systemui:id/fgs_manager_app_item_stop_button";
    private static final Pattern PANEL_TITLE = Pattern.compile("(\\d+ )?active apps?( \\(\\d+\\))?");
    private static final Pattern DONE = Pattern.compile("done");
    private int lastPanelWindow = -1;
    private long lastPanelTime;
    // Arrival uptime of the latest window change, to report how quickly the panel was handled.
    private long lastWindowEvent;

    private void inspectActiveAppsPanel(boolean allWindows, String trigger) {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root != null) {
            try {
                if (dismissActiveApps(root, trigger)) return;
            } finally {
                root.recycle();
            }
        }
        if (!allWindows) return;
        // Needs flagRetrieveInteractiveWindows; otherwise the list is empty.
        List<AccessibilityWindowInfo> windows = getWindows();
        boolean handled = false;
        for (AccessibilityWindowInfo window : windows) {
            int type = window.getType();
            if (!handled && type != AccessibilityWindowInfo.TYPE_INPUT_METHOD
                    && type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) {
                AccessibilityNodeInfo windowRoot = window.getRoot();
                if (windowRoot != null) {
                    try {
                        handled = dismissActiveApps(windowRoot, trigger);
                    } finally {
                        windowRoot.recycle();
                    }
                }
            }
            window.recycle();
        }
    }

    private boolean dismissActiveApps(AccessibilityNodeInfo root, String trigger) {
        if (!isMenuHost(root.getPackageName()) || !isActiveAppsPanel(root)) return false;
        long now = SystemClock.uptimeMillis();
        boolean sameWindow = root.getWindowId() == lastPanelWindow;
        // Give a request time to close the panel before asking again.
        if (sameWindow && now - lastPanelTime < 400) return true;
        // If the same panel is still open shortly after a request, use Back.
        boolean retry = sameWindow && now - lastPanelTime < 3000;
        lastPanelWindow = root.getWindowId();
        lastPanelTime = now;
        boolean clicked = !retry && clickDone(root);
        boolean accepted = clicked || performGlobalAction(GLOBAL_ACTION_BACK);
        String result = clicked ? "Done click accepted"
                : retry ? (accepted ? "Still open; Back accepted" : "Still open; Back declined")
                : (accepted ? "Done not found; Back accepted" : "Done not found; Back declined");
        long latency = lastWindowEvent == 0 || now - lastWindowEvent > 5000 ? -1 : now - lastWindowEvent;
        SharedPreferences prefs = status(this);
        prefs.edit().putInt("panelRequests", prefs.getInt("panelRequests", 0) + 1)
                .putLong("lastPanelRequest", System.currentTimeMillis())
                .putLong("panelLatencyMs", latency)
                .putString("panelTrigger", trigger)
                .putString("panelResult", result).apply();
        return true;
    }

    private static boolean isActiveAppsPanel(AccessibilityNodeInfo root) {
        // This row exists only in the Active apps dialog, so its presence is
        // enough, even before the dialog's entry animation makes it visible.
        List<AccessibilityNodeInfo> stops = root.findAccessibilityNodeInfosByViewId(STOCK_STOP_ID);
        boolean stockRow = !stops.isEmpty();
        for (AccessibilityNodeInfo stop : stops) stop.recycle();
        if (stockRow) return true;
        return hasText(root, "active app", PANEL_TITLE) && hasText(root, "done", DONE);
    }

    private static boolean clickDone(AccessibilityNodeInfo root) {
        List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByText("done");
        boolean clicked = false;
        for (AccessibilityNodeInfo node : nodes) {
            if (!clicked && node.isVisibleToUser()
                    && (matches(node.getText(), DONE) || matches(node.getContentDescription(), DONE))) {
                clicked = clickSelfOrAncestor(node);
            }
            node.recycle();
        }
        return clicked;
    }

    // The label can sit inside a clickable container rather than being the button.
    private static boolean clickSelfOrAncestor(AccessibilityNodeInfo node) {
        if (node.isClickable() && node.isEnabled())
            return node.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        AccessibilityNodeInfo current = node.getParent();
        for (int depth = 0; current != null && depth < 3; depth++) {
            if (current.isClickable() && current.isEnabled()) {
                boolean accepted = current.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                current.recycle();
                return accepted;
            }
            AccessibilityNodeInfo parent = current.getParent();
            current.recycle();
            current = parent;
        }
        if (current != null) current.recycle();
        return false;
    }

    private static boolean hasText(AccessibilityNodeInfo root, String query, Pattern pattern) {
        List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByText(query);
        boolean found = false;
        for (AccessibilityNodeInfo node : nodes) {
            if (!found && node.isVisibleToUser()) {
                found = matches(node.getText(), pattern) || matches(node.getContentDescription(), pattern);
            }
            node.recycle();
        }
        return found;
    }

    private static boolean matches(CharSequence value, Pattern pattern) {
        if (value == null) return false;
        String normalized = value.toString().toLowerCase(java.util.Locale.ROOT)
                .replaceAll("[\\p{Pd}\\s]+", " ").trim();
        return pattern.matcher(normalized).matches();
    }

    private static boolean equalsLabel(String label, CharSequence actual) {
        return actual != null && label.equalsIgnoreCase(actual.toString().trim());
    }

    @Override public void onInterrupt() {}
}
