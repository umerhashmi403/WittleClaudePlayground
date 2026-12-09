package app.sgtest;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

/** A foreground service like many blockers run; the CI script starts and stops it with am. */
public class BlockerFgs extends Service {
    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("fgs", "Blocking", NotificationManager.IMPORTANCE_LOW));
        Notification n = new Notification.Builder(this, "fgs")
                .setSmallIcon(android.R.drawable.ic_lock_lock)
                .setContentTitle("SG test blocker is blocking")
                .build();
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(1, n);
        }
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
