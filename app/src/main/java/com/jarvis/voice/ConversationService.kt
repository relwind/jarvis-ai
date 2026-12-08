package com.jarvis.voice

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager

/**
 * Garde JARVIS en vie quand l'écran est éteint : notification permanente + processeur réveillé.
 * Elle s'arrête toute seule (voir MainActivity) ou avec le bouton « Arrêter » de la notification.
 */
class ConversationService : Service() {

    companion object {
        const val ACTION_STOP = "com.jarvis.voice.STOP_CONVERSATION"
        private const val CHANNEL = "jarvis_conversation"
        private const val NOTIFICATION_ID = 42
        @Volatile var running = false

        fun start(context: Context) {
            if (running) return
            try {
                context.startForegroundService(Intent(context, ConversationService::class.java))
            } catch (_: Exception) {
                // Démarrage refusé par Android : la conversation fonctionne seulement écran allumé.
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ConversationService::class.java))
        }
    }

    private var wake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Conversation JARVIS", NotificationManager.IMPORTANCE_LOW)
        )
        val immutable = if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0
        val stopIntent = PendingIntent.getService(
            this, 0,
            Intent(this, ConversationService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or immutable
        )
        val openIntent = PendingIntent.getActivity(
            this, 1,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or immutable
        )
        @Suppress("DEPRECATION")
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("JARVIS est actif")
            .setContentText("La conversation continue, écran éteint. Touche pour ouvrir.")
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Arrêter", stopIntent)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        if (wake == null) {
            val power = getSystemService(Context.POWER_SERVICE) as PowerManager
            wake = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "jarvis:conversation").apply {
                setReferenceCounted(false)
                acquire(2 * 60 * 60 * 1000L)
            }
        }
        running = true
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        running = false
        try { wake?.let { if (it.isHeld) it.release() } } catch (_: Exception) { }
        wake = null
        super.onDestroy()
    }
}
