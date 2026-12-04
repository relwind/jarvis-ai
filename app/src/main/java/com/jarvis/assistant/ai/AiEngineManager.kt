package com.jarvis.assistant.ai

/**
 * Choisit le moteur connecté en priorité et utilise le moteur local en secours.
 * Le basculement n'est fait qu'après un échec réel du moteur connecté.
 */
class AiEngineManager(
    private val localEngine: ChatEngine,
    private val connectedEngine: ChatEngine? = null
) {
    fun engineFor(mode: AiMode): Result<ChatEngine> {
        return when (mode) {
            AiMode.LOCAL_ONLY -> available(localEngine, "Le moteur local n'est pas disponible.")
            AiMode.CONNECTED -> {
                val engine = connectedEngine
                if (engine == null) Result.failure(IllegalStateException("Aucun moteur connecté n'est configuré."))
                else available(engine, "Le moteur connecté n'est pas configuré.")
            }
            AiMode.AUTO_WITH_FALLBACK -> {
                val online = connectedEngine
                if (online != null && online.isAvailable) Result.success(online)
                else available(localEngine, "Aucun cerveau disponible. Configure Internet ou installe le modèle local.")
            }
        }
    }

    /**
     * Internet d'abord. Si la requête distante échoue, réessaie localement.
     * Le résultat local n'est jamais présenté comme une réponse distante.
     */
    fun generateAutomatically(prompt: String, onComplete: (Result<String>) -> Unit) {
        val online = connectedEngine
        if (online == null || !online.isAvailable) {
            if (localEngine.isAvailable) localEngine.generate(prompt, onComplete)
            else onComplete(Result.failure(IllegalStateException(
                "Le cerveau en ligne n'est pas configuré et le cerveau local n'est pas encore prêt."
            )))
            return
        }

        online.generate(prompt) { onlineResult ->
            if (onlineResult.isSuccess) {
                onComplete(onlineResult)
            } else if (localEngine.isAvailable) {
                localEngine.generate(prompt, onComplete)
            } else {
                onComplete(Result.failure(onlineResult.exceptionOrNull()
                    ?: IllegalStateException("Le cerveau en ligne a échoué.")))
            }
        }
    }

    private fun available(engine: ChatEngine, message: String): Result<ChatEngine> =
        if (engine.isAvailable) Result.success(engine)
        else Result.failure(IllegalStateException(message))
}

enum class AiMode {
    LOCAL_ONLY,
    CONNECTED,
    AUTO_WITH_FALLBACK
}
