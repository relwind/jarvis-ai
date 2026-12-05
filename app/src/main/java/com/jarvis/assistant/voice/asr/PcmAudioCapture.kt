package com.jarvis.assistant.voice.asr

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The single microphone owner for parallel ASR.
 * Every consumer receives a copy of the same mono 16 kHz PCM16 frame.
 */
class PcmAudioCapture(
    private val onFrame: (ShortArray) -> Unit,
    private val onError: (Throwable) -> Unit = {},
    private val sampleRate: Int = 16_000,
) : Closeable {
    private val running = AtomicBoolean(false)
    @Volatile private var recorder: AudioRecord? = null
    @Volatile private var worker: Thread? = null
    // Each capture thread owns a generation so a fast restart cannot revive an old reader.
    @Volatile private var generation: Long = 0L

    @Synchronized
    fun start() {
        check(running.compareAndSet(false, true)) { "Microphone capture is already running." }
        val minBytes = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBytes <= 0) {
            running.set(false)
            throw IllegalStateException("Unsupported microphone format (16 kHz mono PCM16).")
        }

        val audioRecord = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            maxOf(minBytes * 2, sampleRate / 2),
        )
        if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
            running.set(false)
            audioRecord.release()
            throw IllegalStateException("Android could not initialize the microphone.")
        }

        val sessionGeneration = ++generation
        recorder = audioRecord
        try {
            audioRecord.startRecording()
        } catch (error: Throwable) {
            running.set(false)
            recorder = null
            audioRecord.release()
            throw error
        }

        val captureThread = Thread({
            val buffer = ShortArray(1_600) // 100 ms at 16 kHz
            try {
                while (running.get() && generation == sessionGeneration) {
                    val count = audioRecord.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)
                    if (count > 0 && running.get() && generation == sessionGeneration) {
                        onFrame(buffer.copyOf(count))
                    } else if (count < 0 && running.get() && generation == sessionGeneration) {
                        throw IllegalStateException("Microphone read failed: $count")
                    }
                }
            } catch (error: Throwable) {
                var reportError = false
                synchronized(this@PcmAudioCapture) {
                    if (running.get() && generation == sessionGeneration) {
                        running.set(false)
                        reportError = true
                    }
                    // Release only if this reader still owns the recorder. If stop()
                    // already detached it, stop() is responsible for releasing it.
                    if (recorder === audioRecord) {
                        recorder = null
                        runCatching { audioRecord.release() }
                    }
                    if (worker === Thread.currentThread()) worker = null
                }
                if (reportError) onError(error)
            }
        }, "Jarvis-PcmCapture").apply {
            priority = Thread.MAX_PRIORITY
        }
        // Publish the thread before starting it so even a very fast failure can
        // clear the correct worker reference.
        worker = captureThread
        try {
            captureThread.start()
        } catch (error: Throwable) {
            running.set(false)
            if (recorder === audioRecord) recorder = null
            if (worker === captureThread) worker = null
            runCatching { audioRecord.stop() }
            runCatching { audioRecord.release() }
            throw error
        }
    }

    @Synchronized
    fun stop() {
        // Invalidate the current reader before releasing AudioRecord.
        generation++
        running.set(false)
        val activeRecorder = recorder
        recorder = null
        try {
            if (activeRecorder?.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                activeRecorder.stop()
            }
        } catch (_: IllegalStateException) {
        }
        val activeWorker = worker
        worker = null
        if (activeWorker != null && activeWorker !== Thread.currentThread()) {
            try { activeWorker.join(1_000) } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        activeRecorder?.release()
    }

    override fun close() = stop()
}
