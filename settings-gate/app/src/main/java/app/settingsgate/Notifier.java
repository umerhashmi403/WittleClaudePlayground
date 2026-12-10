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

    /**
     * Either time may be 0 (that part is locked). {@code warn}: what relocking Settings would
     * start the lockdown for; when there is any, it's named and Lock now asks first.
     */
    static void showUnlocked(Context c, long settingsUntil, long appsUntil, List<String> warn) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (nm == null) return;
        nm.createNotificationChannel(new NotificationChannel(
                CHANNEL, "Unlocked", NotificationManager.IMPORTANCE_LOW));

        PendingIntent open = PendingIntent.getActivity(c, 0,
                new Intent(c, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        boolean warned = warn != null && !warn.isEmpty();
        // With something off, Lock now opens the main screen to ask first (a notification button
        // can't show a question itself).
        PendingIntent lock = warned
                ? PendingIntent.getActivity(c, 4,
                        new Intent(c, MainActivity.class).setAction(MainActivity.ACTION_CONFIRM_LOCK)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT)
                : PendingIntent.getBroadcast(c, 2,
                        new Intent(c, RelockReceiver.class).setAction(RelockReceiver.ACTION_LOCK_NOW),
                        PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        DateFormat f = DateFormat.getTimeInstance(DateFormat.SHORT);
        List<String> parts = new ArrayList<>();
        if (settingsUntil > 0) parts.add("Settings until " + f.format(new Date(settingsUntil)));
        if (appsUntil > 0) parts.add("app installs until " + f.format(new Date(appsUntil)));
        long first = settingsUntil > 0 && appsUntil > 0 ? Math.min(settingsUntil, appsUntil)
                : Math.max(settingsUntil, appsUntil);

        String text = "Locks again automatically.";
        String big = null;
        if (warned) {
            text = "Relocking will start the lockdown: " + warn.get(0)
                    + (warn.size() > 1 ? " and " + (warn.size() - 1) + " more" : "");
            big = "Relocking Settings will start the lockdown, because these are expected but off:\n• "
                    + String.join("\n• ", warn)
                    + "\nSwitch them back on, or untick them in Admin options, before it locks.";
        }
        Notification.Builder nb = new Notification.Builder(c, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_lock)
                .setContentTitle("Unlocked: " + String.join(", ", parts))
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(true)
                .setWhen(first)
                .setUsesChronometer(true)
                .setChronometerCountDown(true)
                .setContentIntent(open)
                .addAction(new Notification.Action.Builder(
                        Icon.createWithResource(c, R.drawable.ic_stat_lock), "Lock now", lock).build());
        if (big != null) nb.setStyle(new Notification.BigTextStyle().bigText(big));
        Notification n = nb.build();
        try {
            nm.notify(ID, n);
        } catch (SecurityException ignored) {
            // Notification permission missing; relocking still happens on schedule.
        }
    }

    private static final String LOCKDOWN_CHANNEL = "lockdown";
    private static final int LOCKDOWN_ID = 3;

    /** Ongoing notice while the tamper lockdown is on. */
    static void showLockdown(Context c, List<String> items) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (nm == null) return;
        nm.createNotificationChannel(new NotificationChannel(
                LOCKDOWN_CHANNEL, "Lockdown", NotificationManager.IMPORTANCE_DEFAULT));
        PendingIntent open = PendingIntent.getActivity(c, 3,
                new Intent(c, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        String what = items.isEmpty() ? "A protected permission" : items.get(0)
                + (items.size() > 1 ? " and " + (items.size() - 1) + " more" : "");
        Notification n = new Notification.Builder(c, LOCKDOWN_CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_lock)
                .setContentTitle("Phone locked down")
                .setContentText(what + " was switched off.")
                .setStyle(new Notification.BigTextStyle().bigText(what + " was switched off while "
                        + "Settings was locked. Apps, calls and texts are blocked (emergency calls "
                        + "still work) until the password holder restores it and releases the "
                        + "lockdown in Settings Gate."))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(open)
                .build();
        try {
            nm.notify(LOCKDOWN_ID, n);
        } catch (SecurityException ignored) {
        }
    }

    private static final String LIMITS_CHANNEL = "limits";

    /** Daily limits: five minutes left, or time's up. One notice per app, replaced as it changes. */
    static void showLimit(Context c, String pkg, String title, String text) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (nm == null) return;
        nm.createNotificationChannel(new NotificationChannel(
                LIMITS_CHANNEL, "Daily limits", NotificationManager.IMPORTANCE_DEFAULT));
        PendingIntent open = PendingIntent.getActivity(c, 4,
                new Intent(c, LimitsActivity.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification n = new Notification.Builder(c, LIMITS_CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_lock)
                .setContentTitle(title)
                .setContentText(text)
                .setAutoCancel(true)
                .setContentIntent(open)
                .build();
        try {
            nm.notify("limit:" + pkg, 4, n);
        } catch (SecurityException ignored) {
        }
    }

    static void cancelLockdown(Context c) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (nm != null) nm.cancel(LOCKDOWN_ID);
    }

    static void cancel(Context c) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (nm != null) nm.cancel(ID);
    }
}
