package com.jarvis.assistant.wake

/**
 * Contract for an on-device wake-word detector.
 *
 * The implementation must process microphone audio locally and must not
 * upload audio or transcripts. A concrete implementation will be added
 * after the Android keyword-spotting model and device performance are tested.
 */
interface WakeWordDetector {
    /**
     * Starts detection.
     *
     * @param onWakeWordDetected called when the configured wake phrase is detected.
     */
    fun start(onWakeWordDetected: () -> Unit)

    /** Stops audio processing and releases microphone resources. */
    fun stop()

    /** Releases model and native resources permanently. */
    fun close()
}
