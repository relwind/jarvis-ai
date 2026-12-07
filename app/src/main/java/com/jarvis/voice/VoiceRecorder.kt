package com.jarvis.voice

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Enregistre la voix en WAV 16 kHz mono.
 * Si un écouteur Bluetooth est connecté, son micro est utilisé (liaison SCO).
 * start() peut attendre jusqu'à 2,5 s : à appeler hors du thread d'interface.
 */
class VoiceRecorder(context: Context) {

    companion object {
        const val SAMPLE_RATE = 16000
        const val MAX_SECONDS = 180
        private const val MIN_BYTES = SAMPLE_RATE * 2 / 2 // 0,5 s
    }

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val pcm = ByteArrayOutputStream()

    @Volatile private var recording = false
    private var record: AudioRecord? = null
    private var thread: Thread? = null
    private var scoActive = false
    private var previousMode = AudioManager.MODE_NORMAL

    /** Appelé (depuis un thread d'arrière-plan) quand la durée maximale est atteinte. */
    @Volatile var onMaxReached: (() -> Unit)? = null

    /** Mains libres : arrêt automatique quand l'utilisateur se tait (rappels depuis un thread d'arrière-plan). */
    @Volatile var autoStop = false
    @Volatile var onSilence: (() -> Unit)? = null
    @Volatile var onNoSpeech: (() -> Unit)? = null

    /** Retourne null si tout va bien, sinon un message d'erreur lisible. */
    fun start(): String? {
        if (recording) return null
        pcm.reset()
        val scoConnected = connectBluetoothMic()
        val source = if (scoConnected) MediaRecorder.AudioSource.VOICE_COMMUNICATION else MediaRecorder.AudioSource.MIC
        val minBuffer = AudioRecord.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuffer <= 0) {
            releaseAudioRoute()
            return "Ce téléphone ne permet pas d'enregistrer la voix."
        }
        val audioRecord = try {
            AudioRecord(
                source, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, minBuffer * 2
            )
        } catch (_: Exception) {
            releaseAudioRoute()
            return "Impossible d'ouvrir le micro. Vérifie l'autorisation du micro."
        }
        if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
            audioRecord.release()
            releaseAudioRoute()
            return "Le micro n'est pas disponible (une autre application l'utilise peut-être)."
        }
        try {
            audioRecord.startRecording()
        } catch (_: Exception) {
            audioRecord.release()
            releaseAudioRoute()
            return "Le micro n'a pas pu démarrer."
        }
        record = audioRecord
        recording = true
        val maxBytes = SAMPLE_RATE * 2 * MAX_SECONDS
        val auto = autoStop
        thread = Thread {
            val chunk = ByteArray(4096)
            var event = 0 // 1 = durée max, 2 = silence après la parole, 3 = personne n'a parlé
            var samples = 0L
            var floorSum = 0.0
            var floorCount = 0
            var threshold = 600.0
            var loudRun = 0
            var speechStarted = false
            var lastLoud = 0L
            while (recording) {
                val read = audioRecord.read(chunk, 0, chunk.size)
                if (read > 0) {
                    synchronized(pcm) { pcm.write(chunk, 0, read) }
                    samples += read / 2
                    if (pcm.size() >= maxBytes) {
                        event = 1
                        break
                    }
                    if (auto) {
                        val loudness = level(chunk, read)
                        if (samples < SAMPLE_RATE * 4 / 10) {
                            // Les 0,4 premières secondes servent à mesurer le bruit ambiant.
                            floorSum += loudness
                            floorCount++
                            val floor = (floorSum / floorCount).coerceAtMost(1500.0)
                            threshold = maxOf(floor * 2.5, 500.0)
                        } else if (loudness > threshold) {
                            loudRun++
                            if (loudRun >= 2) speechStarted = true
                            lastLoud = samples
                        } else {
                            loudRun = 0
                        }
                        if (speechStarted && samples - lastLoud > SAMPLE_RATE * 14 / 10) {
                            event = 2
                            break
                        }
                        if (!speechStarted && samples > SAMPLE_RATE * 10) {
                            event = 3
                            break
                        }
                    }
                } else if (read < 0) {
                    break
                }
            }
            when (event) {
                1 -> onMaxReached?.invoke()
                2 -> onSilence?.invoke()
                3 -> onNoSpeech?.invoke()
            }
        }.also { it.start() }
        return null
    }

    /** Niveau sonore moyen (RMS) d'un bloc de 16 bits. */
    private fun level(buffer: ByteArray, length: Int): Double {
        var sum = 0.0
        var count = 0
        var i = 0
        while (i + 1 < length) {
            val sample = (buffer[i].toInt() and 0xFF) or (buffer[i + 1].toInt() shl 8)
            sum += sample.toDouble() * sample
            count++
            i += 2
        }
        return if (count == 0) 0.0 else Math.sqrt(sum / count)
    }

    /** Arrête l'enregistrement et renvoie le WAV, ou null si c'est trop court. */
    fun stop(): ByteArray? {
        val data = finish()
        return if (data.size >= MIN_BYTES) wav(data) else null
    }

    fun cancel() {
        finish()
    }

    private fun finish(): ByteArray {
        recording = false
        try { thread?.join(800) } catch (_: InterruptedException) { }
        thread = null
        record?.let {
            try { it.stop() } catch (_: Exception) { }
            it.release()
        }
        record = null
        releaseAudioRoute()
        return synchronized(pcm) { pcm.toByteArray() }
    }

    // ---------- Écouteur Bluetooth ----------

    /** Tente de router le micro vers l'écouteur Bluetooth. Renvoie true si c'est réussi. */
    @Suppress("DEPRECATION")
    private fun connectBluetoothMic(): Boolean {
        if (!audioManager.isBluetoothScoAvailableOffCall) return false
        val latch = CountDownLatch(1)
        var connected = false
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (isInitialStickyBroadcast) return
                when (intent?.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, -1)) {
                    AudioManager.SCO_AUDIO_STATE_CONNECTED -> {
                        connected = true
                        latch.countDown()
                    }
                    AudioManager.SCO_AUDIO_STATE_ERROR -> latch.countDown()
                    else -> Unit
                }
            }
        }
        return try {
            appContext.registerReceiver(receiver, IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED))
            previousMode = audioManager.mode
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            audioManager.startBluetoothSco()
            scoActive = true
            latch.await(2500, TimeUnit.MILLISECONDS)
            if (connected) {
                audioManager.isBluetoothScoOn = true
                true
            } else {
                releaseAudioRoute()
                false
            }
        } catch (_: Exception) {
            releaseAudioRoute()
            false
        } finally {
            try { appContext.unregisterReceiver(receiver) } catch (_: Exception) { }
        }
    }

    /** Rend le son normal (stéréo) pour que la réponse soit lue proprement dans l'écouteur. */
    @Suppress("DEPRECATION")
    private fun releaseAudioRoute() {
        if (!scoActive) return
        try {
            audioManager.isBluetoothScoOn = false
            audioManager.stopBluetoothSco()
            audioManager.mode = previousMode
        } catch (_: Exception) { }
        scoActive = false
    }

    // ---------- WAV ----------

    private fun wav(pcmData: ByteArray): ByteArray {
        val total = pcmData.size + 36
        val out = ByteArrayOutputStream(pcmData.size + 44)
        fun int(value: Int) {
            out.write(value and 0xFF)
            out.write((value shr 8) and 0xFF)
            out.write((value shr 16) and 0xFF)
            out.write((value shr 24) and 0xFF)
        }
        fun short(value: Int) {
            out.write(value and 0xFF)
            out.write((value shr 8) and 0xFF)
        }
        out.write("RIFF".toByteArray(Charsets.US_ASCII))
        int(total)
        out.write("WAVE".toByteArray(Charsets.US_ASCII))
        out.write("fmt ".toByteArray(Charsets.US_ASCII))
        int(16)
        short(1)                 // PCM
        short(1)                 // mono
        int(SAMPLE_RATE)
        int(SAMPLE_RATE * 2)     // octets par seconde
        short(2)                 // alignement
        short(16)                // bits par échantillon
        out.write("data".toByteArray(Charsets.US_ASCII))
        int(pcmData.size)
        out.write(pcmData)
        return out.toByteArray()
    }
}
