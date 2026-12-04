package com.jarvis.assistant.voice.asr

import java.io.Closeable
import java.io.File

/**
 * Offline Whisper.cpp wrapper. It receives audio captured by PcmAudioCapture;
 * it never requests microphone access itself.
 */
class WhisperCppNative(modelFile: File) : Closeable {
    companion object {
        init {
            System.loadLibrary("jarvis_whisper_jni")
        }
    }

    private external fun nativeInit(modelPath: String): Long
    private external fun nativeTranscribe(handle: Long, audio: FloatArray): String
    private external fun nativeFree(handle: Long)

    @Volatile private var handle: Long = 0L

    init {
        require(modelFile.isFile && modelFile.length() > 10L * 1024L * 1024L) {
            "Le modèle Whisper est absent ou incomplet."
        }
        handle = nativeInit(modelFile.absolutePath)
        check(handle != 0L) { "Whisper.cpp n'a pas pu charger le modèle." }
    }

    @Synchronized
    fun transcribe(samples: FloatArray): String {
        check(handle != 0L) { "Whisper.cpp est fermé." }
        require(samples.isNotEmpty()) { "Aucun audio à transcrire." }
        return nativeTranscribe(handle, samples).trim()
    }

    @Synchronized
    override fun close() {
        val current = handle
        handle = 0L
        if (current != 0L) nativeFree(current)
    }
}
