package org.roachplus

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import org.json.JSONArray
import org.json.JSONObject

class RoachNotifications : NotificationListenerService() {
    override fun onListenerConnected() {
        Burner.updateNotificationListener(this)
    }

    override fun onListenerDisconnected() {
        Burner.removeNotificationListener(this)
    }

    override fun onDestroy() {
        Burner.removeNotificationListener(this)
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        Burner.notification(toEvent(sbn).put("type", "notification"))
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        Burner.notification(JSONObject().put("type", "notification_removed").put("id", sbn.key))
    }

    internal fun snapshot(): JSONArray {
        val items = JSONArray()
        activeNotifications.orEmpty().sortedByDescending { it.postTime }.take(25)
            .asReversed().forEach { items.put(toEvent(it)) }
        return items
    }

    private fun toEvent(sbn: StatusBarNotification): JSONObject {
        val values = sbn.notification.extras
        val app = runCatching {
            val info = packageManager.getApplicationInfo(sbn.packageName, 0)
            packageManager.getApplicationLabel(info).toString()
        }.getOrDefault(sbn.packageName)
        val text = values?.getCharSequence(Notification.EXTRA_BIG_TEXT)
            ?: values?.getCharSequence(Notification.EXTRA_TEXT)
            ?: values?.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.joinToString("\n")
        return JSONObject()
            .put("id", sbn.key)
            .put("app", app.take(128))
            .put("title", values?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty().take(256))
            .put("text", text?.toString().orEmpty().take(768))
            .put("time", sbn.postTime)
    }
}
