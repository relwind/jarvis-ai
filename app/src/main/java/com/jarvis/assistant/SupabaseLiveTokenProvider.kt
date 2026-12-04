package com.jarvis.assistant

import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

/**
 * Creates/refreshes an anonymous Supabase session, then requests a short-lived
 * Gemini Live token from the authenticated Edge Function.
 */
object SupabaseLiveTokenProvider {
    private const val PROJECT_URL = "https://ekwjmmxynfuirkwqfzpl.supabase.co"
    private const val PUBLISHABLE_KEY = "sb_publishable_lElupndIcPQnTt5JO0dMog_5MbUhxtA"

    fun fetchLiveToken(): Pair<String, String> {
        val auth = postJson(
            "$PROJECT_URL/auth/v1/signup",
            JSONObject().put("data", JSONObject()),
            null
        )
        val accessToken = auth.optString("access_token")
            .ifBlank { auth.optJSONObject("session")?.optString("access_token").orEmpty() }
        if (accessToken.isBlank()) {
            throw IllegalStateException(
                "Supabase n'a pas créé de session anonyme. Vérifie que les connexions anonymes sont activées dans Auth."
            )
        }

        val tokenResponse = postJson(
            "$PROJECT_URL/functions/v1/jarvis-live-token",
            JSONObject(),
            accessToken
        )
        val token = tokenResponse.optString("token")
        val model = tokenResponse.optString("model", "models/gemini-3.8-live")
        if (!token.startsWith("auth_tokens/")) {
            throw IllegalStateException("Supabase n'a pas fourni de jeton Gemini Live valide.")
        }
        return token to model
    }

    private fun postJson(endpoint: String, body: JSONObject, bearer: String?): JSONObject {
        val connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15000
            readTimeout = 20000
            doOutput = true
            setRequestProperty("apikey", PUBLISHABLE_KEY)
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Accept", "application/json")
            setRequestProperty("Authorization", "Bearer ${bearer ?: PUBLISHABLE_KEY}")
        }
        try {
            OutputStreamWriter(connection.outputStream, Charsets.UTF_8).use { it.write(body.toString()) }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val response = stream?.use { input ->
                BufferedReader(InputStreamReader(input, Charsets.UTF_8)).readText()
            }.orEmpty()
            if (status !in 200..299) {
                val errorJson = runCatching { JSONObject(response) }.getOrNull()
                val detail = errorJson?.optString("msg").orEmpty()
                    .ifBlank { errorJson?.optString("message").orEmpty() }
                    .ifBlank { errorJson?.optString("error_description").orEmpty() }
                val anonymousDisabled = status == 422 &&
                    (detail.contains("anonymous", ignoreCase = true) ||
                        response.contains("anonymous_provider_disabled", ignoreCase = true))
                if (anonymousDisabled) {
                    throw IllegalStateException(
                        "Supabase refuse la connexion : les comptes anonymes sont désactivés. " +
                            "Dans Supabase > Authentication > Sign In / Providers, active « Allow anonymous sign-ins », " +
                            "puis relance JARVIS."
                    )
                }
                throw IllegalStateException(
                    "Supabase HTTP $status" + if (detail.isNotBlank()) " : $detail" else "."
                )
            }
            return JSONObject(response)
        } finally {
            connection.disconnect()
        }
    }
}
