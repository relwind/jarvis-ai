package com.jarvis.voice

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException

/** Client minimal de l'API Claude (Messages, en flux). À appeler depuis un thread d'arrière-plan. */
object ClaudeClient {
    private const val ENDPOINT = "https://api.anthropic.com/v1/messages"
    const val MODEL_FAST = "claude-haiku-5-5"
    const val MODEL_STRONG = "claude-sonnet-5-5"

    private const val SYSTEM_PROMPT =
        "Tu es JARVIS, un assistant vocal personnel qui parle français. " +
        "Tes réponses sont lues à voix haute dans une oreillette : sois clair, chaleureux et concis. " +
        "N'utilise jamais de Markdown, de listes à puces, de tableaux ni d'émojis. " +
        "Écris les formules en toutes lettres, par exemple « x au carré plus deux x ». " +
        "Pour un exercice, explique étape par étape avec des phrases courtes, puis donne le résultat final. " +
        "Le texte vient d'une reconnaissance vocale : corrige mentalement les petites erreurs de transcription. " +
        "Si une information manque ou est ambiguë, pose une seule question courte."

    fun generate(
        apiKey: String,
        model: String,
        history: List<Pair<String, String>>,
        system: String? = null,
        onPartial: ((String) -> Unit)? = null,
        onNotice: (String) -> Unit
    ): GeminiReply {
        var lastError: GeminiException? = null
        for (attempt in 1..3) {
            var partial = false
            try {
                val text = generateOnce(apiKey, model, history, system ?: SYSTEM_PROMPT) { soFar ->
                    partial = true
                    onPartial?.invoke(soFar)
                }
                return GeminiReply(text, model)
            } catch (error: GeminiException) {
                lastError = error
                if (partial) throw GeminiException(error.message ?: "Réponse interrompue.", false, error.code)
                if (!error.retryable) throw error
                if (attempt < 3) {
                    onNotice("Claude est très sollicité, nouvel essai…")
                    Thread.sleep(1500L * attempt)
                }
            }
        }
        throw lastError ?: GeminiException("Claude ne répond pas pour le moment.", false)
    }

    private fun generateOnce(
        apiKey: String,
        model: String,
        history: List<Pair<String, String>>,
        system: String,
        onText: (String) -> Unit
    ): String {
        // Claude veut des tours alternés qui commencent par l'utilisateur.
        val turns = ArrayList<Pair<String, String>>()
        for ((role, text) in history) {
            val mapped = if (role == "model" || role == "assistant") "assistant" else "user"
            if (turns.isEmpty() && mapped != "user") continue
            if (turns.isNotEmpty() && turns.last().first == mapped) {
                turns[turns.size - 1] = mapped to (turns.last().second + "\n" + text)
            } else {
                turns.add(mapped to text)
            }
        }
        if (turns.isEmpty()) throw GeminiException("Il n'y a rien à envoyer à Claude.", false)
        val messages = JSONArray()
        turns.forEach { (role, text) ->
            messages.put(JSONObject().put("role", role).put("content", text))
        }
        val payload = JSONObject()
            .put("model", model)
            .put("max_tokens", 1500)
            .put("system", system)
            .put("messages", messages)
            .put("stream", true)

        val text = StringBuilder()
        stream(payload.toString(), apiKey) { event ->
            when (event.optString("type")) {
                "content_block_delta" -> {
                    val delta = event.optJSONObject("delta")
                    if (delta != null && delta.optString("type") == "text_delta") {
                        val piece = delta.optString("text")
                        if (piece.isNotEmpty()) {
                            text.append(piece)
                            onText(text.toString())
                        }
                    }
                }
                "error" -> {
                    val error = event.optJSONObject("error")
                    val kind = error?.optString("type").orEmpty()
                    throw GeminiException(
                        "Claude a signalé une erreur" + (if (kind.isNotEmpty()) " ($kind)." else "."),
                        kind == "overloaded_error" || kind == "api_error"
                    )
                }
            }
        }
        if (text.isBlank()) throw GeminiException("Claude n'a pas renvoyé de texte.", true)
        return text.toString().trim()
    }

    private fun stream(body: String, apiKey: String, onEvent: (JSONObject) -> Unit) {
        val connection = URL(ENDPOINT).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = 15000
            connection.readTimeout = 60000
            connection.doOutput = true
            connection.setRequestProperty("x-api-key", apiKey)
            connection.setRequestProperty("anthropic-version", "2023-06-01")
            connection.setRequestProperty("content-type", "application/json; charset=utf-8")
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            if (code !in 200..299) {
                val detail = try {
                    connection.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                } catch (_: Exception) {
                    ""
                }
                throw errorFor(code, detail)
            }
            connection.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    if (!line.startsWith("data:")) continue
                    val data = line.substring(5).trim()
                    if (data.isEmpty()) continue
                    onEvent(JSONObject(data))
                }
            }
        } catch (error: UnknownHostException) {
            throw GeminiException("Pas de connexion Internet.", false)
        } catch (error: SocketTimeoutException) {
            throw GeminiException("Claude met trop de temps à répondre.", true)
        } catch (error: GeminiException) {
            throw error
        } catch (error: IOException) {
            throw GeminiException("La connexion avec Claude a été interrompue.", true)
        } finally {
            connection.disconnect()
        }
    }

    private fun errorFor(code: Int, body: String): GeminiException {
        val detail = try {
            JSONObject(body).optJSONObject("error")?.optString("message").orEmpty()
        } catch (_: Exception) {
            ""
        }
        return when {
            code == 401 -> GeminiException("Clé Claude refusée. Vérifie-la dans les réglages ⚙.", false, code)
            detail.contains("credit balance", ignoreCase = true) ->
                GeminiException("Ton crédit Claude est épuisé. Recharge-le sur console.anthropic.com.", false, code)
            code == 403 -> GeminiException("Accès Claude refusé (code 403). Vérifie ta clé et ton compte.", false, code)
            code == 404 -> GeminiException("Modèle Claude introuvable. Change de cerveau dans les réglages ⚙.", false, code)
            code == 429 -> GeminiException("Limite de demandes Claude atteinte. Attends un instant.", true, code)
            code == 400 -> GeminiException(
                "Demande refusée par Claude" + (if (detail.isNotEmpty()) " : $detail" else "."), false, code
            )
            code >= 500 || code == 529 -> GeminiException("Les serveurs de Claude sont surchargés en ce moment.", true, code)
            else -> GeminiException("Erreur Claude (code $code).", false, code)
        }
    }
}
