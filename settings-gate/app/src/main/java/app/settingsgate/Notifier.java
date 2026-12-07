package app.settingsgate;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.Icon;

import java.text.DateFormat;
import java.util.Date;

/** The ongoing "Settings is unlocked until …" notification with a Lock now button. */
final class Notifier {
    private static final String CHANNEL = "unlock";
    private static final int ID = 1;

    private Notifier() {}

    static void showUnlocked(Context c, long untilWall) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (nm == null) return;
        nm.createNotificationChannel(new NotificationChannel(
                CHANNEL, "Settings unlocked", NotificationManager.IMPORTANCE_LOW));

        PendingIntent open = PendingIntent.getActivity(c, 0,
                new Intent(c, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent lock = PendingIntent.getBroadcast(c, 2,
                new Intent(c, RelockReceiver.class).setAction(RelockReceiver.ACTION_LOCK_NOW),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        String until = DateFormat.getTimeInstance(DateFormat.SHORT).format(new Date(untilWall));
        Notification n = new Notification.Builder(c, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_lock)
                .setContentTitle("Settings unlocked until " + until)
                .setContentText("It locks again automatically.")
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(true)
                .setWhen(untilWall)
                .setUsesChronometer(true)
                .setChronometerCountDown(true)
                .setContentIntent(open)
                .addAction(new Notification.Action.Builder(
                        Icon.createWithResource(c, R.drawable.ic_stat_lock), "Lock now", lock).build())
                .build();
        try {
            nm.notify(ID, n);
        } catch (SecurityException ignored) {
            // Notification permission not granted; the app still relocks on schedule.
        }
    }

    static void cancel(Context c) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (nm != null) nm.cancel(ID);
    }
}
