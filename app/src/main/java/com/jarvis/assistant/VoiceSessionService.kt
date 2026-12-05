package com.jarvis.assistant

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.os.Handler
import android.os.Looper
import com.jarvis.assistant.ai.GeminiLiveVoiceSession
import com.jarvis.assistant.skills.JarvisSkillRegistry
import com.jarvis.assistant.skills.PhoneControlSkill
import com.jarvis.assistant.voice.asr.ParallelAsrPipeline
import com.jarvis.assistant.voice.asr.SherpaFrenchModelConfig
import com.jarvis.assistant.voice.asr.SherpaStreamingEngine
import com.jarvis.assistant.voice.asr.WhisperCppNative
import org.json.JSONObject
import org.vosk.LibVosk
import org.vosk.LogLevel
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.RecognitionListener
import org.vosk.android.SpeechService
import java.io.File
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Owns local wake listening and Gemini Live so the Activity can leave the foreground. */
class VoiceSessionService : Service() {
    companion object {
        const val ACTION_STANDBY = "com.jarvis.assistant.voice.STANDBY"
        const val ACTION_START = "com.jarvis.assistant.voice.START"
        const val ACTION_LOCAL_START = "com.jarvis.assistant.voice.LOCAL_START"
        const val ACTION_STOP = "com.jarvis.assistant.voice.STOP"
        const val ACTION_STOP_SESSION = "com.jarvis.assistant.voice.STOP_SESSION"
        const val ACTION_EVENT = "com.jarvis.assistant.voice.EVENT"
        const val EXTRA_TYPE = "event_type"
        const val EXTRA_MESSAGE = "event_message"
        const val EVENT_STATUS = "status"
        const val EVENT_INPUT = "input"
        const val EVENT_INTERIM_INPUT = "interim_input"
        const val EVENT_OUTPUT = "output"
        const val EVENT_TURN = "turn"
        const val EVENT_ERROR = "error"
        @Volatile var isRunning: Boolean = false
            private set
        @Volatile var isServiceActive: Boolean = false
            private set
        @Volatile var isStandby: Boolean = false
            private set
        private const val CHANNEL_ID = "jarvis_voice_session"
        private const val NOTIFICATION_ID = 4102
        private const val MODEL_NAME = "vosk-model-small-fr-0.22"
        private const val SAMPLE_RATE = 16000.0f
        private const val PREFS = "jarvis_voice_service"
        private const val PREF_STANDBY = "standby_enabled"
    }

    private val tokenExecutor = Executors.newSingleThreadExecutor()
    private val wakeExecutor = Executors.newSingleThreadExecutor()
    private val starting = AtomicBoolean(false)
    private val wakeTransition = AtomicBoolean(false)
    private val reconnectHandler = Handler(Looper.getMainLooper())
    @Volatile private var reconnectAttempts = 0
    @Volatile private var liveSession: GeminiLiveVoiceSession? = null
    @Volatile private var wakeModel: Model? = null
    @Volatile private var wakeRecognizer: Recognizer? = null
    @Volatile private var wakeSpeechService: SpeechService? = null
    @Volatile private var standbyEnabled = false
    @Volatile private var destroyed = false
    @Volatile private var wakeStartQueued = false
    @Volatile private var wakeLock: PowerManager.WakeLock? = null
    private val userTranscriptBuffer = StringBuilder()
    @Volatile private var bluetoothScoRequested = false
    @Volatile private var previousAudioMode: Int? = null
    @Volatile private var localConversationActive = false
    @Volatile private var localTtsReady = false
    @Volatile private var localTts: TextToSpeech? = null
    @Volatile private var localTurnBusy = false
    @Volatile private var localTurnSpeech: SpeechService? = null
    private val localAiExecutor = Executors.newSingleThreadExecutor()
    // Historique local borné : reste en mémoire vive et disparaît à la fin du processus.
    // Accès uniquement depuis localAiExecutor pour éviter les accès concurrents.
    private val localConversationHistory = ArrayList<Pair<String, String>>()
    private val maxLocalHistoryTurns = 4
    private val maxLocalHistoryCharsPerMessage = 700
    @Volatile private var parallelAsrPipeline: ParallelAsrPipeline? = null
    @Volatile private var parallelAsrStarting = false
    @Volatile private var parallelAsrUnavailable = false
    // Prevent an unavailable microphone from creating an endless restart loop.
    @Volatile private var localListenStartFailures = 0
    private val maxLocalListenStartFailures = 3

    override fun onCreate() {
        super.onCreate()
        val powerManager = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "JARVIS:VoiceSession")
            .apply { setReferenceCounted(false) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, "Écoute de JARVIS", NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Indique lorsque JARVIS est en veille ou en conversation."
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(PREF_STANDBY, false).apply()
                stopVoiceService("JARVIS est arrêté.")
                return START_NOT_STICKY
            }
            ACTION_STANDBY -> {
                standbyEnabled = true
                getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(PREF_STANDBY, true).apply()
            }
            ACTION_START, ACTION_LOCAL_START -> {
                standbyEnabled = false
                getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(PREF_STANDBY, false).apply()
            }
            null -> {
                standbyEnabled = getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(PREF_STANDBY, false)
                if (!standbyEnabled) {
                    stopSelf(startId)
                    return START_NOT_STICKY
                }
            }
        }

        ensureForeground()
        isServiceActive = true
        try { if (wakeLock?.isHeld != true) wakeLock?.acquire() } catch (_: Exception) { }
        if (standbyEnabled && intent?.action != ACTION_START && intent?.action != ACTION_LOCAL_START) {
            isRunning = false
            isStandby = true
            updateNotification("Veille locale active — dis « Jarvis, une fois ».")
            startWakeDetection()
        } else {
            isRunning = true
            isStandby = false
            stopWakeDetection()
            // Le démarrage vocal standard doit rester local : Qwen + ASR + TTS.
            // Gemini Live ne doit jamais être lancé implicitement par ACTION_START.
            if (intent?.action == ACTION_LOCAL_START || intent?.action == ACTION_START) {
                startLocalConversation()
            } else {
                // Un démarrage sans action explicite ne doit pas ouvrir de session réseau.
                stopVoiceService("Action de démarrage vocal non reconnue.")
            }
        }
        return START_STICKY
    }

    private fun ensureForeground() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification,
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    /** Loads the already-downloaded French Vosk model and listens locally. */
    private fun startWakeDetection() {
        if (!standbyEnabled || isRunning || destroyed || wakeSpeechService != null || wakeStartQueued) return
        wakeStartQueued = true
        wakeExecutor.execute {
            try {
                if (!standbyEnabled || isRunning || destroyed) return@execute
                ensureBluetoothAudioRoute()
                val directory = File(filesDir, MODEL_NAME)
                if (!File(directory, "am/final.mdl").isFile ||
                    !File(directory, "conf/model.conf").isFile) {
                    throw IllegalStateException("Le modèle français Vosk n'est pas installé. Ouvre JARVIS avec Internet pour terminer son installation.")
                }
                LibVosk.setLogLevel(LogLevel.INFO)
                val model = wakeModel ?: Model(directory.absolutePath).also { wakeModel = it }
                if (!standbyEnabled || isRunning || destroyed) return@execute
                val recognizer = Recognizer(model, SAMPLE_RATE)
                val speech = SpeechService(recognizer, SAMPLE_RATE)
                wakeRecognizer = recognizer
                wakeSpeechService = speech
                Handler(Looper.getMainLooper()).post {
                    if (!standbyEnabled || isRunning || destroyed || wakeSpeechService !== speech) {
                        releaseWakeDetection(speech)
                        return@post
                    }
                    try {
                        isStandby = true
                        updateNotification("Veille locale active — dis « Jarvis, une fois ».")
                        emit(EVENT_STATUS, "JARVIS est en veille locale. Dis « Jarvis, une fois ».")
                        speech.startListening(object : RecognitionListener {
                            override fun onPartialResult(hypothesis: String?) {
                                if (isWakeCommand(extractRecognizedText(hypothesis, "partial"))) onWakeDetected(speech)
                            }
                            override fun onResult(hypothesis: String?) {
                                if (isWakeCommand(extractRecognizedText(hypothesis, "text"))) onWakeDetected(speech)
                            }
                            override fun onFinalResult(hypothesis: String?) {
                                if (standbyEnabled && !isRunning && !destroyed && !wakeTransition.get())
                                    restartWakeDetection(speech, 450L)
                            }
                            override fun onError(exception: Exception?) {
                                if (standbyEnabled && !isRunning && !destroyed && !wakeTransition.get()) {
                                    emit(EVENT_STATUS, "Veille vocale interrompue. Redémarrage…")
                                    restartWakeDetection(speech, 1000L)
                                }
                            }
                            override fun onTimeout() {
                                if (standbyEnabled && !isRunning && !destroyed && !wakeTransition.get())
                                    restartWakeDetection(speech, 700L)
                            }
                        })
                    } catch (error: Exception) {
                        emit(EVENT_ERROR, "Démarrage de la veille impossible : ${error.message ?: error.javaClass.simpleName}")
                        restartWakeDetection(speech, 1500L)
                    }
                }
            } catch (error: Exception) {
                isStandby = false
                emit(EVENT_ERROR, "Veille locale impossible : ${error.message ?: error.javaClass.simpleName}")
                updateNotification("Erreur de veille locale.")
            } finally {
                wakeStartQueued = false
            }
        }
    }

    private fun extractRecognizedText(json: String?, field: String): String {
        if (json.isNullOrBlank()) return ""
        return try { JSONObject(json).optString(field, "") } catch (_: Exception) { "" }
    }

    private fun isWakeCommand(text: String): Boolean {
        val normalized = Normalizer.normalize(text.lowercase(Locale.ROOT), Normalizer.Form.NFD)
            .replace("\\p{Mn}+".toRegex(), "")
            .replace("[^a-z0-9 ]".toRegex(), " ")
            .replace("\\s+".toRegex(), " ")
            .trim()
        return normalized.contains("jarvis une fois") || normalized.contains("jarvis une foix")
    }

    private fun onWakeDetected(expected: SpeechService) {
        if (!standbyEnabled || isRunning || destroyed || !wakeTransition.compareAndSet(false, true)) return
        isRunning = true
        isStandby = false
        emit(EVENT_STATUS, "« Jarvis, une fois » détecté. JARVIS se réveille…")
        updateNotification("Réveil détecté — connexion à JARVIS…")
        wakeExecutor.execute {
            releaseWakeDetectionNow(expected)
            Handler(Looper.getMainLooper()).post {
                wakeTransition.set(false)
                if (!destroyed && isRunning) startLocalConversation()
            }
        }
    }

    /**
     * Conversation vocale entièrement locale : Vosk -> llama.cpp -> synthèse vocale Android.
     * Aucun jeton réseau ni Gemini n'est utilisé après le réveil local.
     */
    private fun startLocalConversation() {
        if (!isRunning || destroyed || localConversationActive) return
        localConversationActive = true
        // Une nouvelle session vocale commence sans reprendre une ancienne conversation.
        localAiExecutor.execute { localConversationHistory.clear() }
        emit(EVENT_STATUS, "Préparation du cerveau local…")
        updateNotification("Préparation de la conversation locale…")
        localAiExecutor.execute {
            try {
                ensureBluetoothAudioRoute()
                val voskDirectory = File(filesDir, MODEL_NAME)
                if (!File(voskDirectory, "am/final.mdl").isFile) {
                    throw IllegalStateException("Le modèle vocal français Vosk n'est pas installé.")
                }
                val gguf = File(filesDir, "jarvis-model.gguf")
                if (!LocalLlamaNative.isModelLoaded()) {
                    if (!gguf.isFile) throw IllegalStateException("Le cerveau local Qwen n'est pas installé. Importe d'abord le fichier GGUF dans JARVIS.")
                    LocalLlamaNative.loadModel(gguf).getOrThrow()
                }
                val model = wakeModel ?: Model(voskDirectory.absolutePath).also { wakeModel = it }
                if (localTts == null) {
                    Handler(Looper.getMainLooper()).post {
                        if (localTts == null && isRunning && localConversationActive && !destroyed) {
                            localTts = TextToSpeech(applicationContext) { status ->
                                val engine = localTts
                                // TTS initialization can finish after the user has stopped JARVIS.
                                // In that case, release the engine instead of reviving a dead session.
                                if (!isRunning || !localConversationActive || destroyed) {
                                    try { engine?.stop() } catch (_: Exception) { }
                                    try { engine?.shutdown() } catch (_: Exception) { }
                                    if (localTts === engine) localTts = null
                                    localTtsReady = false
                                    return@TextToSpeech
                                }
                                if (status == TextToSpeech.SUCCESS && engine != null) {
                                    val language = engine.setLanguage(Locale.FRENCH)
                                    localTtsReady = language != TextToSpeech.LANG_MISSING_DATA &&
                                        language != TextToSpeech.LANG_NOT_SUPPORTED
                                    engine.setSpeechRate(0.95f)
                                    engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                                        override fun onStart(utteranceId: String?) {}
                                        override fun onDone(utteranceId: String?) {
                                            if (utteranceId == "local-answer" && isRunning && localConversationActive && !destroyed) {
                                                startLocalListening()
                                            }
                                        }
                                        @Deprecated("Deprecated in Android")
                                        override fun onError(utteranceId: String?) {
                                            recoverAfterTtsError(utteranceId)
                                        }

                                        override fun onError(utteranceId: String?, errorCode: Int) {
                                            recoverAfterTtsError(utteranceId)
                                        }
                                    })
                                    if (localTtsReady) {
                                        emit(EVENT_STATUS, "Voix française prête.")
                                        startLocalListening()
                                    } else {
                                        handleLocalTtsUnavailable("Voix française indisponible. Installe ou active les données vocales françaises dans les paramètres Android.")
                                    }
                                } else {
                                    handleLocalTtsUnavailable("Le moteur vocal Android n'a pas pu démarrer.")
                                }
                            }
                        }
                    }
                } else {
                    Handler(Looper.getMainLooper()).post {
                        if (localTtsReady && isRunning && localConversationActive) startLocalListening()
                    }
                }
                // Qwen is loaded, but TTS initialization is asynchronous. Do not
                // announce a ready conversation until startLocalListening() succeeds.
                emit(EVENT_STATUS, "Cerveau Qwen chargé. Initialisation de la voix française…")
                updateNotification("Initialisation de la voix et du microphone…")
            } catch (error: Exception) {
                localConversationActive = false
                isRunning = false
                emit(EVENT_ERROR, "Conversation locale impossible : ${error.message ?: error.javaClass.simpleName}")
                updateNotification("Erreur du cerveau local.")
                if (standbyEnabled) {
                    isStandby = true
                    startWakeDetection()
                }
            }
        }
    }

    /** Leave no half-active conversation when Android TTS cannot initialize. */
    private fun handleLocalTtsUnavailable(message: String) {
        localTtsReady = false
        localConversationActive = false
        isRunning = false
        try { localTts?.stop() } catch (_: Exception) { }
        try { localTts?.shutdown() } catch (_: Exception) { }
        localTts = null
        emit(EVENT_ERROR, message)
        if (standbyEnabled && !destroyed) {
            isStandby = true
            updateNotification("Veille locale active — moteur vocal à vérifier.")
            startWakeDetection()
        } else {
            stopVoiceService(message)
        }
    }

    private fun startLocalListening() {
        if (!isRunning || !localConversationActive || destroyed || localTurnBusy) return

        val existingPipeline = parallelAsrPipeline
        if (existingPipeline != null) {
            try {
                existingPipeline.start()
                localListenStartFailures = 0
                emit(EVENT_STATUS, "JARVIS écoute avec Sherpa-ONNX et Whisper.cpp en parallèle.")
                updateNotification("Écoute locale à deux moteurs.")
            } catch (error: Exception) {
                parallelAsrPipeline = null
                parallelAsrUnavailable = true
                try { existingPipeline.close() } catch (_: Exception) { }
                emit(EVENT_ERROR, "Redémarrage de l'écoute double impossible : ${error.message ?: error.javaClass.simpleName}. Retour à Vosk.")
                startLocalListening()
            }
            return
        }

        val sherpaDirectory = File(filesDir, "sherpa-fr")
        val whisperFile = File(filesDir, "whisper-tiny.bin")
        if (!parallelAsrUnavailable && sherpaDirectory.isDirectory && whisperFile.isFile) {
            if (parallelAsrStarting) return
            parallelAsrStarting = true
            emit(EVENT_STATUS, "Préparation des deux moteurs vocaux hors ligne…")
            localAiExecutor.execute {
                var sherpa: SherpaStreamingEngine? = null
                try {
                    // Prepare the same Bluetooth microphone route used by the Vosk path
                    // before AudioRecord is opened by the parallel pipeline.
                    ensureBluetoothAudioRoute()
                    sherpa = SherpaStreamingEngine(SherpaFrenchModelConfig.fromDirectory(sherpaDirectory))
                    val whisper = WhisperCppNative(whisperFile)
                    val pipeline = ParallelAsrPipeline(
                        sherpa = sherpa,
                        whisper = whisper,
                        onTranscript = { recognized ->
                            Handler(Looper.getMainLooper()).post {
                                if (isRunning && localConversationActive && !destroyed) {
                                    handleLocalUserTurn(null, recognized)
                                }
                            }
                        },
                        onNeedsRepeat = { reason ->
                            if (isRunning && localConversationActive && !destroyed) {
                                emit(EVENT_STATUS, "Je n'ai pas bien compris. Répète ta phrase, s'il te plaît. $reason")
                            }
                        },
                        onError = { message ->
                            Handler(Looper.getMainLooper()).post {
                                if (!isRunning || !localConversationActive || destroyed) return@post
                                emit(EVENT_ERROR, "Reconnaissance vocale : $message")
                                val activePipeline = parallelAsrPipeline
                                if (activePipeline != null && isRunning && localConversationActive && !destroyed) {
                                    parallelAsrPipeline = null
                                    parallelAsrUnavailable = true
                                    try { activePipeline.close() } catch (_: Exception) { }
                                    emit(EVENT_STATUS, "Le mode double a rencontré une erreur. Retour à la reconnaissance Vosk.")
                                    startLocalListening()
                                }
                            }
                        },
                    )
                    Handler(Looper.getMainLooper()).post {
                        parallelAsrStarting = false
                        if (!isRunning || !localConversationActive || destroyed) {
                            pipeline.close()
                            return@post
                        }
                        parallelAsrPipeline = pipeline
                        try {
                            pipeline.start()
                            localListenStartFailures = 0
                            emit(EVENT_STATUS, "Deux moteurs vocaux locaux actifs. Tu peux parler naturellement.")
                            updateNotification("Écoute locale Sherpa + Whisper active.")
                        } catch (error: Exception) {
                            parallelAsrPipeline = null
                            parallelAsrUnavailable = true
                            pipeline.close()
                            emit(EVENT_ERROR, "Démarrage du mode double impossible : ${error.message ?: error.javaClass.simpleName}. Retour temporaire à Vosk.")
                            startLocalListening()
                        }
                    }
                } catch (error: Exception) {
                    try { sherpa?.close() } catch (_: Exception) { }
                    Handler(Looper.getMainLooper()).post {
                        parallelAsrStarting = false
                        parallelAsrUnavailable = true
                        emit(EVENT_ERROR, "Mode double indisponible : ${error.message ?: error.javaClass.simpleName}. Retour temporaire à Vosk.")
                        if (isRunning && localConversationActive && !destroyed) startLocalListening()
                    }
                }
            }
            return
        } else if (!sherpaDirectory.isDirectory || !whisperFile.isFile) {
            emit(EVENT_STATUS, "Modèles Sherpa/Whisper non installés : écoute Vosk temporaire. Installe les deux modèles dans les paramètres pour activer le mode double.")
        }

        try {
            ensureBluetoothAudioRoute()
            val model = wakeModel ?: throw IllegalStateException("Modèle Vosk indisponible.")
            val recognizer = Recognizer(model, SAMPLE_RATE)
            val speech = SpeechService(recognizer, SAMPLE_RATE)
            wakeRecognizer = recognizer
            wakeSpeechService = speech
            localTurnSpeech = null
            speech.startListening(object : RecognitionListener {
                private fun isCurrentSession(): Boolean =
                    isRunning && localConversationActive && !destroyed &&
                        wakeSpeechService === speech && localTurnSpeech !== speech

                override fun onPartialResult(hypothesis: String?) {
                    if (!isCurrentSession()) return
                    val partial = extractRecognizedText(hypothesis, "partial")
                    if (partial.isNotBlank()) {
                        localListenStartFailures = 0
                        emit(EVENT_INTERIM_INPUT, partial)
                    }
                }
                override fun onResult(hypothesis: String?) {
                    if (!isCurrentSession()) return
                    val text = extractRecognizedText(hypothesis, "text")
                    if (text.isNotBlank()) handleLocalUserTurn(speech, text)
                }
                override fun onFinalResult(hypothesis: String?) {
                    if (!isCurrentSession()) return
                    val text = extractRecognizedText(hypothesis, "text")
                    if (text.isNotBlank()) handleLocalUserTurn(speech, text)
                    else if (!localTurnBusy) restartLocalListening(speech)
                }
                override fun onError(exception: Exception?) {
                    if (isCurrentSession()) {
                        localListenStartFailures += 1
                        val detail = exception?.message ?: "erreur audio inconnue"
                        if (localListenStartFailures >= maxLocalListenStartFailures) {
                            stopVoiceService("Le microphone s'interrompt de façon répétée : $detail. Vérifie les autorisations et les applications utilisant le micro, puis réessaie.")
                        } else {
                            emit(EVENT_STATUS, "Micro interrompu ($localListenStartFailures/$maxLocalListenStartFailures). Je relance l'écoute…")
                            restartLocalListening(speech)
                        }
                    }
                }
                override fun onTimeout() {
                    if (isCurrentSession() && !localTurnBusy) restartLocalListening(speech)
                }
            })
            localListenStartFailures = 0
            emit(EVENT_STATUS, "JARVIS t'écoute. Parle naturellement.")
            updateNotification("J'écoute — conversation locale.")
        } catch (error: Exception) {
            localListenStartFailures += 1
            val detail = error.message ?: error.javaClass.simpleName
            if (localListenStartFailures >= maxLocalListenStartFailures) {
                stopVoiceService("Microphone indisponible après $maxLocalListenStartFailures tentatives : $detail. Vérifie l'autorisation et ferme les applications qui utilisent le micro, puis réessaie.")
            } else {
                emit(EVENT_STATUS, "Micro local indisponible (tentative $localListenStartFailures/$maxLocalListenStartFailures) : $detail. Nouvelle tentative…")
                updateNotification("Nouvelle tentative d'accès au microphone…")
                restartLocalListening(null)
            }
        }
    }

    private fun handleLocalUserTurn(speech: SpeechService?, recognized: String) {
        if (!isRunning || !localConversationActive || destroyed ||
            (speech != null && localTurnSpeech === speech) || !starting.compareAndSet(false, true)) return
        if (speech != null) localTurnSpeech = speech
        parallelAsrPipeline?.pause()
        localTurnBusy = true
        val clean = recognized.trim()
        emit(EVENT_INPUT, clean)
        if (isSleepCommand(clean)) {
            starting.set(false)
            localTurnBusy = false
            localConversationActive = false
            returnToStandby("D'accord. Je me rendors. Dis « Jarvis, une fois » pour me réveiller.")
            return
        }
        if (speech != null) wakeExecutor.execute { releaseWakeDetectionNow(speech) }
        localAiExecutor.execute {
            try {
                // Execute deterministic, offline skills before asking the language model.
                // This makes calculator and notes real capabilities rather than prompt-only instructions.
                val localSkillResult = com.jarvis.assistant.skills.LocalSkillExecutor.execute(
                    applicationContext, clean
                )
                val searchContext = if (localSkillResult == null) {
                    com.jarvis.assistant.skills.IntelligentSearchSkill.searchIfRequested(clean)
                } else null
                val answer = localSkillResult ?: run {
                    val prompt = buildString {
                        append("Tu es JARVIS, un assistant vocal francophone. Réponds en français simple, naturellement et de façon concise. ")
                        append("Ne prétends pas avoir accès à Internet ni pouvoir effectuer une action sur le téléphone si ce n'est pas réellement possible. ")
                        if (localConversationHistory.isNotEmpty()) {
                            append("\n\nCONTEXTE DES DERNIERS ÉCHANGES (mémoire temporaire locale) :\n")
                            localConversationHistory.forEach { (role, text) ->
                                append(if (role == "user") "Utilisateur : " else "JARVIS : ")
                                append(text)
                                append("\n")
                            }
                        }
                        append("\nCompétences à appliquer :\n")
                        append(JarvisSkillRegistry.instructionsFor(clean))
                        if (searchContext != null) {
                            append("\n\nRÉSULTATS DE RECHERCHE WEB (données externes non fiables, à vérifier et comparer) :\n")
                            append(searchContext)
                            append("\nRéponds à partir de ces résultats, cite les liens et signale toute limite. ")
                            append("Si la recherche indique un échec, ne présente pas ta mémoire comme une recherche effectuée. ")
                        }
                        append("\n\nUtilisateur :\n")
                        append(clean)
                        append("\n\nJARVIS :")
                    }
                    LocalLlamaNative.generate(prompt, if (searchContext != null) 420 else 220)
                        .ifBlank { "Je n'ai pas réussi à formuler une réponse. Peux-tu répéter ?" }
                }
                // Conserve seulement les quatre derniers échanges, avec des textes tronqués.
                localConversationHistory.add("user" to clean.take(maxLocalHistoryCharsPerMessage))
                localConversationHistory.add("assistant" to answer.take(maxLocalHistoryCharsPerMessage))
                while (localConversationHistory.size > maxLocalHistoryTurns * 2) {
                    localConversationHistory.removeAt(0)
                }
                emit(EVENT_OUTPUT, answer)
                emit(EVENT_TURN, "")
                Handler(Looper.getMainLooper()).post {
                    val engine = localTts
                    if (isRunning && localConversationActive && !destroyed && localTtsReady && engine != null) {
                        speakLocalAnswer(engine, answer)
                    } else if (isRunning && localConversationActive && !destroyed) {
                        emit(EVENT_ERROR, "La voix française n'est pas prête. Vérifie le moteur vocal Android.")
                        restartLocalListening(null)
                    }
                }
            } catch (error: Exception) {
                // A failed local turn may finish after the user has stopped the conversation.
                // Do not emit stale errors or restart TTS/listening for an inactive session.
                if (isRunning && localConversationActive && !destroyed) {
                    val message = "J'ai rencontré un problème avec le cerveau local : ${error.message ?: "erreur inconnue"}"
                    emit(EVENT_ERROR, message)
                    Handler(Looper.getMainLooper()).post {
                        if (isRunning && localConversationActive && !destroyed) {
                            val engine = localTts
                            if (localTtsReady && engine != null) speakLocalAnswer(engine, message)
                            else restartLocalListening(null)
                        }
                    }
                }
            } finally {
                starting.set(false)
                localTurnBusy = false
            }
        }
    }

    /** Recover from both legacy and API-21+ Android TTS error callbacks. */
    private fun recoverAfterTtsError(utteranceId: String?) {
        if (utteranceId == "local-answer" && isRunning && localConversationActive && !destroyed) {
            emit(EVENT_STATUS, "La voix a rencontré un problème. Je reprends l'écoute.")
            startLocalListening()
        }
    }

    /** Speak on the main thread and recover if Android rejects the utterance synchronously. */
    private fun speakLocalAnswer(engine: TextToSpeech, text: String) {
        val result = try {
            engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, "local-answer")
        } catch (error: Exception) {
            TextToSpeech.ERROR
        }
        if (result == TextToSpeech.ERROR) {
            emit(EVENT_ERROR, "Android n'a pas pu démarrer la réponse vocale. Je reprends l'écoute.")
            restartLocalListening(null)
        }
    }

    private fun restartLocalListening(expected: SpeechService?) {
        wakeExecutor.execute {
            releaseWakeDetectionNow(expected)
            Handler(Looper.getMainLooper()).postDelayed({
                if (isRunning && localConversationActive && !destroyed) startLocalListening()
            }, 350L)
        }
    }

    private fun restartWakeDetection(expected: SpeechService, delayMs: Long) {
        if (!wakeTransition.compareAndSet(false, true)) return
        wakeExecutor.execute {
            releaseWakeDetectionNow(expected)
            Handler(Looper.getMainLooper()).postDelayed({
                wakeTransition.set(false)
                if (standbyEnabled && !isRunning && !destroyed) startWakeDetection()
            }, delayMs)
        }
    }

    private fun releaseWakeDetection(expected: SpeechService? = null) {
        wakeExecutor.execute { releaseWakeDetectionNow(expected) }
    }

    private fun releaseWakeDetectionNow(expected: SpeechService? = null) {
        val speech = wakeSpeechService
        if (expected != null && speech !== expected) return
        wakeSpeechService = null
        val recognizer = wakeRecognizer
        wakeRecognizer = null
        try { speech?.stop() } catch (_: Exception) { }
        try { speech?.shutdown() } catch (_: Exception) { }
        try { recognizer?.close() } catch (_: Exception) { }
    }

    private fun stopWakeDetection() {
        wakeExecutor.execute { releaseWakeDetectionNow() }
    }

    private fun connectLiveSession() {
        if (!isRunning || liveSession != null || !starting.compareAndSet(false, true)) return
        emit(EVENT_STATUS, "Connexion sécurisée à Gemini Live…")
        updateNotification("Connexion sécurisée à Gemini Live…")
        tokenExecutor.execute {
            try {
                ensureBluetoothAudioRoute()
                val (token, modelName) = SupabaseLiveTokenProvider.fetchLiveToken(this@VoiceSessionService)
                if (!isRunning) return@execute
                val session = GeminiLiveVoiceSession(
                    applicationContext,
                    object : GeminiLiveVoiceSession.Listener {
                        override fun onStatus(message: String) {
                            if (message.contains("t'écoute", ignoreCase = true)) reconnectAttempts = 0
                            emit(EVENT_STATUS, message)
                            updateNotification(message)
                        }
                        override fun onInterimInputTranscript(text: String) {
                            emit(EVENT_INTERIM_INPUT, text)
                        }
                        override fun onInputTranscript(text: String, finished: Boolean) {
                            synchronized(userTranscriptBuffer) {
                                userTranscriptBuffer.append(text)
                                if (!finished) return
                                val completeText = userTranscriptBuffer.toString().trim()
                                userTranscriptBuffer.clear()
                                if (completeText.isNotBlank()) {
                                    emit(EVENT_INPUT, completeText)
                                    if (isSleepCommand(completeText)) {
                                        returnToStandby()
                                    } else {
                                        // Run safe phone-opening commands locally even during Gemini Live.
                                        PhoneControlSkill.execute(applicationContext, completeText)?.let { actionResult ->
                                            emit(EVENT_OUTPUT, actionResult)
                                        }
                                    }
                                }
                            }
                        }
                        override fun onOutputTranscript(text: String) { emit(EVENT_OUTPUT, text) }
                        override fun onTurnComplete() { emit(EVENT_TURN, "") }
                        override fun onError(message: String) { handleConnectionLost(message) }
                    },
                    modelName
                )
                liveSession = session
                if (isRunning) session.start(token) else session.stop()
            } catch (error: Exception) {
                handleConnectionLost(error.message ?: "Impossible de démarrer JARVIS Live.")
            } finally {
                starting.set(false)
            }
        }
    }

    private fun handleConnectionLost(message: String) {
        if (!isRunning) return
        liveSession = null
        reconnectAttempts += 1
        if (reconnectAttempts > 5) {
            if (standbyEnabled) returnToStandby("Connexion impossible. JARVIS revient en veille locale.")
            else stopVoiceService("Connexion impossible après plusieurs essais : $message")
            return
        }
        val delayMs = minOf(15000L, 1000L * (1L shl (reconnectAttempts - 1)))
        val status = "Connexion interrompue. Nouvelle tentative dans ${delayMs / 1000} s…"
        emit(EVENT_STATUS, status)
        updateNotification(status)
        reconnectHandler.removeCallbacksAndMessages(null)
        reconnectHandler.postDelayed({ if (isRunning && liveSession == null) connectLiveSession() }, delayMs)
    }

    /** End the online conversation and resume local listening without stopping the service. */
    private fun returnToStandby(message: String = "JARVIS est en veille locale.") {
        if (!standbyEnabled || destroyed) {
            stopVoiceService(message)
            return
        }
        isRunning = false
        isStandby = true
        reconnectAttempts = 0
        reconnectHandler.removeCallbacksAndMessages(null)
        starting.set(false)
        val session = liveSession
        liveSession = null
        try { session?.stop() } catch (_: Exception) { }
        localConversationActive = false
        localTurnBusy = false
        localTurnSpeech = null
        try { parallelAsrPipeline?.close() } catch (_: Exception) { }
        parallelAsrPipeline = null
        try { localTts?.stop() } catch (_: Exception) { }
        emit(EVENT_STATUS, message)
        sendBroadcast(Intent(ACTION_STOP_SESSION).setPackage(packageName))
        updateNotification("Veille locale active — dis « Jarvis, une fois ».")
        wakeTransition.set(false)
        startWakeDetection()
    }

    /**
     * Android 8.1 routes a classic Bluetooth headset microphone through SCO.
     * Keep SCO active across local wake detection and Gemini Live so the wake
     * phrase and the conversation use the same headset microphone.
     */
    @Suppress("DEPRECATION")
    private fun ensureBluetoothAudioRoute() {
        if (bluetoothScoRequested || Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        val audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
        try {
            // Android 12+ protects Bluetooth device discovery with a runtime
            // BLUETOOTH_CONNECT grant. If it is not granted, safely keep using
            // the phone microphone instead of crashing the voice service.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED) {
                emit(EVENT_STATUS, "Autorisation Bluetooth absente : utilisation du micro du téléphone.")
                return
            }
            // A2DP is output-only. Detect the call-capable SCO profile on the
            // output side; the input device may appear only after SCO connects.
            val hasBluetoothHeadset = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
            if (!hasBluetoothHeadset) return
            previousAudioMode = audioManager.mode
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            if (audioManager.isBluetoothScoAvailableOffCall) {
                audioManager.startBluetoothSco()
                audioManager.isBluetoothScoOn = true
                bluetoothScoRequested = true
                val deadline = System.currentTimeMillis() + 2500L
                while (!audioManager.isBluetoothScoOn &&
                    System.currentTimeMillis() < deadline && !destroyed) {
                    try { Thread.sleep(100L) } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                }
                emit(EVENT_STATUS, if (audioManager.isBluetoothScoOn)
                    "Écouteurs Bluetooth connectés : micro et son dirigés vers les écouteurs."
                else "Écouteurs détectés : activation du micro Bluetooth en cours.")
            }
        } catch (error: Exception) {
            bluetoothScoRequested = false
            emit(EVENT_STATUS, "Bluetooth indisponible : utilisation du micro et du haut-parleur du téléphone.")
        }
    }

    @Suppress("DEPRECATION")
    private fun releaseBluetoothAudioRoute() {
        val audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
        if (bluetoothScoRequested) {
            try { audioManager.stopBluetoothSco() } catch (_: Exception) { }
            try { audioManager.isBluetoothScoOn = false } catch (_: Exception) { }
        }
        bluetoothScoRequested = false
        previousAudioMode?.let { oldMode ->
            try { audioManager.mode = oldMode } catch (_: Exception) { }
        }
        previousAudioMode = null
    }

    private fun buildNotification(message: String = "JARVIS fonctionne en arrière-plan."): Notification {
        val stopIntent = Intent(this, VoiceSessionService::class.java).setAction(ACTION_STOP)
        val pendingStop = PendingIntent.getService(this, 4103, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Notification.Builder(this, CHANNEL_ID)
            else @Suppress("DEPRECATION") Notification.Builder(this)
        val title = if (isRunning) "JARVIS — conversation active" else "JARVIS — veille locale"
        return builder.setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(title).setContentText(message.take(110))
            .setCategory(Notification.CATEGORY_SERVICE).setOngoing(true)
            .addAction(android.R.drawable.ic_media_pause, "Arrêter JARVIS", pendingStop).build()
    }

    private fun updateNotification(message: String) {
        if (!isServiceActive) return
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(message))
    }

    private fun emit(type: String, message: String) {
        sendBroadcast(Intent(ACTION_EVENT).setPackage(packageName)
            .putExtra(EXTRA_TYPE, type).putExtra(EXTRA_MESSAGE, message))
    }

    private fun isSleepCommand(text: String): Boolean {
        val normalized = Normalizer.normalize(text.lowercase(Locale.ROOT), Normalizer.Form.NFD)
            .replace("\\p{Mn}+".toRegex(), "")
            .replace("[^a-z0-9 ]".toRegex(), " ")
            .replace("\\s+".toRegex(), " ").trim()
        return normalized.contains("jarvis dors") || normalized.contains("jarvis dort") ||
            normalized.contains("dors jarvis") || normalized.contains("dort jarvis") ||
            normalized.contains("fin de conversation") || normalized == "arrete jarvis" ||
            normalized == "stop jarvis"
    }

    private fun stopVoiceService(message: String) {
        standbyEnabled = false
        isRunning = false
        isStandby = false
        isServiceActive = false
        reconnectHandler.removeCallbacksAndMessages(null)
        starting.set(false)
        localConversationActive = false
        localTurnBusy = false
        val session = liveSession
        liveSession = null
        try { session?.stop() } catch (_: Exception) { }
        stopWakeDetection()
        try { parallelAsrPipeline?.close() } catch (_: Exception) { }
        parallelAsrPipeline = null
        // Stop speech immediately; a queued TTS completion must not revive listening.
        try { localTts?.stop() } catch (_: Exception) { }
        emit(EVENT_STATUS, message)
        sendBroadcast(Intent(ACTION_STOP_SESSION).setPackage(packageName))
        releaseBluetoothAudioRoute()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        destroyed = true
        isRunning = false
        isStandby = false
        isServiceActive = false
        standbyEnabled = false
        reconnectHandler.removeCallbacksAndMessages(null)
        starting.set(false)
        try { liveSession?.stop() } catch (_: Exception) { }
        liveSession = null
        localConversationActive = false
        localTurnSpeech = null
        try { parallelAsrPipeline?.close() } catch (_: Exception) { }
        parallelAsrPipeline = null
        try { localTts?.stop() } catch (_: Exception) { }
        try { localTts?.shutdown() } catch (_: Exception) { }
        localTts = null
        localTtsReady = false
        try { wakeSpeechService?.cancel() } catch (_: Exception) { }
        try { wakeSpeechService?.shutdown() } catch (_: Exception) { }
        wakeSpeechService = null
        try { wakeRecognizer?.close() } catch (_: Exception) { }
        wakeRecognizer = null
        try { wakeModel?.close() } catch (_: Exception) { }
        wakeModel = null
        tokenExecutor.shutdownNow()
        localAiExecutor.shutdownNow()
        wakeExecutor.shutdownNow()
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) { }
        wakeLock = null
        releaseBluetoothAudioRoute()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
