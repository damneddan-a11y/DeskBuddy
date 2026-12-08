package com.deskbuddy.app;

import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.util.Log;

/** Android starts this once the user has given Deskbuddy notification access. */
public class AlertListenerService extends NotificationListenerService {
    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        try {
            AlertStore.onNotification(getApplicationContext(), sbn);
        } catch (Throwable t) {
            Log.w("Deskbuddy", "Alert handling failed", t);
        }
    }
}
