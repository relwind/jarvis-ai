package com.jarvis.assistant.ai

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.AudioManager
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Process
import android.util.Base64
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Full-duplex Gemini Live audio transport.
 *
 * The caller must obtain a short-lived, single-use Live API token from a trusted
 * backend. A long-lived Gemini API key must never be passed to this class.
 *
 * Audio input: 16 kHz, PCM16, mono.
 * Audio output: 24 kHz, PCM16, mono.
 */
class GeminiLiveVoiceSession(
    private val context: Context,
    private val listener: Listener,
    private val model: String = "models/gemini-3.8-live"
) {
    interface Listener {
        fun onStatus(message: String)
        fun onInputTranscript(text: String, finished: Boolean)
        fun onInterimInputTranscript(text: String)
        fun onOutputTranscript(text: String)
        fun onTurnComplete()
        fun onError(message: String)
    }

    companion object {
        private const val LIVE_ENDPOINT =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1alpha.GenerativeService.BidiGenerateContentConstrained"
        private const val INPUT_RATE = 16000
        private const val OUTPUT_RATE = 24000
        private const val AUDIO_CHUNK_BYTES = 3200 // 100 ms at 16 kHz, mono, PCM16
    }

    private val client = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private val active = AtomicBoolean(false)
    private val microphoneRunning = AtomicBoolean(false)
    private val playbackExecutor = Executors.newSingleThreadExecutor()
    private val playbackGeneration = AtomicInteger(0)
    @Volatile private var socket: WebSocket? = null
    @Volatile private var recorder: AudioRecord? = null
    @Volatile private var player: AudioTrack? = null
    @Volatile private var echoCanceler: AcousticEchoCanceler? = null
    @Volatile private var noiseSuppressor: NoiseSuppressor? = null
    @Volatile private var automaticGainControl: AutomaticGainControl? = null
    @Volatile private var setupComplete = false
    @Volatile private var userRequestedStop = false

    /** Connect once for one explicit user-started conversation. */
    fun start(ephemeralToken: String) {
        if (active.get()) return
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED) {
            listener.onError("L'autorisation du microphone est nécessaire.")
            return
        }
        val token = ephemeralToken.trim()
        if (token.isBlank() || !token.startsWith("auth_tokens/")) {
            listener.onError("Le jeton vocal temporaire est absent ou invalide.")
            return
        }
        userRequestedStop = false
        active.set(true)
        listener.onStatus("Connexion sécurisée à Gemini Live…")
        val encoded = URLEncoder.encode(token, "UTF-8")
        val request = Request.Builder()
            .url("$LIVE_ENDPOINT?access_token=$encoded")
            .build()
        socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (!active.get()) {
                    webSocket.close(1000, "Session closed")
                    return
                }
                socket = webSocket
                webSocket.send(createSetupMessage().toString())
                listener.onStatus("Initialisation de la conversation vocale…")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (active.get()) handleServerMessage(text)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                val wasActive = active.getAndSet(false)
                stopAudioResources()
                if (wasActive && !userRequestedStop) {
                    listener.onError("Gemini a fermé la connexion (code $code). Reconnexion en cours.")
                } else {
                    listener.onStatus("Conversation vocale fermée.")
                }
            }

            override fun onFailure(webSocket: WebSocket, error: Throwable, response: Response?) {
                val wasActive = active.getAndSet(false)
                stopAudioResources()
                if (wasActive && !userRequestedStop) {
                    listener.onError("Connexion vocale interrompue : ${error.message ?: "erreur réseau"}.")
                }
            }
        })
    }

    /** Send a short text context or instruction through the active live session. */
    fun sendText(text: String) {
        if (!active.get() || !setupComplete || text.isBlank()) return
        val message = JSONObject().put(
            "realtimeInput", JSONObject().put("text", text)
        )
        socket?.send(message.toString())
    }

    /** Stop microphone, playback and the WebSocket immediately. */
    fun stop() {
        userRequestedStop = true
        if (!active.getAndSet(false)) return
        microphoneRunning.set(false)
        try {
            socket?.send(JSONObject().put(
                "realtimeInput", JSONObject().put("audioStreamEnd", true)
            ).toString())
        } catch (_: Exception) { }
        socket?.close(1000, "User ended conversation")
        socket = null
        stopAudioResources()
        listener.onStatus("JARVIS est en veille.")
    }

    private fun createSetupMessage(): JSONObject {
        val enabledSkills = com.jarvis.assistant.skills.JarvisSkillRegistry.all()
            .filter { com.jarvis.assistant.skills.JarvisSkillRegistry.isEnabled(it.id) }
        val skillInstructions = enabledSkills.joinToString("\n\n") {
            "COMPÉTENCE ${it.name} : ${it.instruction}"
        }
        val instruction = """
            Tu es JARVIS, l'assistant personnel de l'utilisateur.
            Parle naturellement en français, avec des réponses claires et directes.
            Tu es dans une conversation vocale en direct : réponds naturellement, même si
            l'utilisateur parle vite, enchaîne les mots, fait des pauses ou a un accent francophone
            d'Afrique de l'Ouest. Ne lui demande pas de parler lentement sauf si tu n'as vraiment
            pas compris.
            Corrige mentalement les petites erreurs probables de transcription à partir du contexte,
            mais ne devine jamais un nom, un nombre, une unité, une date ou une consigne qui change
            le sens. Si une donnée importante est incertaine, demande de la répéter précisément.
            Privilégie le sens de la phrase entière plutôt qu'un mot isolé.
            À CHAQUE nouvelle demande, sélectionne automatiquement les compétences pertinentes
            dans le catalogue ci-dessous. Les compétences générales restent disponibles à tout moment;
            active celles qui correspondent au sujet sans attendre que l'utilisateur prononce le mot
            « skill ». Combine plusieurs compétences si nécessaire.
            Ne réponds pas aux bruits ambiants comme s'ils étaient forcément adressés à toi.
            Si tu n'es pas sûr que l'utilisateur s'adresse à toi, demande brièvement confirmation.
            N'affirme jamais avoir exécuté une action du téléphone sans confirmation réelle.

            CATALOGUE DES COMPÉTENCES ACTIVÉES :
            $skillInstructions
        """.trimIndent()
        return JSONObject().put(
            "setup",
            JSONObject()
                .put("model", model)
                .put(
                    "realtimeInputConfig",
                    JSONObject()
                        .put(
                            "automaticActivityDetection",
                            JSONObject()
                                .put("disabled", false)
                                .put("startOfSpeechSensitivity", "START_SENSITIVITY_HIGH")
                                .put("endOfSpeechSensitivity", "END_SENSITIVITY_LOW")
                                .put("prefixPaddingMs", 200)
                                .put("silenceDurationMs", 1500)
                        )
                        .put("activityHandling", "START_OF_ACTIVITY_INTERRUPTS")
                        .put("turnCoverage", "TURN_INCLUDES_ONLY_ACTIVITY")
                )
                .put(
                    "generationConfig",
                    JSONObject()
                        .put("responseModalities", org.json.JSONArray().put("AUDIO"))
                        .put("temperature", 0.7)
                        .put(
                            "speechConfig",
                            JSONObject().put(
                                "voiceConfig",
                                JSONObject().put(
                                    "prebuiltVoiceConfig",
                                    JSONObject().put("voiceName", "Aoede")
                                )
                            ).put("languageCode", "fr-FR")
                        )
                )
                .put(
                    "inputAudioTranscription",
                    JSONObject()
                        .put("languageCodes", org.json.JSONArray().put("fr-FR"))
                        .put(
                            "customVocabulary",
                            org.json.JSONArray()
                                .put("JARVIS")
                                .put("Gemini")
                                .put("Supabase")
                                .put("Android")
                                .put("GitHub")
                                .put("Vercel")
                                .put("Qwen")
                                .put("GGUF")
                                .put("Burkina Faso")
                                .put("Ouagadougou")
                                .put("Orange")
                                .put("Moov")
                                .put("Telecel")
                                .put("BEP2")
                                .put("mécanique générale")
                        )
                        .put("mode", "VERBATIM")
                )
                .put("outputAudioTranscription", JSONObject())
                .put(
                    "systemInstruction",
                    JSONObject().put(
                        "parts",
                        org.json.JSONArray().put(JSONObject().put("text", instruction))
                    )
                )
        )
    }

    private fun handleServerMessage(raw: String) {
        try {
            val root = JSONObject(raw)
            if (root.has("setupComplete")) {
                setupComplete = true
                listener.onStatus("JARVIS t'écoute. Parle naturellement.")
                startMicrophone()
                return
            }
            val serverContent = root.optJSONObject("serverContent") ?: return
            serverContent.optJSONObject("interimInputTranscription")
                ?.optString("text")
                ?.takeIf { it.isNotBlank() }
                ?.let(listener::onInterimInputTranscript)
            serverContent.optJSONObject("inputTranscription")?.let { transcription ->
                val text = transcription.optString("text")
                if (text.isNotBlank()) {
                    listener.onInputTranscript(text, transcription.optBoolean("finished", true))
                }
            }
            serverContent.optJSONObject("outputTranscription")
                ?.optString("text")
                ?.takeIf { it.isNotBlank() }
                ?.let(listener::onOutputTranscript)

            if (serverContent.optBoolean("interrupted", false)) {
                // Invalide immédiatement les anciens morceaux audio en attente.
                playbackGeneration.incrementAndGet()
                try {
                    player?.pause()
                    player?.flush()
                    if (active.get()) player?.play()
                } catch (_: Exception) { }
                listener.onStatus("Je t'écoute, tu peux continuer.")
            }

            val parts = serverContent.optJSONObject("modelTurn")?.optJSONArray("parts")
            if (parts != null) {
                for (index in 0 until parts.length()) {
                    val inlineData = parts.optJSONObject(index)?.optJSONObject("inlineData")
                    val encodedAudio = inlineData?.optString("data").orEmpty()
                    if (encodedAudio.isNotBlank()) {
                        playAudioChunk(Base64.decode(encodedAudio, Base64.DEFAULT))
                    }
                }
            }
            if (serverContent.optBoolean("turnComplete", false)) {
                listener.onTurnComplete()
                listener.onStatus("Je t'écoute.")
            }
        } catch (error: Exception) {
            listener.onError("Réponse audio illisible : ${error.message ?: "format inattendu"}.")
        }
    }

    private fun startMicrophone() {
        if (!active.get() || !microphoneRunning.compareAndSet(false, true)) return
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            var localRecorder: AudioRecord? = null
            try {
                val minBuffer = AudioRecord.getMinBufferSize(
                    INPUT_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                )
                if (minBuffer <= 0) throw IllegalStateException("Microphone non disponible.")
                val bufferSize = maxOf(minBuffer * 2, AUDIO_CHUNK_BYTES * 2)
                localRecorder = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    INPUT_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferSize
                )
                if (localRecorder.state != AudioRecord.STATE_INITIALIZED) {
                    throw IllegalStateException("Impossible d'initialiser le microphone.")
                }
                recorder = localRecorder
                // Les traitements matériels disponibles améliorent la voix parlée
                // lorsque le débit augmente ou que le niveau sonore varie.
                val sessionId = localRecorder.audioSessionId
                if (AcousticEchoCanceler.isAvailable()) {
                    echoCanceler = runCatching {
                        AcousticEchoCanceler.create(sessionId)?.apply { enabled = true }
                    }.getOrNull()
                }
                if (NoiseSuppressor.isAvailable()) {
                    noiseSuppressor = runCatching {
                        NoiseSuppressor.create(sessionId)?.apply { enabled = true }
                    }.getOrNull()
                }
                if (AutomaticGainControl.isAvailable()) {
                    automaticGainControl = runCatching {
                        AutomaticGainControl.create(sessionId)?.apply { enabled = true }
                    }.getOrNull()
                }
                localRecorder.startRecording()
                val buffer = ByteArray(AUDIO_CHUNK_BYTES)
                while (active.get() && microphoneRunning.get()) {
                    val count = localRecorder.read(buffer, 0, buffer.size)
                    if (count > 0 && active.get()) {
                        val frame = if (count == buffer.size) buffer.copyOf()
                        else buffer.copyOf(count)
                        val blob = JSONObject()
                            .put("mimeType", "audio/pcm;rate=16000")
                            .put("data", Base64.encodeToString(frame, Base64.NO_WRAP))
                        val sent = socket?.send(
                            JSONObject().put(
                                "realtimeInput",
                                JSONObject().put("audio", blob)
                            ).toString()
                        ) ?: false
                        if (!sent) break
                    } else if (count < 0) {
                        throw IllegalStateException("Erreur de lecture du microphone ($count).")
                    }
                }
            } catch (error: Exception) {
                if (active.get()) listener.onError(
                    "Erreur du microphone : ${error.message ?: "inconnue"}."
                )
                stop()
            } finally {
                microphoneRunning.set(false)
                try { localRecorder?.stop() } catch (_: Exception) { }
                try { localRecorder?.release() } catch (_: Exception) { }
                if (recorder === localRecorder) recorder = null
            }
        }, "JarvisLiveMicrophone").start()
    }

    private fun playAudioChunk(pcm: ByteArray) {
        if (!active.get() || pcm.isEmpty()) return
        val generation = playbackGeneration.get()
        try {
            playbackExecutor.execute {
                if (!active.get() || generation != playbackGeneration.get()) return@execute
                try {
                    var track = player
                    if (track == null || track.state != AudioTrack.STATE_INITIALIZED) {
                        val minBuffer = AudioTrack.getMinBufferSize(
                            OUTPUT_RATE,
                            AudioFormat.CHANNEL_OUT_MONO,
                            AudioFormat.ENCODING_PCM_16BIT
                        )
                        if (minBuffer <= 0) throw IllegalStateException("Sortie audio indisponible.")
                        track = AudioTrack.Builder()
                            .setAudioAttributes(
                                AudioAttributes.Builder()
                                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                    .build()
                            )
                            .setAudioFormat(
                                AudioFormat.Builder()
                                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                    .setSampleRate(OUTPUT_RATE)
                                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                                    .build()
                            )
                            .setBufferSizeInBytes(maxOf(minBuffer * 2, pcm.size * 4))
                            .setTransferMode(AudioTrack.MODE_STREAM)
                            .build()
                        if (track.state != AudioTrack.STATE_INITIALIZED) {
                            track.release()
                            throw IllegalStateException("Impossible d'initialiser le haut-parleur.")
                        }
                        player = track
                    }
                    if (track.playState != AudioTrack.PLAYSTATE_PLAYING) track.play()
                    var offset = 0
                    while (offset < pcm.size && active.get() &&
                        generation == playbackGeneration.get()) {
                        val written = track.write(
                            pcm, offset, pcm.size - offset, AudioTrack.WRITE_NON_BLOCKING
                        )
                        if (written > 0) {
                            offset += written
                        } else if (written == 0) {
                            Thread.sleep(4)
                        } else {
                            throw IllegalStateException("Écriture audio impossible ($written).")
                        }
                    }
                } catch (error: Exception) {
                    if (active.get() && generation == playbackGeneration.get()) {
                        listener.onError("Erreur de lecture audio : ${error.message ?: "inconnue"}.")
                    }
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) { }
    }

    private fun stopAudioResources() {
        microphoneRunning.set(false)
        playbackGeneration.incrementAndGet()
        playbackExecutor.shutdownNow()
        val currentRecorder = recorder
        recorder = null
        try { currentRecorder?.stop() } catch (_: Exception) { }
        try { currentRecorder?.release() } catch (_: Exception) { }
        val currentPlayer = player
        player = null
        try { currentPlayer?.pause() } catch (_: Exception) { }
        try { currentPlayer?.flush() } catch (_: Exception) { }
        try { currentPlayer?.release() } catch (_: Exception) { }
        try { echoCanceler?.release() } catch (_: Exception) { }
        try { noiseSuppressor?.release() } catch (_: Exception) { }
        try { automaticGainControl?.release() } catch (_: Exception) { }
        echoCanceler = null
        noiseSuppressor = null
        automaticGainControl = null
        setupComplete = false
    }
}
