package com.jarvis.assistant.skills

import org.jsoup.Jsoup
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * Read-only Web search for the local-first assistant.
 * Only retrieves public search-result titles, snippets and destination links.
 * It never executes page scripts, downloads files, or follows arbitrary redirects.
 */
object IntelligentSearchSkill {
    private const val SEARCH_ENDPOINT = "https://html.duckduckgo.com/html/?q="
    private const val MAX_RESULTS = 5

    fun searchIfRequested(userText: String): String? {
        val query = extractQuery(userText) ?: return null
        return runCatching { search(query) }.getOrElse { error ->
            val detail = error.message ?: "erreur réseau inconnue"
            "RECHERCHE IMPOSSIBLE : $detail. " +
                "Aucune source Web n'a pu être vérifiée. Ne présente pas une réponse issue de ta mémoire comme une recherche."
        }
    }

    // Formulations explicites : elles déclenchent une recherche où qu'elles soient dans la phrase.
    private val explicitMarkers = listOf(
        "recherche sur internet", "cherche sur internet", "recherche sur le web",
        "cherche sur le web", "fais une recherche sur", "fais une recherche",
        "faire une recherche sur", "recherche web", "cherche moi", "peux tu chercher",
        "peux tu rechercher", "dernieres nouvelles sur", "dernieres nouvelles",
        "informations recentes sur", "informations recentes", "actualites sur",
        "les actualites", "actualites", "source officielle"
    )
    // « cherche » seul ne déclenche une recherche que s'il ouvre la phrase
    // (« je cherche mes clés » ne doit pas partir sur Internet).
    private val leadingMarkers = listOf("recherche", "cherche")

    private fun extractQuery(value: String): String? {
        val normalized = normalize(value).removePrefix("jarvis ").trim()
        val marker = explicitMarkers.firstOrNull { normalized.contains(it) }
            ?: leadingMarkers.firstOrNull { normalized.startsWith("$it ") }
            ?: return null
        val markerIndex = normalized.indexOf(marker)
        val query = normalized.substring(markerIndex + marker.length)
            .trim(' ', ':', ',', '.', '?', '!')
            .removePrefix("sur ").removePrefix("de ").removePrefix("des ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (query.length >= 3) return query.take(180)
        // « Donne-moi les actualités » sans sujet : actualités générales.
        return if (marker.contains("actualites") || marker.contains("nouvelles")) "actualites" else null
    }

    private fun search(query: String): String {
        val encoded = URLEncoder.encode(query, StandardCharsets.UTF_8.name())
        val document = Jsoup.connect(SEARCH_ENDPOINT + encoded)
            .userAgent("Mozilla/5.0 (Linux; Android 8.1; Mobile) AppleWebKit/537.36 Chrome/120.0 Mobile Safari/537.36")
            .timeout(12000)
            .maxBodySize(2 * 1024 * 1024)
            .get()

        val results = document.select(".result")
            .mapNotNull { element ->
                val link = element.selectFirst(".result__a") ?: return@mapNotNull null
                val href = link.absUrl("href").ifBlank { link.attr("href") }
                val snippet = element.selectFirst(".result__snippet")?.text()?.trim().orEmpty()
                val title = link.text().trim()
                val safeUrl = normalizeResultUrl(href) ?: return@mapNotNull null
                if (title.isBlank() || snippet.isBlank()) return@mapNotNull null
                SearchResult(title, snippet, safeUrl)
            }
            .distinctBy { it.url }
            .take(MAX_RESULTS)

        if (results.isEmpty()) {
            return "AUCUN RÉSULTAT EXPLOITABLE pour « $query ». Le moteur n'a fourni aucune source lisible. " +
                "Ne prétends pas avoir effectué une recherche concluante."
        }

        return buildString {
            append("Sujet recherché : ").append(query).append("\n")
            append("Résultats publics trouvés : ").append(results.size).append("\n")
            results.forEachIndexed { index, result ->
                append("\n").append(index + 1).append(". ").append(result.title).append("\n")
                append("Extrait : ").append(result.snippet).append("\n")
                append("Lien : ").append(result.url).append("\n")
                append("Domaine : ").append(runCatching { java.net.URI(result.url).host }.getOrNull().orEmpty()).append("\n")
            }
            append("\nLimite : ce sont des titres et extraits du moteur de recherche, pas une vérification complète du contenu des pages. ")
            append("Présente les résultats comme des pistes et n'affirme pas que leurs contenus ont été intégralement vérifiés.")
        }
    }

    private fun normalizeResultUrl(raw: String): String? {
        var candidate = runCatching { java.net.URI(raw) }.getOrNull() ?: return null
        val host = candidate.host?.lowercase().orEmpty()
        if (host == "duckduckgo.com" || host.endsWith(".duckduckgo.com")) {
            val redirect = candidate.rawQuery.orEmpty().split("&")
                .firstOrNull { it.startsWith("uddg=") }
                ?.substringAfter("uddg=")
                ?.let { runCatching { java.net.URLDecoder.decode(it, StandardCharsets.UTF_8.name()) }.getOrNull() }
                ?: return null
            candidate = runCatching { java.net.URI(redirect) }.getOrNull() ?: return null
        }
        if (candidate.scheme !in listOf("http", "https")) return null
        val finalHost = candidate.host?.lowercase() ?: return null
        if (finalHost == "duckduckgo.com" || finalHost.endsWith(".duckduckgo.com")) return null
        return candidate.toASCIIString().take(1500)
    }

    private fun normalize(value: String): String =
        java.text.Normalizer.normalize(value.lowercase(java.util.Locale.FRENCH), java.text.Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "")
            .replace(Regex("[^a-z0-9 ]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

    private data class SearchResult(val title: String, val snippet: String, val url: String)
}
