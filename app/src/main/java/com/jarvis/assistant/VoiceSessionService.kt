package com.jarvis.assistant

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder

/**
 * Keeps an explicitly started voice session in the foreground while the user
 * temporarily switches apps. Audio recognition remains owned by MainActivity
 * in this first integration; the service provides Android's foreground
 * microphone-session lifetime and a persistent stop control.
 */
class VoiceSessionService : Service() {
    companion object {
        const val ACTION_START = "com.jarvis.assistant.voice.START"
        const val ACTION_STOP = "com.jarvis.assistant.voice.STOP"
        const val ACTION_STOP_SESSION = "com.jarvis.assistant.voice.STOP_SESSION"
        private const val CHANNEL_ID = "jarvis_voice_session"
        private const val NOTIFICATION_ID = 4102
    }

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Écoute de JARVIS",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Indique lorsque JARVIS est en session vocale."
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            sendBroadcast(Intent(ACTION_STOP_SESSION).setPackage(packageName))
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        val stopIntent = Intent(this, VoiceSessionService::class.java).setAction(ACTION_STOP)
        val pendingStop = PendingIntent.getService(
            this, 4103, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }.setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("JARVIS est à l'écoute")
            .setContentText("Tu peux changer d'application. Appuie sur Arrêter pour fermer la session.")
            .setCategory(Notification.CATEGORY_SERVICE)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_media_pause, "Arrêter JARVIS", pendingStop)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
