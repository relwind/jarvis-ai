package com.jarvis.assistant

import java.io.File
import java.io.FileInputStream

/**
 * Moteur llama.cpp local. Le modèle GGUF reste dans le stockage privé de JARVIS.
 * Les appels de chargement et de génération doivent être faits hors du thread UI.
 */
object LocalLlamaNative {
    private val loadError: String?

    init {
        loadError = try {
            System.loadLibrary("jarvis_llama_jni")
            null
        } catch (error: Throwable) {
            error.message ?: "Bibliothèque native indisponible"
        }
    }

    @JvmStatic external fun nativeVersion(): String
    @JvmStatic private external fun nativeLoadModel(path: String): String?
    @JvmStatic private external fun nativeGenerate(prompt: String, maxTokens: Int): String
    @JvmStatic private external fun nativeIsModelLoaded(): Boolean

    @Synchronized
    fun loadModel(file: File): Result<Unit> {
        if (loadError != null) return Result.failure(IllegalStateException(loadError))
        if (!file.isFile || file.length() < 10L * 1024L * 1024L) {
            return Result.failure(IllegalArgumentException("Le fichier GGUF est absent ou trop petit (minimum 10 Mo)."))
        }
        // Vérifie l'en-tête avant d'appeler le moteur natif.
        val header = ByteArray(4)
        val headerRead = try {
            FileInputStream(file).use { it.read(header) }
        } catch (error: Exception) {
            return Result.failure(IllegalStateException("Impossible de lire le fichier du modèle : ${error.message}", error))
        }
        if (headerRead != 4 || header.toString(Charsets.US_ASCII) != "GGUF") {
            return Result.failure(IllegalArgumentException("Fichier invalide : l'en-tête GGUF est absent. Sélectionne un vrai modèle .gguf complet, pas une archive ZIP ou un fichier incomplet."))
        }
        return try {
            val error = nativeLoadModel(file.absolutePath)
            if (error == null && nativeIsModelLoaded()) Result.success(Unit)
            else Result.failure(IllegalStateException(error ?: "Le modèle n'a pas été chargé."))
        } catch (error: Throwable) {
            Result.failure(error)
        }
    }

    /** Charge le modèle seulement s'il ne l'est pas déjà (test et chargement sous le même verrou). */
    @Synchronized
    fun ensureLoaded(file: File): Result<Unit> =
        if (isModelLoaded()) Result.success(Unit) else loadModel(file)

    @Synchronized
    fun generate(prompt: String, maxTokens: Int = 220): String {
        check(loadError == null) { loadError ?: "Moteur natif indisponible" }
        check(nativeIsModelLoaded()) { "Aucun modèle GGUF n'est installé." }
        return nativeGenerate(prompt, maxTokens).trim()
    }

    fun isModelLoaded(): Boolean = loadError == null && runCatching { nativeIsModelLoaded() }.getOrDefault(false)

    fun status(): String {
        if (loadError != null) return "Indisponible : $loadError"
        return try {
            val version = nativeVersion()
            if (isModelLoaded()) "Modèle GGUF chargé — llama.cpp $version"
            else "Moteur llama.cpp $version prêt — aucun modèle GGUF installé."
        } catch (error: Throwable) {
            "Erreur d'initialisation : ${error.message ?: error.javaClass.simpleName}"
        }
    }
}
