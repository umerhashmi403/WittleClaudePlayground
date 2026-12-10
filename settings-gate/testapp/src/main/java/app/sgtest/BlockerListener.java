package app.sgtest;

import android.service.notification.NotificationListenerService;

/** Notification access, which some blockers use; the CI script switches it on with cmd notification. */
public class BlockerListener extends NotificationListenerService {
}
