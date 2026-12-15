package pocketagent.app.device

import android.app.Notification
import android.service.notification.NotificationListenerService
import pocketagent.tools.ToolException

class NotificationService : NotificationListenerService() {
    override fun onListenerConnected() { current = this }
    override fun onListenerDisconnected() { current = null }

    fun describe(): String {
        val list = try { activeNotifications } catch (_: SecurityException) { throw ToolException("Notification access was turned off.") }
        return list.filter { it.packageName != packageName && it.notification.flags and Notification.FLAG_GROUP_SUMMARY == 0 }
            .sortedByDescending { it.postTime }.take(40).joinToString("\n") { n ->
                val x = n.notification.extras
                val app = runCatching { packageManager.getApplicationLabel(packageManager.getApplicationInfo(n.packageName, 0)) }.getOrDefault(n.packageName)
                val body = (x.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: x.getCharSequence(Notification.EXTRA_TEXT))?.toString().orEmpty()
                "$app: ${x.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()} - ${body.take(300)}"
            }.ifEmpty { "No notifications." }
    }

    companion object {
        @Volatile var current: NotificationService? = null
            private set
    }
}
