package app.settingsgate;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.Icon;

import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;

/** The ongoing "unlocked until …" notification with a Lock now button. */
final class Notifier {
    private static final String CHANNEL = "unlock";
    private static final int ID = 1;

    private Notifier() {}

    /** Either time may be 0 (that part is locked). */
    static void showUnlocked(Context c, long settingsUntil, long appsUntil) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (nm == null) return;
        nm.createNotificationChannel(new NotificationChannel(
                CHANNEL, "Unlocked", NotificationManager.IMPORTANCE_LOW));

        PendingIntent open = PendingIntent.getActivity(c, 0,
                new Intent(c, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent lock = PendingIntent.getBroadcast(c, 2,
                new Intent(c, RelockReceiver.class).setAction(RelockReceiver.ACTION_LOCK_NOW),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        DateFormat f = DateFormat.getTimeInstance(DateFormat.SHORT);
        List<String> parts = new ArrayList<>();
        if (settingsUntil > 0) parts.add("Settings until " + f.format(new Date(settingsUntil)));
        if (appsUntil > 0) parts.add("app installs until " + f.format(new Date(appsUntil)));
        long first = settingsUntil > 0 && appsUntil > 0 ? Math.min(settingsUntil, appsUntil)
                : Math.max(settingsUntil, appsUntil);

        Notification n = new Notification.Builder(c, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_lock)
                .setContentTitle("Unlocked: " + String.join(", ", parts))
                .setContentText("Locks again automatically.")
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(true)
                .setWhen(first)
                .setUsesChronometer(true)
                .setChronometerCountDown(true)
                .setContentIntent(open)
                .addAction(new Notification.Action.Builder(
                        Icon.createWithResource(c, R.drawable.ic_stat_lock), "Lock now", lock).build())
                .build();
        try {
            nm.notify(ID, n);
        } catch (SecurityException ignored) {
            // Notification permission missing; relocking still happens on schedule.
        }
    }

    static void cancel(Context c) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (nm != null) nm.cancel(ID);
    }
}
