package app.idlekick;

import android.app.KeyguardManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;

import java.util.HashMap;
import java.util.Map;

/**
 * Always-on foreground service (same approach StayFocused/Tasker use to stay alive; no ADB).
 *
 * 1. Heartbeat: broadcasts app.idlekick.HEARTBEAT every 30s with extras
 *    rules=<count> and enforcer=accessibility|backup|none|no-rules, for a Tasker watchdog.
 * 2. Backup enforcer: when rules are running but the accessibility enforcer is off, it enforces
 *    the same idle rule using only toggles from Settings (no ADB):
 *      - Usage access          → which app is in front (activity resumed/paused events)
 *      - Display over other apps → 1x1 touch watcher + countdown, and lets it open the home screen
 *    Weaker than the accessibility enforcer: an app overlay sits BELOW the keyboard, status bar,
 *    shade and nav bar, so Android doesn't report touches on those to it. Keyboard typing
 *    therefore doesn't count as a touch here (tap the app itself), and it skips the
 *    shared-screen check to avoid false kicks.
 */
public class GuardService extends Service {

    static final String ACTION_HEARTBEAT = "app.idlekick.HEARTBEAT";
    private static final String TAG = "IdleKick";
    private static final String CHANNEL = "status";
    private static final int NOTIF_ID = 1;

    static volatile GuardService running;
    /** no-rules | accessibility | backup | none */
    static volatile String mode = "starting";

    private final Handler h = new Handler(Looper.getMainLooper());
    private final IdleLogic logic = new IdleLogic();
    /** "pkg/class" → time it was resumed, for activities currently resumed. */
    private final Map<String, Long> resumedAt = new HashMap<>();

    private WindowManager wm;
    private PowerManager pm;
    private KeyguardManager km;
    private UsageStatsManager usm;
    private View watcher;
    private Overlays.Pill pill;
    private long lastQueryWall, lastBeat, lastFullScan;
    private String lastBackupTop;
    private int lastCount = -1;

    static void start(Context c) {
        try {
            c.startForegroundService(new Intent(c, GuardService.class));
        } catch (Exception e) {
            Log.w(TAG, "could not start GuardService", e);
        }
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            long next = 1000;
            try {
                next = step();
            } catch (Throwable t) {
                Log.w(TAG, "guard step failed", t);
            }
            h.postDelayed(this, next);
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        running = this;
        Util.log("guard service started");
        wm = getSystemService(WindowManager.class);
        pm = getSystemService(PowerManager.class);
        km = getSystemService(KeyguardManager.class);
        usm = getSystemService(UsageStatsManager.class);
        pill = new Overlays.Pill(this, wm, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, 0.8f);
        NotificationManager nm = getSystemService(NotificationManager.class);
        NotificationChannel ch = new NotificationChannel(CHANNEL, "Idle Kick status",
                NotificationManager.IMPORTANCE_LOW);
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);
        goForeground();
        h.post(tick);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        goForeground();
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        h.removeCallbacksAndMessages(null);
        stopBackup();
        Rules.get(this).save();
        if (running == this) running = null;
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    // ---------------------------------------------------------------- loop

    /** @return ms until next step. Package-private for tests. */
    long step() {
        long now = SystemClock.elapsedRealtime();
        Rules rules = Rules.get(this);
        Map<String, Integer> lim = rules.limits();
        int count = rules.count();
        boolean a11y = KickService.running != null;
        boolean backupOk = Util.hasUsageAccess(this) && Util.canOverlay(this);
        String m = count == 0 ? "no-rules" : a11y ? "accessibility" : backupOk ? "backup" : "none";

        if (!m.equals(mode) || count != lastCount) {
            Util.log("mode=" + m + " rules=" + count);
            mode = m;
            lastCount = count;
            notifyStatus();
            lastBeat = 0; // send a heartbeat right away on any change
        }
        if (lastBeat == 0 || now - lastBeat >= 30_000) {
            lastBeat = now;
            sendBroadcast(new Intent(ACTION_HEARTBEAT)
                    .putExtra("rules", count)
                    .putExtra("enforcer", m));
        }

        if ("backup".equals(m)) backup(now, lim);
        else stopBackup();
        return count == 0 ? 5000 : 1000;
    }

    // ---------------------------------------------------------------- backup enforcer

    private void backup(long now, Map<String, Integer> lim) {
        if (watcher == null) {
            watcher = Overlays.addWatcher(this, wm,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, this::onTouchStart);
            Util.log("backup touch watcher " + (watcher != null ? "added" : "FAILED"));
        }
        if (!pm.isInteractive() || km.isKeyguardLocked()) {
            logic.reset(now);
            pill.hide();
            return;
        }
        pollEvents();

        String top = null;
        long best = Long.MIN_VALUE;
        for (Map.Entry<String, Long> en : resumedAt.entrySet()) {
            if (en.getValue() > best) {
                best = en.getValue();
                String k = en.getKey();
                top = k.substring(0, k.indexOf('/'));
            }
        }
        if (!java.util.Objects.equals(top, lastBackupTop)) {
            Util.debug("backup top=" + top + " resumed=" + resumedAt.keySet());
            lastBackupTop = top;
        }
        // Shared-screen check is skipped here (visibleTarget = null): usage events can't reliably
        // tell split screen apart from a stale entry, and a false kick would lock the app out.
        logic.step(now, lim, top, null, false);

        switch (logic.action) {
            case IdleLogic.KICK:
                pill.hide();
                try {
                    startActivity(new Intent(Intent.ACTION_MAIN)
                            .addCategory(Intent.CATEGORY_HOME)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                } catch (Exception e) {
                    Log.w(TAG, "home launch failed", e);
                }
                Util.recordKick(this, logic.pkg, logic.reason, "backup");
                break;
            case IdleLogic.WARN:
                pill.show("No touch → leaving " + Util.label(this, logic.pkg) + " in "
                        + logic.secsLeft + "s");
                break;
            default:
                pill.hide();
        }
    }

    /* package-private for tests */
    void onTouchStart(MotionEvent e) {
        if (e.getDeviceId() <= 0) {
            Util.syntheticTouches++;
            Util.debug("touch synthetic dev=" + e.getDeviceId() + " (backup)");
            return;
        }
        Util.realTouches++;
        Util.debug("touch real dev=" + e.getDeviceId() + " (backup)");
        logic.touched(SystemClock.elapsedRealtime());
    }

    /**
     * Replays usage events since last poll into resumedAt (last event per activity wins, so
     * replaying a window twice is harmless). Android can file an app-switch event seconds after
     * it happened (seen on the API 34 emulator), so each poll re-reads the last 60s, and once a
     * minute the whole picture is rebuilt from the last 3 hours.
     */
    private void pollEvents() {
        long nowW = System.currentTimeMillis();
        long from;
        if (lastQueryWall == 0 || nowW - lastFullScan >= 60_000 || nowW < lastFullScan) {
            resumedAt.clear();
            from = nowW - 3 * 3_600_000L;
            lastFullScan = nowW;
        } else {
            from = lastQueryWall - 60_000;
        }
        UsageEvents evs = usm.queryEvents(from, nowW);
        UsageEvents.Event e = new UsageEvents.Event();
        while (evs != null && evs.hasNextEvent()) {
            evs.getNextEvent(e);
            String key = e.getPackageName() + "/" + e.getClassName();
            switch (e.getEventType()) {
                case UsageEvents.Event.ACTIVITY_RESUMED:
                    resumedAt.put(key, e.getTimeStamp());
                    break;
                case UsageEvents.Event.ACTIVITY_PAUSED:
                case UsageEvents.Event.ACTIVITY_STOPPED:
                    resumedAt.remove(key);
                    break;
                case UsageEvents.Event.SCREEN_NON_INTERACTIVE:
                case 26: // DEVICE_SHUTDOWN
                case 27: // DEVICE_STARTUP
                    resumedAt.clear();
                    break;
                default:
            }
        }
        lastQueryWall = nowW;
    }

    private void stopBackup() {
        if (watcher != null) {
            Overlays.remove(wm, watcher);
            watcher = null;
        }
        if (pill != null) pill.hide();
        lastQueryWall = 0;
        lastFullScan = 0;
        resumedAt.clear();
    }

    // ---------------------------------------------------------------- notification

    private Notification buildNotification() {
        String title, text;
        int n = Math.max(0, lastCount);
        String rules = n + (n == 1 ? " rule running" : " rules running");
        switch (mode) {
            case "accessibility":
                title = rules;
                text = "Enforced by the accessibility enforcer";
                break;
            case "backup":
                title = rules;
                text = "Enforced by the backup enforcer (accessibility is off)";
                break;
            case "none":
                title = rules + ": NOT enforced";
                text = "Turn on the accessibility enforcer, or allow Usage access + Display over other apps";
                break;
            default:
                title = "Idle Kick";
                text = "No rules running";
        }
        PendingIntent pi = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle(title)
                .setContentText(text)
                .setOngoing(true)
                .setShowWhen(false)
                .setContentIntent(pi)
                .build();
    }

    private void goForeground() {
        Notification n = buildNotification();
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTIF_ID, n);
        }
    }

    private void notifyStatus() {
        try {
            getSystemService(NotificationManager.class).notify(NOTIF_ID, buildNotification());
        } catch (Exception ignored) {
        }
    }
}
