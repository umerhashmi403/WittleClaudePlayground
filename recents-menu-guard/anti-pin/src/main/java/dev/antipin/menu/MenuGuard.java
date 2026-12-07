package dev.antipin.menu;

import android.accessibilityservice.AccessibilityService;
import android.app.ActivityManager;
import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.provider.Settings;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.content.SharedPreferences;
import android.graphics.Rect;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

public final class MenuGuard extends AccessibilityService {
    static SharedPreferences status(Context context) {
        return context.getSharedPreferences("status", Context.MODE_PRIVATE);
    }

    // Settings. "blockRecents" defaults to on; there is no switch in the app.
    // The CI menu test turns it off with run-as to reach the card menu.
    static SharedPreferences config(Context context) {
        return context.getSharedPreferences("config", Context.MODE_PRIVATE);
    }

    private final Handler handler = new Handler(Looper.getMainLooper());

    // ---- Which app owns each window ----
    // Reading a window waits on the app that owns it, up to about 5 s if that
    // app is busy or frozen (seen on emulators: the guard's main thread stuck
    // 4-5 s behind a frozen foreground app, unable to block anything). So the
    // main thread reads only launcher and System UI windows. Owners come for
    // free from accessibility events (each names its window and app); a window
    // no event has named yet is read once on a separate thread to learn its owner.
    private final ConcurrentHashMap<Integer, String> windowOwners = new ConcurrentHashMap<>();
    private final Set<Integer> probing = ConcurrentHashMap.newKeySet();
    // When a window whose read came back empty may be read again.
    private final ConcurrentHashMap<Integer, Long> probeAfter = new ConcurrentHashMap<>();
    private final ExecutorService prober = Executors.newFixedThreadPool(2, task -> {
        Thread thread = new Thread(task, "guard-window-probe");
        thread.setDaemon(true);
        return thread;
    });

    private void noteOwner(int windowId, CharSequence pkg) {
        if (windowId < 0 || pkg == null) return;
        if (windowOwners.size() > 300) windowOwners.clear();
        String name = pkg.toString();
        // A launcher or System UI claim sticks: another app's event naming the
        // same window must not hide it from the guard.
        String previous = windowOwners.get(windowId);
        if (previous != null && isMenuHost(previous) && !isMenuHost(name)) return;
        windowOwners.put(windowId, name);
    }

    /** The window's root if a launcher or System UI owns it; otherwise null, without waiting on its app. */
    private AccessibilityNodeInfo hostRoot(AccessibilityWindowInfo window, String step) {
        int id = window.getId();
        String owner = windowOwners.get(id);
        if (owner == null) {
            probeOwner(id);
            return null;
        }
        if (!isMenuHost(owner)) return null;
        Diag.op(step + " (" + owner + ")");
        return window.getRoot();
    }

    /** Root of the active window, only if a launcher or System UI owns it. */
    private AccessibilityNodeInfo activeHostRoot(String step) {
        Diag.op(step + ": listing windows");
        AccessibilityNodeInfo root = null;
        for (AccessibilityWindowInfo window : getWindows()) {
            if (root == null && window.isActive()) root = hostRoot(window, step);
            window.recycle();
        }
        return root;
    }

    private void probeOwner(int windowId) {
        Long after = probeAfter.get(windowId);
        if (after != null && SystemClock.uptimeMillis() < after) return;
        if (!probing.add(windowId)) return;
        prober.execute(() -> {
            long start = SystemClock.uptimeMillis();
            String owner = null;
            try {
                for (AccessibilityWindowInfo window : getWindows()) {
                    if (window.getId() == windowId) {
                        AccessibilityNodeInfo root = window.getRoot();
                        if (root != null) {
                            owner = String.valueOf(root.getPackageName());
                            root.recycle();
                        }
                    }
                    window.recycle();
                }
            } catch (RuntimeException e) {
                owner = null;
            }
            long took = SystemClock.uptimeMillis() - start;
            if (owner == null) {
                // Empty read: a window can be listed before it has content. Never
                // record an owner from this; try again shortly (later if slow).
                probeAfter.put(windowId, SystemClock.uptimeMillis() + (took >= 1000 ? 15_000 : 500));
                if (probeAfter.size() > 300) probeAfter.clear();
            } else if (isMenuHost(owner)) {
                // A direct read naming a launcher or System UI wins.
                windowOwners.put(windowId, owner);
                probeAfter.remove(windowId);
            } else {
                windowOwners.putIfAbsent(windowId, owner);
                probeAfter.remove(windowId);
            }
            probing.remove(windowId);
            if (took >= 300) {
                Diag.log("probe", "window " + windowId + " (" + (owner == null ? "no content yet" : owner) + ") took " + took
                        + " ms to read; read off the main thread, so blocking was not held up");
            }
        });
    }
    private boolean pinned;
    private boolean actionAttempted;
    private long verifyAt;
    private ActivityManager activityManager;
    private final Runnable poll = new Runnable() {
        @Override public void run() {
            long now = SystemClock.uptimeMillis();
            if (lastPollAt != 0) maxPollGap = Math.max(maxPollGap, now - lastPollAt);
            lastPollAt = now;
            // About once a minute, restart the keep-alive service if it should be running.
            if (++pollCount % 80 == 0 && !KeepAliveService.running && KeepAliveService.adminActive(MenuGuard.this)) {
                KeepAliveService.start(MenuGuard.this, "guard check");
            }
            syncWatchdog();
            long t0 = SystemClock.uptimeMillis();
            Diag.op("pin check");
            inspectPinState(false);
            long t1 = SystemClock.uptimeMillis();
            if (!pinned) {
                inspectRecentsScreen("poll");
                long t2 = SystemClock.uptimeMillis();
                inspectActiveMenu();
                if (Diag.verbose()) {
                    Diag.checked("poll: Recents check", t2 - t1);
                    Diag.checked("poll: menu check", SystemClock.uptimeMillis() - t2);
                }
            }
            long t3 = SystemClock.uptimeMillis();
            inspectActiveAppsPanel(true, "poll");
            Diag.op("idle");
            if (Diag.verbose()) {
                Diag.checked("poll: pin check", t1 - t0);
                Diag.checked("poll: Active apps check", SystemClock.uptimeMillis() - t3);
            }
            handler.postDelayed(this, 750);
        }
    };

    private Watchdog watchdog;
    private BroadcastReceiver screenReceiver;

    // Detailed diagnostics can be switched on and off from the status screen.
    private void syncWatchdog() {
        if (Diag.verbose() && watchdog == null) {
            watchdog = new Watchdog(this);
            watchdog.start();
            screenReceiver = new BroadcastReceiver() {
                @Override public void onReceive(Context context, Intent intent) {
                    Diag.log("screen", String.valueOf(intent.getAction()).replace("android.intent.action.", ""));
                }
            };
            IntentFilter filter = new IntentFilter(Intent.ACTION_SCREEN_ON);
            filter.addAction(Intent.ACTION_SCREEN_OFF);
            filter.addAction(Intent.ACTION_USER_PRESENT);
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(screenReceiver, filter, Context.RECEIVER_EXPORTED);
            else registerReceiver(screenReceiver, filter);
        } else if (!Diag.verbose() && watchdog != null) {
            stopWatchdog();
        }
    }

    private void stopWatchdog() {
        if (watchdog != null) {
            watchdog.stop();
            watchdog = null;
        }
        if (screenReceiver != null) {
            unregisterReceiver(screenReceiver);
            screenReceiver = null;
        }
    }

    @Override public void onCreate() {
        super.onCreate();
        Diag.log("service", "created");
    }

    @Override public boolean onUnbind(Intent intent) {
        Diag.log("service", "unbound by Android (turned off, or the system is stopping it)");
        return super.onUnbind(intent);
    }

    @Override protected void onServiceConnected() {
        Diag.log("service", "connected; process up "
                + (SystemClock.uptimeMillis() - android.os.Process.getStartUptimeMillis()) / 1000
                + " s; detailed diagnostics " + (Diag.verbose() ? "on" : "off"));
        syncWatchdog();
        activityManager = getSystemService(ActivityManager.class);
        status(this).edit().putLong("connected", System.currentTimeMillis()).apply();
        handler.removeCallbacks(poll);
        handler.post(poll);
        maybeNudge();
        KeepAliveService.start(this, "accessibility connect");
    }

    // ---- After-boot nudge ----
    // After a reboot the guard reacts slowly until the app has been opened
    // once. So once per boot, right after unlock, open an activity that draws
    // nothing and closes at once.
    private BroadcastReceiver unlockReceiver;
    private final Runnable nudge = this::nudgeNow;

    private static int bootCount(Context context) {
        return Settings.Global.getInt(context.getContentResolver(), Settings.Global.BOOT_COUNT, -1);
    }

    private void maybeNudge() {
        if (!config(this).getBoolean("bootNudge", true)) return;
        int boot = bootCount(this);
        if (boot < 0 || status(this).getInt("nudgeOpenedBoot", -1) == boot) return;
        KeyguardManager keyguard = getSystemService(KeyguardManager.class);
        if (keyguard != null && keyguard.isKeyguardLocked()) {
            if (unlockReceiver != null) return;
            unlockReceiver = new BroadcastReceiver() {
                @Override public void onReceive(Context context, Intent intent) {
                    handler.removeCallbacks(nudge);
                    handler.postDelayed(nudge, 400);
                }
            };
            IntentFilter filter = new IntentFilter(Intent.ACTION_USER_PRESENT);
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(unlockReceiver, filter, Context.RECEIVER_EXPORTED);
            else registerReceiver(unlockReceiver, filter);
            return;
        }
        handler.removeCallbacks(nudge);
        handler.postDelayed(nudge, 400);
    }

    // Android can drop a background launch without an error (seen on a
    // Samsung phone and on the API 35 emulator when the service reconnected
    // just then). So the nudge only counts once the screen has really opened:
    // check after 3 s and retry, up to 4 attempts per boot.
    private int nudgeAttempts;
    private int nudgeAttemptBoot = -1;
    private final Runnable nudgeCheck = this::checkNudge;

    private void checkNudge() {
        int boot = bootCount(this);
        if (status(this).getInt("nudgeOpenedBoot", -1) == boot) return;
        Diag.log("nudge", "the invisible screen did not open within 3 s (attempt " + nudgeAttempts
                + "); Android may have blocked the launch" + (nudgeAttempts < 4 ? "; retrying" : "; giving up for this boot"));
        nudgeNow();
    }

    private void nudgeNow() {
        int boot = bootCount(this);
        SharedPreferences prefs = status(this);
        if (boot < 0 || prefs.getInt("nudgeOpenedBoot", -1) == boot) return;
        if (nudgeAttemptBoot != boot) {
            nudgeAttemptBoot = boot;
            nudgeAttempts = 0;
        }
        if (nudgeAttempts >= 4) return;
        nudgeAttempts++;
        String result;
        try {
            startActivity(new Intent(this, NudgeActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_NO_ANIMATION | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS));
            result = "started";
        } catch (RuntimeException e) {
            result = "failed: " + e.getClass().getSimpleName();
        }
        long requested = System.currentTimeMillis();
        result += " (attempt " + nudgeAttempts + ")";
        prefs.edit().putInt("nudgedBoot", boot).putLong("nudgeRequested", requested)
                .putString("nudgeResult", result).apply();
        Diag.log("nudge", "after-boot open requested: " + result);
        handler.removeCallbacks(nudgeCheck);
        handler.postDelayed(nudgeCheck, 3000);
        if (unlockReceiver != null) {
            unregisterReceiver(unlockReceiver);
            unlockReceiver = null;
        }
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
            if (pinned) Diag.log("pin", "screen pinning ended");
            pinned = false;
            actionAttempted = false;
            return;
        }
        if (actionAttempted || (pinned && !actionsChanged)) return;
        if (!pinned) {
            status(this).edit().putLong("pinSeen", System.currentTimeMillis()).apply();
            Diag.log("pin", "screen pinning detected (foreground app: " + Diag.foreground + ")");
        }
        pinned = true;
        if (Build.VERSION.SDK_INT >= 30) {
            // Record what the system offers while pinned, to find One UI's unpin action.
            StringBuilder offered = new StringBuilder();
            for (AccessibilityNodeInfo.AccessibilityAction action : getSystemActions()) {
                offered.append(offered.length() == 0 ? "" : ", ").append(action.getId()).append("=")
                        .append(action.getLabel());
            }
            Diag.log("pin", "system actions offered while pinned: " + offered);
        }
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
        Diag.log("pin", value);
        if (!value.equals(prefs.getString("pinResult", "")))
            prefs.edit().putString("pinResult", value).apply();
    }

    private String recheckTrigger = "recheck";
    private boolean recheckPending;
    private final Runnable checkAfterLayout = () -> {
        recheckPending = false;
        long t0 = SystemClock.uptimeMillis();
        inspectRecentsScreen(recheckTrigger);
        inspectActiveMenu();
        inspectActiveAppsPanel(true, recheckTrigger);
        Diag.op("idle");
        if (Diag.verbose()) Diag.checked("recheck after " + recheckTrigger, SystemClock.uptimeMillis() - t0);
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
        Diag.log("service", "destroyed");
        prober.shutdownNow();
        handler.removeCallbacks(nudgeCheck);
        stopWatchdog();
        handler.removeCallbacks(nudge);
        if (unlockReceiver != null) {
            unregisterReceiver(unlockReceiver);
            unlockReceiver = null;
        }
        handler.removeCallbacks(recentsFollowUp);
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
        CharSequence pkg = event.getPackageName();
        noteOwner(event.getWindowId(), pkg);
        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && pkg != null) {
            Diag.foreground = pkg.toString();
        }
        if (Diag.verbose()) {
            long delay = event.getEventTime() > 0 ? SystemClock.uptimeMillis() - event.getEventTime() : -1;
            Diag.event(pkg, type, delay, isMenuHost(pkg));
            long t0 = SystemClock.uptimeMillis();
            handleEvent(event, type);
            Diag.op("idle");
            Diag.checked("event handling", SystemClock.uptimeMillis() - t0);
        } else {
            handleEvent(event, type);
            Diag.op("idle");
        }
    }

    private void handleEvent(AccessibilityEvent event, int type) {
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
        // How long this event took to reach the guard after the launcher or
        // System UI sent it. A held-back process shows up here.
        if (event.getEventTime() > 0) lastEventDelay = SystemClock.uptimeMillis() - event.getEventTime();
        inspectRecentsScreen(stateChange ? "state event" : "content event");
        inspectActiveMenu();
        // Content changes in System UI are frequent (clock, notifications), so
        // only a window state change pays for a scan of every window.
        inspectActiveAppsPanel(stateChange, stateChange ? "state event" : "content event");
        // The launcher's click event can precede the popup's accessible layout.
        scheduleRecheck("recheck");
    }

    private void inspectActiveMenu() {
        AccessibilityNodeInfo root = activeHostRoot("menu check: reading the active window");
        if (root == null) return;
        try {
            if (!isMenuHost(root.getPackageName())) return;
            long now = SystemClock.uptimeMillis();
            if (root.getWindowId() == lastWindow && now - lastRequestTime < 180) return;
            if (!isRecentsMenu(root)) return;
            lastWindow = root.getWindowId();
            lastRequestTime = now;
            boolean accepted = performGlobalAction(GLOBAL_ACTION_BACK);
            Diag.log("menu", "app-icon menu in Recents: Back " + (accepted ? "accepted" : "declined"));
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

    // ---- Recents screen block ----
    // As soon as the Recents screen shows, request Back: from an app it
    // returns to that app, and it needs no search for a card. The launcher
    // can drop a Back that lands while Recents is still animating in, so if
    // Recents is still showing 250 ms later, request Back once more; then tap
    // the most visible task card (the app you came from); then request Home.
    private static final Pattern RECENTS_LABEL =
            Pattern.compile("close all|clear all|no recent apps|no recent items");
    private int recentsStep; // 0 idle, 1 Back, 2 second Back, 3 card tap, 4 Home
    private long recentsStepTime;
    private final Runnable recentsFollowUp = () -> inspectRecentsScreen("follow-up");

    private void inspectRecentsScreen(String trigger) {
        if (pinned || !config(this).getBoolean("blockRecents", true)) return;
        AccessibilityNodeInfo root = activeHostRoot("Recents check: reading the active window");
        long now = SystemClock.uptimeMillis();
        if (root == null) return;
        try {
            if (!isLauncher(root.getPackageName()) || !isRecentsScreen(root)) {
                // Recents has closed; the next opening starts again with Back.
                if (recentsStep != 0 && now - recentsStepTime > 200) recentsStep = 0;
                return;
            }
            boolean newSequence = recentsStep == 0 || now - recentsStepTime > 1500;
            if (!newSequence && now - recentsStepTime < (recentsStep == 4 ? 600 : 250)) return;
            String action;
            boolean accepted;
            if (newSequence) {
                recentsStep = 1;
                action = "Back";
                accepted = performGlobalAction(GLOBAL_ACTION_BACK);
            } else if (recentsStep == 1) {
                recentsStep = 2;
                action = "Second Back";
                accepted = performGlobalAction(GLOBAL_ACTION_BACK);
            } else if (recentsStep == 2) {
                recentsStep = 3;
                action = "Card tap";
                accepted = clickLatestCard(root);
                if (!accepted) {
                    recentsStep = 4;
                    action = "Home (no card found)";
                    accepted = performGlobalAction(GLOBAL_ACTION_HOME);
                }
            } else {
                recentsStep = 4;
                action = "Home";
                accepted = performGlobalAction(GLOBAL_ACTION_HOME);
            }
            recentsStepTime = now;
            Diag.log("recents", action + (accepted ? " accepted" : " declined") + " (step " + recentsStep
                    + ", via " + trigger + ", " + (newSequence ? "Recents just detected" : "Recents still open")
                    + ", window change " + (lastWindowEvent == 0 ? -1 : now - lastWindowEvent) + " ms ago)");
            SharedPreferences prefs = status(this);
            SharedPreferences.Editor edit = prefs.edit()
                    .putString("recentsLastStep", action + (accepted ? " accepted" : " declined"))
                    .putInt("recentsSteps", recentsStep);
            if (newSequence) {
                long latency = lastWindowEvent == 0 || now - lastWindowEvent > 5000 ? -1 : now - lastWindowEvent;
                edit.putInt("recentsBlocks", prefs.getInt("recentsBlocks", 0) + 1)
                        .putLong("lastRecentsBlock", System.currentTimeMillis())
                        .putLong("recentsLatencyMs", latency)
                        .putString("recentsTrigger", trigger);
                putResponsiveness(edit);
            }
            edit.apply();
            // Check again even if the launcher sends no further events.
            handler.removeCallbacks(recentsFollowUp);
            handler.postDelayed(recentsFollowUp, 260);
        } finally {
            root.recycle();
        }
    }

    private static boolean isLauncher(CharSequence name) {
        return name != null && ("com.sec.android.app.launcher".contentEquals(name)
                || "com.android.launcher3".contentEquals(name)
                || "com.google.android.apps.nexuslauncher".contentEquals(name));
    }

    private static boolean isRecentsScreen(AccessibilityNodeInfo root) {
        // Launcher3's Recents list (also its fallback Recents used with a
        // third-party Home app) has a dedicated view id; One UI shows Close all.
        // Do not use Launcher3's Screenshot/Select bar: it is in the Home
        // screen's tree too, and matching it blocks Home.
        String pkg = root.getPackageName().toString();
        return hasVisibleId(root, pkg + ":id/overview_panel")
                || hasText(root, "close all", RECENTS_LABEL)
                || hasText(root, "no recent", RECENTS_LABEL);
    }

    private static boolean hasVisibleId(AccessibilityNodeInfo root, String id) {
        List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByViewId(id);
        boolean visible = false;
        for (AccessibilityNodeInfo node : nodes) {
            visible |= node.isVisibleToUser();
            node.recycle();
        }
        return visible;
    }

    // The card of the app you came from is centered, so it is the largest
    // visible clickable element that is smaller than the screen and tall
    // enough to be a card rather than a button.
    private static boolean clickLatestCard(AccessibilityNodeInfo root) {
        Rect screen = new Rect();
        root.getBoundsInScreen(screen);
        long screenArea = (long) screen.width() * screen.height();
        List<AccessibilityNodeInfo> seen = new ArrayList<>();
        ArrayDeque<AccessibilityNodeInfo> queue = new ArrayDeque<>();
        AccessibilityNodeInfo best = null;
        long bestArea = 0;
        Rect bounds = new Rect();
        for (int i = 0; i < root.getChildCount(); i++) {
            AccessibilityNodeInfo child = root.getChild(i);
            if (child != null) queue.add(child);
        }
        while (!queue.isEmpty() && seen.size() < 400) {
            AccessibilityNodeInfo node = queue.poll();
            seen.add(node);
            if (node.isVisibleToUser() && node.isClickable() && node.isEnabled()) {
                node.getBoundsInScreen(bounds);
                long area = (long) bounds.width() * bounds.height();
                if (area < screenArea * 9 / 10 && bounds.height() > screen.height() / 4 && area > bestArea) {
                    best = node;
                    bestArea = area;
                }
            }
            for (int i = 0; i < node.getChildCount(); i++) {
                AccessibilityNodeInfo child = node.getChild(i);
                if (child != null) queue.add(child);
            }
        }
        boolean accepted = best != null && best.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        for (AccessibilityNodeInfo node : seen) node.recycle();
        for (AccessibilityNodeInfo node : queue) node.recycle();
        return accepted;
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
    // Responsiveness diagnostics, reported with each Active apps or Recents action.
    private long lastEventDelay = -1;
    private long lastPollAt;
    private long maxPollGap;
    private int pollCount;

    private void putResponsiveness(SharedPreferences.Editor edit) {
        edit.putLong("eventDelayMs", lastEventDelay).putLong("pollGapMs", maxPollGap)
                .putLong("responsivenessAt", System.currentTimeMillis());
        maxPollGap = 0;
    }

    private void inspectActiveAppsPanel(boolean allWindows, String trigger) {
        AccessibilityNodeInfo root = activeHostRoot("Active apps check: reading the active window");
        if (root != null) {
            try {
                if (dismissActiveApps(root, trigger)) return;
            } finally {
                root.recycle();
            }
        }
        if (!allWindows) return;
        // Needs flagRetrieveInteractiveWindows; otherwise the list is empty.
        Diag.op("Active apps check: listing windows");
        List<AccessibilityWindowInfo> windows = getWindows();
        boolean handled = false;
        for (AccessibilityWindowInfo window : windows) {
            int type = window.getType();
            if (!handled && type != AccessibilityWindowInfo.TYPE_INPUT_METHOD
                    && type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) {
                AccessibilityNodeInfo windowRoot = hostRoot(window, "Active apps check: reading a window");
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
        // Look at the guard's own row before the click (the panel may close right after),
        // but only every 10 minutes, so it rarely delays the dismissal.
        String row = System.currentTimeMillis() - status(this).getLong("guardRowSeen", 0) > 600_000
                ? guardRow(root, getString(R.string.app_name)) : null;
        boolean clicked = !retry && clickDone(root);
        boolean accepted = clicked || performGlobalAction(GLOBAL_ACTION_BACK);
        String result = clicked ? "Done click accepted"
                : retry ? (accepted ? "Still open; Back accepted" : "Still open; Back declined")
                : (accepted ? "Done not found; Back accepted" : "Done not found; Back declined");
        long latency = lastWindowEvent == 0 || now - lastWindowEvent > 5000 ? -1 : now - lastWindowEvent;
        Diag.log("active apps", result + " (via " + trigger + ", window change " + latency + " ms ago)");
        SharedPreferences prefs = status(this);
        SharedPreferences.Editor edit = prefs.edit()
                .putInt("panelRequests", prefs.getInt("panelRequests", 0) + 1)
                .putLong("lastPanelRequest", System.currentTimeMillis())
                .putLong("panelLatencyMs", latency)
                .putString("panelTrigger", trigger)
                .putString("panelResult", result);
        putResponsiveness(edit);
        // Whether Android offers a Stop button for the guard itself in this panel.
        if (row != null) edit.putString("guardRow", row).putLong("guardRowSeen", System.currentTimeMillis());
        edit.apply();
        return true;
    }

    private static final Pattern STOP = Pattern.compile("stop|stopped|stop .*");

    /** "Stop button shown", "no Stop button", or null if the guard's row is not in this snapshot. */
    private static String guardRow(AccessibilityNodeInfo root, String label) {
        List<AccessibilityNodeInfo> labels = root.findAccessibilityNodeInfosByText(label);
        String result = null;
        for (AccessibilityNodeInfo node : labels) {
            if (result == null && label.equalsIgnoreCase(String.valueOf(node.getText()).trim())) {
                result = "no Stop button";
                // The row is the label's parent or grandparent; going higher
                // would reach the list and other apps' Stop buttons.
                AccessibilityNodeInfo row = node.getParent();
                for (int depth = 0; row != null && depth < 2; depth++) {
                    boolean stop = rowHasStop(row);
                    AccessibilityNodeInfo parent = depth == 0 && !stop ? row.getParent() : null;
                    row.recycle();
                    row = parent;
                    if (stop) {
                        result = "Stop button shown";
                        break;
                    }
                }
                if (row != null) row.recycle();
            }
            node.recycle();
        }
        return result;
    }

    private static boolean rowHasStop(AccessibilityNodeInfo row) {
        List<AccessibilityNodeInfo> stock = row.findAccessibilityNodeInfosByViewId(STOCK_STOP_ID);
        boolean found = !stock.isEmpty();
        for (AccessibilityNodeInfo node : stock) node.recycle();
        return found || hasText(row, "stop", STOP);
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

    @Override public void onInterrupt() {
        Diag.log("service", "interrupted by Android");
    }
}
