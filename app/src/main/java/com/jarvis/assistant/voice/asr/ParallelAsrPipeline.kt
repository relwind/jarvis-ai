package com.jarvis.assistant.voice.asr

import java.io.Closeable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/**
 * Owns one AudioRecord. Sherpa decodes every frame incrementally and is the primary
 * engine; Whisper only transcribes the complete utterance when Sherpa heard nothing.
 */
class ParallelAsrPipeline(
    private val sherpa: SherpaStreamingEngine,
    private val whisper: WhisperCppNative,
    private val onTranscript: (String) -> Unit,
    private val onNeedsRepeat: (String) -> Unit,
    private val onError: (String) -> Unit,
    private val sampleRate: Int = 16_000,
    private val speechRmsThreshold: Float = 0.006f,
    private val silenceMs: Int = 850,
) : Closeable {
    private val sherpaExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val whisperExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val callbackExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val samplesLock = Any()
    private val utterance = ArrayList<Float>(sampleRate * 8)
    private val capture = PcmAudioCapture(::onAudioFrame, onError = { error -> onError(error.message ?: error.javaClass.simpleName) }, sampleRate = sampleRate)

    @Volatile private var closed = false
    private val fatalErrorReported = AtomicBoolean(false)

    private fun reportFatalError(message: String) {
        if (closed || !fatalErrorReported.compareAndSet(false, true)) return
        // Stop taking microphone frames immediately; the service owns fallback/restart.
        runCatching { capture.stop() }
        onError(message)
    }
    private var speechStarted = false
    private var silenceSamples = 0

    fun start() {
        check(!closed) { "ASR pipeline is closed." }
        capture.start()
    }

    /** Pause capture while JARVIS speaks, preventing speaker echo from entering ASR. */
    fun pause() {
        if (!closed) capture.stop()
    }

    private fun onAudioFrame(frame: ShortArray) {
        if (closed || frame.isEmpty()) return

        // Sherpa receives every frame, in order, from its own single-thread queue.
        val sherpaFrame = frame.copyOf()
        try {
            sherpaExecutor.execute {
                if (closed || fatalErrorReported.get()) return@execute
                try {
                    sherpa.acceptPcm16(sherpaFrame)
                } catch (error: Throwable) {
                    reportFatalError("Sherpa-ONNX : ${error.message ?: error.javaClass.simpleName}")
                }
            }
        } catch (_: RejectedExecutionException) {
            // close() may race the final AudioRecord callback; that frame is discarded.
            if (!closed) reportFatalError("La file de traitement vocal est indisponible.")
            return
        }

        val rms = sqrt(frame.sumOf { sample ->
            val normalized = sample / 32768.0
            normalized * normalized
        } / frame.size).toFloat()

        var completed: FloatArray? = null
        synchronized(samplesLock) {
            if (rms >= speechRmsThreshold) {
                speechStarted = true
                silenceSamples = 0
            } else if (speechStarted) {
                silenceSamples += frame.size
            }

            if (speechStarted) {
                // Keep the complete 100 ms frame. Sherpa receives this same frame
                // above, so Whisper must not lose the boundary frame at the limit.
                for (sample in frame) utterance.add(sample / 32768.0f)
                if (utterance.size >= sampleRate * 45) {
                    completed = utterance.toFloatArray()
                    utterance.clear()
                    speechStarted = false
                    silenceSamples = 0
                }
            }

            // Accept short spoken commands (for example "oui", "non" or "dors").
            // Keep a small minimum to reject taps and isolated microphone noise.
            val minimumSpeechSamples = sampleRate / 4
            if (completed == null && speechStarted &&
                silenceSamples >= sampleRate * silenceMs / 1000 &&
                utterance.size >= minimumSpeechSamples
            ) {
                completed = utterance.toFloatArray()
                utterance.clear()
                speechStarted = false
                silenceSamples = 0
            }
        }

        completed?.let { finalizeUtterance(it) }
    }

    private fun finalizeUtterance(audio: FloatArray) {
        if (audio.isEmpty() || closed) return
        // Stop capture while both engines finish this utterance; this prevents
        // the next phrase from being mixed into a pending Whisper transcription.
        capture.stop()

        // The Sherpa finish task is queued after all frames already submitted.
        val sherpaResult = CompletableFuture.supplyAsync({
            val text = sherpa.finishUtterance()
            sherpa.resetUtterance()
            text
        }, sherpaExecutor)

        // Sherpa est le moteur principal. Whisper n'est sollicité que si Sherpa
        // n'a rien reconnu : la réponse arrive plus vite et le processeur travaille
        // moitié moins, au lieu d'exiger que les deux moteurs entendent les mêmes mots.
        sherpaResult.thenComposeAsync({ sherpaText: String? ->
            if (!sherpaText.isNullOrBlank() || closed || fatalErrorReported.get()) {
                CompletableFuture.completedFuture(TranscriptFusion.select(sherpaText.orEmpty(), null))
            } else {
                CompletableFuture.supplyAsync({
                    // Une erreur Whisper (phrase trop longue…) ne doit pas couper Sherpa :
                    // on demande simplement de répéter.
                    TranscriptFusion.select("", runCatching { whisper.transcribe(audio) }.getOrNull())
                }, whisperExecutor)
            }
        }, callbackExecutor).thenAcceptAsync({ fused: TranscriptFusion.Result ->
            if (closed || fatalErrorReported.get()) return@thenAcceptAsync
            val text = fused.text
            if (fused.needsRepeat || text.isNullOrBlank()) {
                onNeedsRepeat(fused.reason)
                if (!closed && !fatalErrorReported.get()) start()
            } else {
                onTranscript(text)
            }
        }, callbackExecutor).exceptionally { error ->
            reportFatalError("Reconnaissance vocale : ${error.cause?.message ?: error.message ?: "erreur inconnue"}")
            null
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        // Stop microphone callbacks first. Native inference may still be running
        // on either engine's executor, so never free a native handle from here.
        runCatching { capture.close() }

        // Queue native destruction behind any already-submitted inference/finalize
        // tasks. This avoids closing Sherpa/Whisper while JNI is still using them.
        try {
            sherpaExecutor.execute { runCatching { sherpa.close() } }
        } catch (_: RejectedExecutionException) {
            // Executor already terminated; there can be no queued Sherpa work left.
            runCatching { sherpa.close() }
        }
        try {
            whisperExecutor.execute { runCatching { whisper.close() } }
        } catch (_: RejectedExecutionException) {
            runCatching { whisper.close() }
        }

        sherpaExecutor.shutdown()
        whisperExecutor.shutdown()
        callbackExecutor.shutdown()
    }
}
