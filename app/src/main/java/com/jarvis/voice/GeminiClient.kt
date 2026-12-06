package com.jarvis.voice

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** Client minimal de l'API Gemini (REST). À appeler depuis un thread d'arrière-plan. */
object GeminiClient {
    private const val BASE = "https://generativelanguage.googleapis.com/v1beta"
    const val FALLBACK_MODEL = "gemini-flash-latest"

    private const val SYSTEM_PROMPT =
        "Tu es JARVIS, un assistant vocal personnel qui parle français. " +
        "Tes réponses sont lues à voix haute dans une oreillette : sois clair, chaleureux et concis. " +
        "N'utilise jamais de Markdown, de listes à puces, de tableaux ni d'émojis. " +
        "Écris les formules en toutes lettres, par exemple « x au carré plus deux x ». " +
        "Pour un exercice, explique étape par étape avec des phrases courtes, puis donne le résultat final. " +
        "Si une information manque ou est ambiguë, pose une seule question courte."

    /** Choisit automatiquement le modèle « flash » stable le plus récent disponible pour cette clé. */
    fun pickModel(apiKey: String): String {
        val models = JSONObject(request("GET", "$BASE/models?pageSize=200", apiKey, null))
            .optJSONArray("models") ?: return FALLBACK_MODEL
        val excluded = listOf("lite", "image", "tts", "audio", "live", "exp", "thinking", "robotics", "computer", "embedding", "vision")
        var best: String? = null
        var bestScore = -1.0
        for (i in 0 until models.length()) {
            val item = models.optJSONObject(i) ?: continue
            val name = item.optString("name").removePrefix("models/")
            val lower = name.lowercase()
            if (!lower.startsWith("gemini-") || !lower.contains("flash")) continue
            if (excluded.any { lower.contains(it) }) continue
            val methods = item.optJSONArray("supportedGenerationMethods") ?: continue
            var canGenerate = false
            for (j in 0 until methods.length()) {
                if (methods.optString(j) == "generateContent") canGenerate = true
            }
            if (!canGenerate) continue
            val version = Regex("""gemini-(\d+(?:\.\d+)?)""").find(lower)?.groupValues?.get(1)?.toDoubleOrNull() ?: continue
            val score = version + (if (lower.contains("preview")) 0.0 else 0.01)
            if (score > bestScore) {
                bestScore = score
                best = name
            }
        }
        return best ?: FALLBACK_MODEL
    }

    /** history : paires (rôle, texte) avec rôle = "user" ou "model". */
    fun generate(apiKey: String, model: String, history: List<Pair<String, String>>): String {
        val contents = JSONArray()
        history.forEach { (role, text) ->
            contents.put(
                JSONObject()
                    .put("role", role)
                    .put("parts", JSONArray().put(JSONObject().put("text", text)))
            )
        }
        val payload = JSONObject()
            .put(
                "systemInstruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", SYSTEM_PROMPT)))
            )
            .put("contents", contents)
            .put("generationConfig", JSONObject().put("maxOutputTokens", 2048))
        val response = JSONObject(request("POST", "$BASE/models/$model:generateContent", apiKey, payload.toString()))

        val candidate = response.optJSONArray("candidates")?.optJSONObject(0)
        val parts = candidate?.optJSONObject("content")?.optJSONArray("parts")
        val text = StringBuilder()
        if (parts != null) {
            for (i in 0 until parts.length()) text.append(parts.optJSONObject(i)?.optString("text").orEmpty())
        }
        if (text.isNotBlank()) return text.toString().trim()

        val blocked = response.optJSONObject("promptFeedback")?.optString("blockReason").orEmpty()
        if (blocked.isNotEmpty()) throw IOException("Demande refusée par Gemini ($blocked).")
        val finish = candidate?.optString("finishReason").orEmpty()
        throw IOException("Gemini n'a pas renvoyé de texte" + if (finish.isNotEmpty()) " ($finish)." else ".")
    }

    private fun request(method: String, url: String, apiKey: String, body: String?): String {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = method
            connection.connectTimeout = 15000
            connection.readTimeout = 60000
            connection.setRequestProperty("x-goog-api-key", apiKey)
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                val message = try {
                    JSONObject(text).optJSONObject("error")?.optString("message").orEmpty()
                } catch (_: Exception) {
                    ""
                }
                throw IOException(
                    when (code) {
                        400, 403 -> "Clé Gemini refusée ou requête invalide (HTTP $code). $message"
                        429 -> "Trop de demandes envoyées à Gemini (HTTP 429). Réessaie dans un instant."
                        else -> "Erreur Gemini HTTP $code. $message"
                    }.trim()
                )
            }
            return text
        } finally {
            connection.disconnect()
        }
    }
}
