package com.jarvis.assistant.ai

import com.jarvis.assistant.skills.JarvisSkillRegistry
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
    private val model: String = "gemini-3.5-flash-lite",
    private val executor: ExecutorService = Executors.newSingleThreadExecutor()
) : ChatEngine {
    override val id: String = "gemini:$model"

    override val isAvailable: Boolean
        get() = !apiKeyProvider().isNullOrBlank()

    // Mémoire de conversation temporaire : conservée en RAM, jamais envoyée à Supabase.
    // L'executor étant séquentiel, cette liste n'est modifiée que par un seul thread.
    private val conversation = ArrayList<Pair<String, String>>()
    private val maxRememberedTurns = 8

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
                    val isConnectionTest = prompt.contains("JARVIS_OK", ignoreCase = true)
                    val activeSkills = JarvisSkillRegistry.selectFor(prompt)
                    val skillInstructions = activeSkills.joinToString("\n\n") { it.instruction }
                    val isHomeworkRequest = activeSkills.any { it.id == "homework_solver" }
                    val systemPrompt =
                        "Tu es JARVIS, un assistant personnel francophone. " +
                            "Réponds clairement, naturellement et utilement en français. " +
                            "Adapte la longueur de ta réponse à la demande. " +
                            "Ne prétends jamais avoir effectué une action que tu n'as pas faite. " +
                            "Tu n'as pas accès au Web ni aux fonctions du téléphone sauf si une fonction " +
                            "réelle te les fournit. Si une information te manque, dis-le clairement.\n\n" +
                            "COMPÉTENCES ACTIVÉES :\n" + skillInstructions

                    val searchContext = if (isConnectionTest) null else
                        com.jarvis.assistant.skills.IntelligentSearchSkill.searchIfRequested(prompt)
                    val userPrompt = if (searchContext == null) prompt else {
                        prompt + "\n\nRÉSULTATS DE RECHERCHE WEB (titres et extraits, pas vérification intégrale des pages) :\n" +
                            searchContext + "\nCompare les sources, cite les liens fournis et signale clairement les limites. " +
                            "Ne prétends pas avoir lu les pages complètes."
                    }
                    val contents = JSONArray()
                    if (!isConnectionTest) {
                        conversation.forEach { (role, text) ->
                            contents.put(
                                JSONObject()
                                    .put("role", role)
                                    .put("parts", JSONArray().put(JSONObject().put("text", text)))
                            )
                        }
                    }
                    contents.put(
                        JSONObject()
                            .put("role", "user")
                            .put("parts", JSONArray().put(JSONObject().put("text", userPrompt)))
                    )

                    val request = JSONObject()
                        .put("systemInstruction", JSONObject().put(
                            "parts", JSONArray().put(JSONObject().put("text", systemPrompt))
                        ))
                        .put("contents", contents)
                        .put("generationConfig", JSONObject()
                            .put("temperature", 0.7)
                            // Les corrections complètes de devoirs demandent plus de place.
                            .put("maxOutputTokens", if (isHomeworkRequest) 2400 else 900))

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
                    val finalAnswer = answer.takeIf { it.isNotEmpty() }
                        ?: throw IllegalStateException("Gemini a retourné un texte vide.")

                    if (!isConnectionTest) {
                        conversation.add("user" to prompt)
                        conversation.add("model" to finalAnswer)
                        while (conversation.size > maxRememberedTurns * 2) {
                            conversation.removeAt(0)
                        }
                    }
                    finalAnswer
                } finally {
                    connection.disconnect()
                }
            }
            onComplete(result)
        }
    }

    override fun close() {
        conversation.clear()
        executor.shutdownNow()
    }
}
