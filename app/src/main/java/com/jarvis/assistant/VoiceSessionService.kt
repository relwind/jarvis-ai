package com.jarvis.assistant

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.Handler
import android.os.Looper
import com.jarvis.assistant.ai.GeminiLiveVoiceSession
import org.json.JSONObject
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Owns the complete Live voice session independently of MainActivity.
 * The foreground service keeps microphone capture and playback alive while
 * the user switches apps or locks the screen.
 */
class VoiceSessionService : Service() {
    companion object {
        const val ACTION_START = "com.jarvis.assistant.voice.START"
        const val ACTION_STOP = "com.jarvis.assistant.voice.STOP"
        const val ACTION_STOP_SESSION = "com.jarvis.assistant.voice.STOP_SESSION"
        const val ACTION_EVENT = "com.jarvis.assistant.voice.EVENT"
        const val EXTRA_TYPE = "event_type"
        const val EXTRA_MESSAGE = "event_message"
        const val EVENT_STATUS = "status"
        const val EVENT_INPUT = "input"
        const val EVENT_OUTPUT = "output"
        const val EVENT_TURN = "turn"
        const val EVENT_ERROR = "error"
        @Volatile var isRunning: Boolean = false
            private set
        private const val CHANNEL_ID = "jarvis_voice_session"
        private const val NOTIFICATION_ID = 4102
    }

    private val tokenExecutor = Executors.newSingleThreadExecutor()
    private val starting = AtomicBoolean(false)
    private val reconnectHandler = Handler(Looper.getMainLooper())
    @Volatile private var reconnectAttempts = 0
    @Volatile private var liveSession: GeminiLiveVoiceSession? = null
    @Volatile private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        val powerManager = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "JARVIS:VoiceSession")
            .apply { setReferenceCounted(false) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, "Écoute de JARVIS", NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Indique lorsque JARVIS est en session vocale."
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopVoiceSession("Session arrêtée.")
            return START_NOT_STICKY
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                buildNotification(),
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(NOTIFICATION_ID, buildNotification())
        }
        isRunning = true
        try { if (wakeLock?.isHeld != true) wakeLock?.acquire() } catch (_: Exception) { }
        connectLiveSession()
        return START_NOT_STICKY
    }

    /** Start a fresh Live socket. Each failed session is discarded before retrying. */
    private fun connectLiveSession() {
        if (!isRunning || liveSession != null || !starting.compareAndSet(false, true)) return
        emit(EVENT_STATUS, "Connexion sécurisée à Gemini Live…")
        tokenExecutor.execute {
            try {
                val (token, modelName) = SupabaseLiveTokenProvider.fetchLiveToken()
                if (!isRunning) return@execute
                val session = GeminiLiveVoiceSession(
                    applicationContext,
                    object : GeminiLiveVoiceSession.Listener {
                        override fun onStatus(message: String) {
                            if (message.contains("t'écoute", ignoreCase = true)) reconnectAttempts = 0
                            emit(EVENT_STATUS, message)
                            updateNotification(message)
                        }

                        override fun onInputTranscript(text: String) {
                            emit(EVENT_INPUT, text)
                            if (isSleepCommand(text)) stopVoiceSession("JARVIS est en veille.")
                        }

                        override fun onOutputTranscript(text: String) {
                            emit(EVENT_OUTPUT, text)
                        }

                        override fun onTurnComplete() {
                            emit(EVENT_TURN, "")
                        }

                        override fun onError(message: String) {
                            handleConnectionLost(message)
                        }
                    },
                    modelName
                )
                liveSession = session
                if (isRunning) session.start(token) else session.stop()
            } catch (error: Exception) {
                val message = error.message ?: "Impossible de démarrer JARVIS Live."
                handleConnectionLost(message)
            } finally {
                starting.set(false)
            }
        }
    }

    /** Keep the user's conversation session alive across temporary network/socket failures. */
    private fun handleConnectionLost(message: String) {
        if (!isRunning) return
        liveSession = null
        reconnectAttempts += 1
        if (reconnectAttempts > 5) {
            stopVoiceSession("Connexion impossible après plusieurs essais : $message")
            return
        }
        val delayMs = minOf(15000L, 1000L * (1L shl (reconnectAttempts - 1)))
        val status = "Connexion interrompue. Nouvelle tentative dans ${delayMs / 1000} s…"
        emit(EVENT_STATUS, status)
        updateNotification(status)
        reconnectHandler.removeCallbacksAndMessages(null)
        reconnectHandler.postDelayed({
            if (isRunning && liveSession == null) connectLiveSession()
        }, delayMs)
    }

    private fun buildNotification(message: String = "Tu peux changer d'application."): Notification {
        val stopIntent = Intent(this, VoiceSessionService::class.java).setAction(ACTION_STOP)
        val pendingStop = PendingIntent.getService(
            this, 4103, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder.setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("JARVIS — conversation active")
            .setContentText(message.take(110))
            .setCategory(Notification.CATEGORY_SERVICE)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_media_pause, "Arrêter JARVIS", pendingStop)
            .build()
    }

    private fun updateNotification(message: String) {
        if (!isRunning) return
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildNotification(message))
    }

    private fun emit(type: String, message: String) {
        sendBroadcast(
            Intent(ACTION_EVENT)
                .setPackage(packageName)
                .putExtra(EXTRA_TYPE, type)
                .putExtra(EXTRA_MESSAGE, message)
        )
    }

    private fun isSleepCommand(text: String): Boolean {
        val normalized = Normalizer.normalize(text.lowercase(Locale.ROOT), Normalizer.Form.NFD)
            .replace("\\p{Mn}+".toRegex(), "")
            .replace("[^a-z0-9 ]".toRegex(), " ")
            .replace("\\s+".toRegex(), " ")
            .trim()
        return normalized.contains("jarvis dors") ||
            normalized.contains("jarvis dort") ||
            normalized.contains("dors jarvis") ||
            normalized.contains("dort jarvis") ||
            normalized.contains("fin de conversation") ||
            normalized == "arrete jarvis" ||
            normalized == "stop jarvis"
    }

    private fun stopVoiceSession(message: String) {
        if (!isRunning && liveSession == null) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        isRunning = false
        reconnectHandler.removeCallbacksAndMessages(null)
        starting.set(false)
        val session = liveSession
        liveSession = null
        try { session?.stop() } catch (_: Exception) { }
        emit(EVENT_STATUS, message)
        sendBroadcast(Intent(ACTION_STOP_SESSION).setPackage(packageName))
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        isRunning = false
        reconnectHandler.removeCallbacksAndMessages(null)
        starting.set(false)
        try { liveSession?.stop() } catch (_: Exception) { }
        liveSession = null
        tokenExecutor.shutdownNow()
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) { }
        wakeLock = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
