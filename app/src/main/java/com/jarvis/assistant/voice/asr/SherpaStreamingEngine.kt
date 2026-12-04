package com.jarvis.assistant.voice.asr

import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import java.io.Closeable

/**
 * Sherpa-ONNX streaming adapter. It never opens the microphone:
 * audio frames must come from PcmAudioCapture.
 */
class SherpaStreamingEngine(
    config: OnlineRecognizerConfig,
    private val sampleRate: Int = 16_000,
) : Closeable {
    private val recognizer = OnlineRecognizer(assetManager = null, config = config)
    private var stream: OnlineStream = recognizer.createStream()
    private var closed = false

    @Synchronized
    fun acceptPcm16(frame: ShortArray): String {
        check(!closed) { "Sherpa engine is closed." }
        val samples = FloatArray(frame.size) { index -> frame[index] / 32768.0f }
        stream.acceptWaveform(samples, sampleRate)
        while (recognizer.isReady(stream)) recognizer.decode(stream)
        return recognizer.getResult(stream).text
    }

    @Synchronized
    fun finishUtterance(): String {
        check(!closed) { "Sherpa engine is closed." }
        stream.inputFinished()
        while (recognizer.isReady(stream)) recognizer.decode(stream)
        return recognizer.getResult(stream).text
    }

    @Synchronized
    fun resetUtterance() {
        check(!closed) { "Sherpa engine is closed." }
        stream.release()
        stream = recognizer.createStream()
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        stream.release()
        recognizer.release()
    }
}
