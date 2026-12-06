package com.jarvis.assistant

import org.json.JSONArray
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Read-only access to the published JARVIS skill catalogue.
 *
 * The publishable key is intentionally a public client key. Database access
 * is restricted by PostgreSQL RLS; never replace it with a service-role key.
 */
object SupabaseSkillCatalog {
    private const val PROJECT_URL = "https://ekwjmmxynfuirkwqfzpl.supabase.co"
    private const val PUBLISHABLE_KEY = "sb_publishable_lElupndIcPQnTt5JO0dMog_5MbUhxtA"
    private const val MAX_RESPONSE_BYTES = 1024 * 1024

    data class SkillSummary(
        val id: String,
        val name: String,
        val description: String,
        val category: String,
        val version: String,
        val publisher: String,
        val trustLevel: String,
        val isEnabled: Boolean
    )

    @Throws(IOException::class)
    fun fetchPublishedSkills(): List<SkillSummary> {
        val endpoint = PROJECT_URL +
            "/rest/v1/jarvis_skills" +
            // select=* : la colonne facultative is_enabled n'existe pas dans la migration actuelle,
            // la demander explicitement faisait échouer toute la synchronisation (HTTP 400).
            "?select=*" +
            "&status=eq.published&order=category.asc,name.asc"

        val connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 12000
            readTimeout = 15000
            setRequestProperty("apikey", PUBLISHABLE_KEY)
            setRequestProperty("Authorization", "Bearer $PUBLISHABLE_KEY")
            setRequestProperty("Accept", "application/json")
        }

        try {
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val bytes = stream?.use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                var total = 0
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > MAX_RESPONSE_BYTES) {
                        throw IOException("Réponse du catalogue trop volumineuse.")
                    }
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            } ?: ByteArray(0)

            if (status !in 200..299) {
                throw IOException("Supabase a répondu HTTP $status.")
            }

            val rows = JSONArray(String(bytes, Charsets.UTF_8))
            val skills = ArrayList<SkillSummary>(rows.length())
            for (index in 0 until rows.length()) {
                val row = rows.optJSONObject(index) ?: continue
                val id = row.optString("skill_id").trim()
                val name = row.optString("name").trim()
                if (id.isBlank() || name.isBlank()) continue

                skills.add(
                    SkillSummary(
                        id = id,
                        name = name,
                        description = row.optString("description"),
                        category = row.optString("category"),
                        version = row.optString("version"),
                        publisher = row.optString("publisher"),
                        trustLevel = row.optString("trust_level"),
                        isEnabled = row.optBoolean("is_enabled", true)
                    )
                )
            }
            return skills
        } finally {
            connection.disconnect()
        }
    }
}
