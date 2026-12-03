package com.jarvis.assistant.ai

/**
 * Keeps engine selection explicit. No network fallback is performed here.
 * A future orchestrator may request permission before changing modes.
 */
class AiEngineManager(
    private val localEngine: ChatEngine,
    private val connectedEngine: ChatEngine? = null
) {
    fun engineFor(mode: AiMode): Result<ChatEngine> {
        return when (mode) {
            AiMode.LOCAL_ONLY -> {
                if (localEngine.isAvailable) Result.success(localEngine)
                else Result.failure(IllegalStateException("Le moteur local n'est pas disponible."))
            }

            AiMode.CONNECTED -> {
                val engine = connectedEngine
                if (engine != null && engine.isAvailable) Result.success(engine)
                else Result.failure(IllegalStateException("Aucun moteur connecté n'est configuré."))
            }

            AiMode.AUTO_WITH_PERMISSION -> Result.failure(
                IllegalStateException("Le choix automatique sera activé après l'ajout du système de consentement.")
            )
        }
    }
}
