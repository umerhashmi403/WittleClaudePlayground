package dev.antipin.menu;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

/**
 * A foreground service that holds the guard's process in the foreground tier,
 * so the system does not demote it some time after the app was last opened.
 *
 * It runs only while device admin is active. A foreground service puts the app
 * in Android's Active apps list, whose Stop button force-stops the whole app,
 * guard included; for an active device admin, stock Android shows no Stop button.
 */
public final class KeepAliveService extends Service {
    static volatile boolean running;

    static boolean adminActive(Context context) {
        return context.getSystemService(DevicePolicyManager.class)
                .isAdminActive(new ComponentName(context, AdminReceiver.class));
    }

    /** Starts the service if device admin is active, and records the outcome. */
    static void start(Context context, String from) {
        if (running) return;
        String result;
        if (!adminActive(context)) {
            result = "waiting for device admin";
        } else {
            try {
                context.startForegroundService(new Intent(context, KeepAliveService.class).putExtra("from", from));
                result = "start requested by " + from;
            } catch (RuntimeException e) {
                // Android refuses most starts while the app is in the background.
                result = "start by " + from + " refused (" + e.getClass().getSimpleName() + ")";
            }
        }
        MenuGuard.status(context).edit().putString("keepAliveResult", result)
                .putLong("keepAliveAttempt", System.currentTimeMillis()).apply();
        Diag.log("keep-alive", result);
    }

    static void stop(Context context) {
        context.stopService(new Intent(context, KeepAliveService.class));
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(
                new NotificationChannel("guard", "Guard running", NotificationManager.IMPORTANCE_MIN));
        Notification notification = new Notification.Builder(this, "guard")
                .setContentTitle("Recents Menu Guard is active")
                .setSmallIcon(android.R.drawable.ic_lock_lock)
                .setOngoing(true)
                .build();
        // Must be called promptly after startForegroundService, even if we then stop.
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(1, notification);
        }
        if (!adminActive(this)) {
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }
        running = true;
        String from = intent == null ? "system restart" : String.valueOf(intent.getStringExtra("from"));
        MenuGuard.status(this).edit().putLong("keepAliveSince", System.currentTimeMillis())
                .putString("keepAliveFrom", from).apply();
        Diag.log("keep-alive", "running (started by " + from + ")");
        return START_STICKY;
    }

    @Override public void onDestroy() {
        running = false;
        MenuGuard.status(this).edit().putLong("keepAliveStopped", System.currentTimeMillis()).apply();
        Diag.log("keep-alive", "stopped");
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) {
        return null;
    }
}
