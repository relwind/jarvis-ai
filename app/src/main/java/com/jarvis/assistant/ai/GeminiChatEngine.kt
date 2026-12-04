package com.jarvis.assistant.ai

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.ExecutorService

/**
 * Client texte Gemini Developer API.
 *
 * La clé est fournie par l'application au runtime : aucune clé secrète n'est
 * incluse dans le dépôt ou dans le code source.
 *
 * Pour une publication publique, remplacer la clé cliente par un proxy serveur
 * authentifié : une clé embarquée dans une application Android peut être extraite.
 */
class GeminiChatEngine(
    private val apiKeyProvider: () -> String?,
    private val model: String = "gemini-2.5-flash-lite",
    private val executor: ExecutorService = Executors.newSingleThreadExecutor()
) : ChatEngine {
    override val id: String = "gemini:$model"

    override val isAvailable: Boolean
        get() = !apiKeyProvider().isNullOrBlank()

    override fun generate(prompt: String, onComplete: (Result<String>) -> Unit) {
        executor.execute {
            val result = runCatching {
                val key = apiKeyProvider()?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?: throw IllegalStateException("Clé Gemini absente.")

                val endpoint = "https://generativelanguage.googleapis.com/v1beta/models/" +
                    model + ":generateContent"
                val connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 15000
                    readTimeout = 60000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    // L'authentification passe dans l'en-tête, jamais dans l'URL.
                    setRequestProperty("x-goog-api-key", key)
                }

                try {
                    val request = JSONObject()
                        .put("systemInstruction", JSONObject().put(
                            "parts", JSONArray().put(JSONObject().put(
                                "text", "Tu es JARVIS, un assistant personnel francophone. " +
                                    "Réponds clairement, naturellement et utilement en français. " +
                                    "Ne prétends jamais avoir effectué une action que tu n'as pas faite."
                            ))
                        ))
                        .put("contents", JSONArray().put(
                            JSONObject()
                                .put("role", "user")
                                .put("parts", JSONArray().put(JSONObject().put("text", prompt)))
                        ))
                        .put("generationConfig", JSONObject()
                            .put("temperature", 0.7)
                            .put("maxOutputTokens", 700))

                    OutputStreamWriter(connection.outputStream, StandardCharsets.UTF_8).use {
                        it.write(request.toString())
                    }

                    val status = connection.responseCode
                    val stream = if (status in 200..299) connection.inputStream else connection.errorStream
                    val response = BufferedReader(InputStreamReader(stream, StandardCharsets.UTF_8)).use {
                        it.readText()
                    }
                    if (status !in 200..299) {
                        val message = runCatching {
                            JSONObject(response).optJSONObject("error")?.optString("message")
                        }.getOrNull().orEmpty()
                        throw IllegalStateException("Gemini HTTP $status: " +
                            message.ifBlank { "requête refusée" })
                    }

                    val json = JSONObject(response)
                    val candidates = json.optJSONArray("candidates")
                        ?: throw IllegalStateException("Gemini n'a retourné aucune réponse.")
                    val parts = candidates.optJSONObject(0)
                        ?.optJSONObject("content")
                        ?.optJSONArray("parts")
                        ?: throw IllegalStateException("Réponse Gemini vide.")
                    val answer = buildString {
                        for (index in 0 until parts.length()) {
                            val part = parts.optJSONObject(index)
                            val text = part?.optString("text").orEmpty()
                            if (text.isNotBlank()) {
                                if (isNotEmpty()) append("\n")
                                append(text)
                            }
                        }
                    }.trim()
                    answer.takeIf { it.isNotEmpty() }
                        ?: throw IllegalStateException("Gemini a retourné un texte vide.")
                } finally {
                    connection.disconnect()
                }
            }
            onComplete(result)
        }
    }

    override fun close() {
        executor.shutdownNow()
    }
}
