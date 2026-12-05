package com.jarvis.assistant

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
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

    private const val PREFS_NAME = "jarvis_supabase_session"
    private const val SESSION_KEY = "encrypted_session"
    private const val KEY_ALIAS = "jarvis_supabase_session_key"

    fun fetchLiveToken(context: Context): Pair<String, String> {
        val accessToken = getOrRefreshAccessToken(context.applicationContext)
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

    private fun getOrRefreshAccessToken(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val encrypted = prefs.getString(SESSION_KEY, null)
        if (!encrypted.isNullOrBlank()) {
            val session = runCatching { decryptSession(encrypted) }.getOrNull()
            if (session != null) {
                val access = session.optString("access_token")
                val refresh = session.optString("refresh_token")
                val expiresAt = session.optLong("expires_at", 0L)
                if (access.isNotBlank() && expiresAt > System.currentTimeMillis() + 60_000L) {
                    return access
                }
                if (refresh.isNotBlank()) {
                    val refreshed = postJson(
                        "$PROJECT_URL/auth/v1/token?grant_type=refresh_token",
                        JSONObject().put("refresh_token", refresh),
                        null
                    )
                    val newAccess = refreshed.optString("access_token")
                    if (newAccess.isBlank()) {
                        throw IllegalStateException("Supabase n'a pas renouvelé la session anonyme.")
                    }
                    saveSession(context, refreshed)
                    return newAccess
                }
            } else {
                // Session illisible (par exemple après restauration sur un autre appareil) :
                // on supprime uniquement ce cache local et on recrée une session.
                prefs.edit().remove(SESSION_KEY).apply()
            }
        }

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
        saveSession(context, auth)
        return accessToken
    }

    private fun saveSession(context: Context, session: JSONObject) {
        val normalized = JSONObject(session.toString())
        if (normalized.optLong("expires_at", 0L) <= 0L) {
            val expiresIn = normalized.optLong("expires_in", 3600L).coerceAtLeast(60L)
            normalized.put("expires_at", System.currentTimeMillis() / 1000L + expiresIn)
        }
        val encrypted = encryptSession(normalized.toString())
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(SESSION_KEY, encrypted).apply()
    }

    private fun encryptSession(value: String): String {
        val keyStore = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existingKey = runCatching {
            keyStore.getKey(KEY_ALIAS, null) as? javax.crypto.SecretKey
        }.getOrNull()
        val key = existingKey ?: run {
            if (keyStore.containsAlias(KEY_ALIAS)) keyStore.deleteEntry(KEY_ALIAS)
            javax.crypto.KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore"
            ).apply {
                init(
                    KeyGenParameterSpec.Builder(
                        KEY_ALIAS,
                        KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                    ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setRandomizedEncryptionRequired(true)
                        .build()
                )
            }.generateKey()
        }
        val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, key)
        val encrypted = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        val packed = cipher.iv + encrypted
        return Base64.encodeToString(packed, Base64.NO_WRAP)
    }

    private fun decryptSession(value: String): JSONObject {
        val packed = Base64.decode(value, Base64.NO_WRAP)
        require(packed.size > 12) { "Session chiffrée invalide." }
        val keyStore = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val key = keyStore.getKey(KEY_ALIAS, null) as? javax.crypto.SecretKey
            ?: throw IllegalStateException("Clé de session absente.")
        val iv = packed.copyOfRange(0, 12)
        val encrypted = packed.copyOfRange(12, packed.size)
        val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(javax.crypto.Cipher.DECRYPT_MODE, key, javax.crypto.spec.GCMParameterSpec(128, iv))
        return JSONObject(String(cipher.doFinal(encrypted), Charsets.UTF_8))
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
