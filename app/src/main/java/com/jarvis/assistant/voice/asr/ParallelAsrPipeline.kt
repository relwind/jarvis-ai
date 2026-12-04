package com.jarvis.assistant.voice.asr

import java.io.Closeable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.sqrt

/**
 * Owns one AudioRecord and fans the exact same PCM16 frames to both ASR engines.
 * Sherpa runs incrementally; Whisper receives the complete utterance after silence.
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
        sherpaExecutor.execute {
            try {
                sherpa.acceptPcm16(sherpaFrame)
            } catch (error: Throwable) {
                onError("Sherpa-ONNX : ${error.message ?: error.javaClass.simpleName}")
            }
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
                if (utterance.size + frame.size > sampleRate * 45) {
                    completed = utterance.toFloatArray()
                    utterance.clear()
                    speechStarted = false
                    silenceSamples = 0
                } else {
                    for (sample in frame) utterance.add(sample / 32768.0f)
                }
            }

            val minimumSpeechSamples = sampleRate / 2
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

        // Whisper performs its full-utterance decode at the same time.
        val whisperResult = CompletableFuture.supplyAsync({
            whisper.transcribe(audio)
        }, whisperExecutor)

        sherpaResult.thenCombineAsync(whisperResult, { s, w ->
            val fused = TranscriptFusion.combine(s, w)
            if (fused.needsRepeat || fused.text.isNullOrBlank()) {
                onNeedsRepeat(fused.reason)
                if (!closed) start()
            } else {
                onTranscript(fused.text)
            }
        }, callbackExecutor).exceptionally { error ->
            onError("Reconnaissance vocale : ${error.cause?.message ?: error.message ?: "erreur inconnue"}")
            if (!closed) runCatching { start() }
            null
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        capture.close()
        sherpaExecutor.shutdown()
        whisperExecutor.shutdown()
        callbackExecutor.shutdown()
        runCatching { sherpa.close() }
        runCatching { whisper.close() }
    }
}
