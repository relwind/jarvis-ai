package com.jarvis.voice

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException

/** Erreur Gemini avec un message déjà lisible par l'utilisateur. */
class GeminiException(message: String, val retryable: Boolean, val code: Int = 0) : IOException(message)

class GeminiReply(val text: String, val model: String)

/** Client minimal de l'API Gemini (REST). À appeler depuis un thread d'arrière-plan. */
object GeminiClient {
    private const val BASE = "https://generativelanguage.googleapis.com/v1beta"
    private const val FALLBACK_MODEL = "gemini-flash-latest"

    private const val SYSTEM_PROMPT =
        "Tu es JARVIS, un assistant vocal personnel qui parle français. " +
        "Tes réponses sont lues à voix haute dans une oreillette : sois clair, chaleureux et concis. " +
        "N'utilise jamais de Markdown, de listes à puces, de tableaux ni d'émojis. " +
        "Écris les formules en toutes lettres, par exemple « x au carré plus deux x ». " +
        "Pour un exercice, explique étape par étape avec des phrases courtes, puis donne le résultat final. " +
        "Si une information manque ou est ambiguë, pose une seule question courte."

    private const val AUDIO_PROMPT =
        "Voici un enregistrement vocal de l'utilisateur, en français (parfois avec des termes de maths ou de sciences, " +
        "des nombres et des formules dictés à voix haute). Réponds exactement dans ce format, sans rien avant : " +
        "une première ligne « TRANSCRIPTION : » suivie de ce que dit l'utilisateur, fidèlement, avec ponctuation, chiffres et " +
        "symboles corrects ; puis une ligne « REPONSE : » suivie de ta réponse. " +
        "Dans la réponse, commence par « J'ai compris : » et une courte reformulation de la demande, " +
        "puis traite-la. Si c'est un exercice, résous-le étape par étape et termine par le résultat final. " +
        "Si l'enregistrement est vide ou inaudible, écris « TRANSCRIPTION : (inaudible) » puis " +
        "« REPONSE : Je n'ai pas bien entendu, peux-tu répéter ? »."

    /**
     * Liste ordonnée des modèles à essayer : les « flash » les plus récents d'abord,
     * puis les versions « lite » en secours.
     */
    fun rankedModels(apiKey: String): List<String> {
        val models = JSONObject(request("GET", "$BASE/models?pageSize=200", apiKey, null))
            .optJSONArray("models") ?: return listOf(FALLBACK_MODEL)
        val excluded = listOf("image", "tts", "audio", "live", "exp", "thinking", "robotics", "computer", "embedding", "vision")
        val main = ArrayList<Pair<String, Double>>()
        val lite = ArrayList<Pair<String, Double>>()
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
            if (lower.contains("lite")) lite.add(name to score) else main.add(name to score)
        }
        val result = ArrayList<String>()
        main.sortedByDescending { it.second }.take(3).forEach { result.add(it.first) }
        lite.sortedByDescending { it.second }.take(1).forEach { result.add(it.first) }
        if (result.isEmpty()) result.add(FALLBACK_MODEL)
        return result
    }

    /** Désactive la « réflexion » de Gemini pour répondre plus vite (retiré tout seul si le modèle la refuse). */
    @Volatile private var thinkingOff = true

    /**
     * Essaie chaque modèle, avec un nouvel essai si Google est surchargé (503) ou limite le débit (429).
     * onPartial reçoit le texte déjà reçu pendant que Gemini écrit (pour parler sans attendre la fin).
     * onNotice est appelé (depuis le thread d'arrière-plan) pour informer l'utilisateur.
     */
    fun generate(
        apiKey: String,
        models: List<String>,
        history: List<Pair<String, String>>,
        audio: ByteArray? = null,
        onPartial: ((String) -> Unit)? = null,
        onNotice: (String) -> Unit
    ): GeminiReply {
        var lastError: GeminiException? = null
        for ((index, model) in models.withIndex()) {
            var attempt = 0
            while (attempt < 2) {
                attempt++
                var partial = false
                try {
                    val text = generateOnce(apiKey, model, history, audio) { soFar ->
                        partial = true
                        onPartial?.invoke(soFar)
                    }
                    return GeminiReply(text, model)
                } catch (error: GeminiException) {
                    lastError = error
                    // Déjà en train de parler : on ne recommence pas pour ne pas répéter.
                    if (partial) throw GeminiException(error.message ?: "Réponse interrompue.", false, error.code)
                    if (error.code == 400 && thinkingOff) {
                        thinkingOff = false
                        attempt--
                        continue
                    }
                    if (!error.retryable) throw error
                    if (attempt == 1) {
                        onNotice("Gemini est très sollicité, nouvel essai…")
                        Thread.sleep(1800)
                    } else if (index < models.size - 1) {
                        onNotice("Je change de modèle Gemini…")
                    }
                }
            }
        }
        throw lastError ?: GeminiException("Gemini ne répond pas pour le moment.", false)
    }

    private fun generateOnce(
        apiKey: String,
        model: String,
        history: List<Pair<String, String>>,
        audio: ByteArray?,
        onText: (String) -> Unit
    ): String {
        val contents = JSONArray()
        history.forEach { (role, text) ->
            contents.put(
                JSONObject()
                    .put("role", role)
                    .put("parts", JSONArray().put(JSONObject().put("text", text)))
            )
        }
        if (audio != null) {
            val audioParts = JSONArray()
                .put(JSONObject().put("text", AUDIO_PROMPT))
                .put(
                    JSONObject().put(
                        "inline_data",
                        JSONObject()
                            .put("mime_type", "audio/wav")
                            .put("data", Base64.encodeToString(audio, Base64.NO_WRAP))
                    )
                )
            contents.put(JSONObject().put("role", "user").put("parts", audioParts))
        }
        val payload = JSONObject()
            .put(
                "systemInstruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", SYSTEM_PROMPT)))
            )
            .put("contents", contents)
            .put("generationConfig", generationConfig())

        val text = StringBuilder()
        var blocked = ""
        var finish = ""
        stream("$BASE/models/$model:streamGenerateContent?alt=sse", apiKey, payload.toString()) { event ->
            val reason = event.optJSONObject("promptFeedback")?.optString("blockReason").orEmpty()
            if (reason.isNotEmpty()) blocked = reason
            val candidate = event.optJSONArray("candidates")?.optJSONObject(0)
            val end = candidate?.optString("finishReason").orEmpty()
            if (end.isNotEmpty()) finish = end
            val parts = candidate?.optJSONObject("content")?.optJSONArray("parts")
            if (parts != null) {
                var added = false
                for (i in 0 until parts.length()) {
                    val piece = parts.optJSONObject(i)?.optString("text").orEmpty()
                    if (piece.isNotEmpty()) {
                        text.append(piece)
                        added = true
                    }
                }
                if (added) onText(text.toString())
            }
        }
        if (text.isNotBlank()) return text.toString().trim()

        if (blocked.isNotEmpty()) throw GeminiException("Gemini a refusé cette demande ($blocked).", false)
        throw GeminiException(
            "Gemini n'a pas renvoyé de texte" + (if (finish.isNotEmpty()) " ($finish)." else "."),
            true
        )
    }

    private fun generationConfig(): JSONObject {
        val config = JSONObject().put("maxOutputTokens", 2048)
        if (thinkingOff) config.put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
        return config
    }

    /** Appel en flux (SSE) : onEvent reçoit chaque morceau de réponse dès qu'il arrive. */
    private fun stream(url: String, apiKey: String, body: String, onEvent: (JSONObject) -> Unit) {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = 15000
            connection.readTimeout = 60000
            connection.doOutput = true
            connection.setRequestProperty("x-goog-api-key", apiKey)
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            if (code !in 200..299) {
                try { connection.errorStream?.close() } catch (_: Exception) { }
                throw errorFor(code)
            }
            connection.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    if (!line.startsWith("data:")) continue
                    val data = line.substring(5).trim()
                    if (data.isEmpty() || data == "[DONE]") continue
                    onEvent(JSONObject(data))
                }
            }
        } catch (error: UnknownHostException) {
            throw GeminiException("Pas de connexion Internet.", false)
        } catch (error: SocketTimeoutException) {
            throw GeminiException("Gemini met trop de temps à répondre.", true)
        } catch (error: GeminiException) {
            throw error
        } catch (error: IOException) {
            throw GeminiException("La connexion avec Gemini a été interrompue.", true)
        } finally {
            connection.disconnect()
        }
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
            if (code !in 200..299) throw errorFor(code)
            return text
        } catch (error: UnknownHostException) {
            throw GeminiException("Pas de connexion Internet.", false)
        } catch (error: SocketTimeoutException) {
            throw GeminiException("Gemini met trop de temps à répondre.", true)
        } finally {
            connection.disconnect()
        }
    }

    private fun errorFor(code: Int): GeminiException = when (code) {
        400, 401, 403 -> GeminiException("Clé Gemini refusée ou demande invalide (code $code). Vérifie ta clé.", false, code)
        404 -> GeminiException("Ce modèle Gemini n'est pas disponible pour ta clé.", true, code)
        429 -> GeminiException("Limite de demandes Gemini atteinte. Attends une minute puis réessaie.", true, code)
        500, 502, 503, 504 -> GeminiException("Les serveurs de Google sont surchargés en ce moment.", true, code)
        else -> GeminiException("Erreur Gemini (code $code).", false, code)
    }
}
