package com.mehebub.remotesupport

import android.app.Notification
import android.content.Context
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/**
 * Forwards this phone's notifications (app label, title, text, time) to
 * the paired controller — ONLY when all of these are true:
 * 1. The phone owner enabled this listener in Android Settings >
 *    Notification access (Android requires this; it cannot be granted
 *    silently).
 * 2. The in-app "Forward notifications" setting is ON (default OFF).
 * 3. A host session is running and a controller is connected.
 * Nothing is stored; notifications go only to the paired controller.
 */
class NotificationForwardService : NotificationListenerService() {

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("forward_notifications", false)) return
        val host = HostService.instance ?: return
        if (!HostService.isRunning) return
        // Skip our own ongoing session notification.
        if (sbn.packageName == packageName) return
        try {
            val extras = sbn.notification?.extras
            val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
            val text = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()
                ?: extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty()
            if (title.isEmpty() && text.isEmpty()) return
            val appLabel = try {
                val info = packageManager.getApplicationInfo(sbn.packageName, 0)
                packageManager.getApplicationLabel(info).toString()
            } catch (e: Exception) {
                sbn.packageName
            }
            host.forwardNotification(appLabel, title, text, sbn.postTime)
        } catch (e: Exception) {
            // Never crash on a malformed notification.
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        // Not forwarded.
    }
}
