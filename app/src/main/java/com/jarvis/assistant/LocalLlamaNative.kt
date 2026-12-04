package com.jarvis.assistant

/**
 * Pont minimal vers llama.cpp.
 *
 * Cette première étape vérifie que la bibliothèque native est bien chargée.
 * Le chargement du modèle GGUF et la génération seront ajoutés après validation
 * de la compilation sur Android.
 */
object LocalLlamaNative {
    private val loadError: String?

    init {
        loadError = try {
            System.loadLibrary("jarvis_llama_jni")
            null
        } catch (error: UnsatisfiedLinkError) {
            error.message ?: "Bibliothèque native indisponible"
        } catch (error: Exception) {
            error.message ?: error.javaClass.simpleName
        }
    }

    @JvmStatic
    external fun nativeVersion(): String

    fun status(): String {
        if (loadError != null) return "Indisponible : $loadError"
        return try {
            "Bibliothèque llama.cpp chargée (${nativeVersion()}) — modèle local non installé et génération non activée."
        } catch (error: Throwable) {
            "Erreur d'initialisation : ${error.message ?: error.javaClass.simpleName}"
        }
    }
}
