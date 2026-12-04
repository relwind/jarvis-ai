package com.jarvis.assistant.skills

import android.content.Context
import android.content.Intent
import android.provider.Settings
import java.text.Normalizer
import java.util.Locale

/**
 * Exécute localement les commandes simples d’ouverture du téléphone.
 * Aucun code arbitraire ni Intent fourni par le modèle n’est exécuté.
 */
object PhoneControlSkill {
    private val launchPrefixes = listOf(
        "ouvre l application ", "ouvre application ", "ouvre-moi ",
        "ouvre ", "ouvrir ", "lance ", "lancer ", "demarre ", "demarrer "
    )

    private val settingsActions = mapOf(
        "parametres" to Settings.ACTION_SETTINGS,
        "reglages" to Settings.ACTION_SETTINGS,
        "parametres wifi" to Settings.ACTION_WIFI_SETTINGS,
        "reglages wifi" to Settings.ACTION_WIFI_SETTINGS,
        "wifi" to Settings.ACTION_WIFI_SETTINGS,
        "wi fi" to Settings.ACTION_WIFI_SETTINGS,
        "parametres bluetooth" to Settings.ACTION_BLUETOOTH_SETTINGS,
        "reglages bluetooth" to Settings.ACTION_BLUETOOTH_SETTINGS,
        "bluetooth" to Settings.ACTION_BLUETOOTH_SETTINGS,
        "applications" to Settings.ACTION_APPLICATION_SETTINGS,
        "applications installees" to Settings.ACTION_APPLICATION_SETTINGS,
        "date et heure" to Settings.ACTION_DATE_SETTINGS
    )

    private val aliases = mapOf(
        "whatsapp" to setOf("whatsapp"),
        "youtube" to setOf("youtube"),
        "chrome" to setOf("chrome", "google chrome"),
        "gmail" to setOf("gmail"),
        "facebook" to setOf("facebook"),
        "messenger" to setOf("messenger"),
        "telegram" to setOf("telegram"),
        "instagram" to setOf("instagram"),
        "galerie" to setOf("galerie", "photos", "google photos"),
        "appareil photo" to setOf("appareil photo", "camera"),
        "play store" to setOf("play store", "google play store")
    )

    fun execute(context: Context, userText: String): String? {
        if (!JarvisSkillRegistry.isEnabled("phone_control")) return null
        val normalized = normalize(userText)
        val prefix = launchPrefixes.firstOrNull { normalized.startsWith(it) } ?: return null
        val target = normalized.removePrefix(prefix).trim()
            .removePrefix("mon ").removePrefix("ma ").removePrefix("mes ")
            .removePrefix("le ").removePrefix("la ").removePrefix("les ").trim()

        if (target.isBlank()) return "Quelle application ou quel réglage veux-tu ouvrir ?"

        val settingsAction = settingsActions[target]
        if (settingsAction != null) {
            return launch(context, Intent(settingsAction), "J’ouvre les paramètres $target.")
        }

        val candidates = aliases[target] ?: setOf(target)
        return try {
            val pm = context.packageManager
            val installed = pm.getInstalledApplications(0)
            val match = installed.firstOrNull { app ->
                val label = normalize(pm.getApplicationLabel(app).toString())
                candidates.any { candidate -> label == candidate }
            } ?: installed.firstOrNull { app ->
                val label = normalize(pm.getApplicationLabel(app).toString())
                candidates.any { candidate -> label.contains(candidate) && candidate.length >= 4 }
            }

            if (match == null) {
                "Je n’ai pas trouvé l’application « $target » sur ce téléphone. Vérifie son installation ou donne-moi son nom exact."
            } else {
                val launchIntent = pm.getLaunchIntentForPackage(match.packageName)
                if (launchIntent == null) {
                    "J’ai trouvé " + pm.getApplicationLabel(match).toString() + ", mais Android ne propose pas de raccourci pour l’ouvrir."
                } else {
                    val label = pm.getApplicationLabel(match).toString()
                    launch(context, launchIntent, "J’ouvre $label.")
                }
            }
        } catch (error: Exception) {
            "Je n’ai pas pu ouvrir $target : " + (error.message ?: "erreur Android") + "."
        }
    }

    private fun launch(context: Context, intent: Intent, successMessage: String): String {
        return try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            successMessage
        } catch (error: Exception) {
            "Android a refusé l’ouverture : " + (error.message ?: "application indisponible") + "."
        }
    }

    private fun normalize(value: String): String =
        Normalizer.normalize(value.lowercase(Locale.FRENCH), Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "")
            .replace(Regex("[^a-z0-9 ]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
}
