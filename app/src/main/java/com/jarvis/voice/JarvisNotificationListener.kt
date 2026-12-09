package com.jarvis.voice

import android.app.Notification
import android.service.notification.NotificationListenerService

/** Permet à JARVIS de lire les notifications du téléphone (autorisé par l'utilisateur). */
class JarvisNotificationListener : NotificationListenerService() {

    companion object {
        @Volatile var instance: JarvisNotificationListener? = null
    }

    override fun onListenerConnected() {
        instance = this
        super.onListenerConnected()
    }

    override fun onListenerDisconnected() {
        instance = null
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    fun summary(): String {
        val list = try { activeNotifications } catch (_: Exception) { null } ?: return ""
        val pm = packageManager
        val sb = StringBuilder()
        var count = 0
        for (sbn in list.sortedByDescending { it.postTime }) {
            if (count >= 15 || sb.length > 2500) break
            if (sbn.packageName == packageName) continue
            if (sbn.notification.flags and Notification.FLAG_ONGOING_EVENT != 0) continue
            val extras = sbn.notification.extras
            val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
            val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
            if (title.isBlank() && text.isBlank()) continue
            val app = try {
                pm.getApplicationLabel(pm.getApplicationInfo(sbn.packageName, 0)).toString()
            } catch (_: Exception) { sbn.packageName }
            sb.append("- ").append(app).append(" : ").append(title)
            if (text.isNotBlank()) sb.append(" — ").append(text)
            sb.append('\n')
            count++
        }
        return sb.toString().trim()
    }
}
