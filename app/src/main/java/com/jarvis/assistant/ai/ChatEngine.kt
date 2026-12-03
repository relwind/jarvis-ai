package com.jarvis.assistant.ai

/**
 * Common contract for local and optional connected AI engines.
 *
 * Implementations must report failures instead of silently switching providers.
 * The caller is responsible for showing the user which engine is active.
 */
interface ChatEngine {
    val id: String
    val isAvailable: Boolean

    fun generate(
        prompt: String,
        onComplete: (Result<String>) -> Unit
    )

    fun close()
}

/** The user-selected privacy and connectivity mode. */
enum class AiMode {
    LOCAL_ONLY,
    CONNECTED,
    AUTO_WITH_PERMISSION
}
