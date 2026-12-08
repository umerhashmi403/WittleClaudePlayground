package dev.antipin.probe;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.os.IBinder;

/** A foreground service that does nothing, so System UI lists this app as active. */
public final class ProbeService extends Service {
    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(
                new NotificationChannel("probe", "Probe", NotificationManager.IMPORTANCE_LOW));
        Notification notification = new Notification.Builder(this, "probe")
                .setContentTitle("FGS probe running")
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .build();
        startForeground(1, notification);
        return START_STICKY;
    }

    @Override public IBinder onBind(Intent intent) {
        return null;
    }
}
