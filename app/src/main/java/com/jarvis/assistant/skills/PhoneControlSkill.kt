package com.jarvis.assistant.skills

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.provider.Settings
import java.text.Normalizer
import java.util.Locale

/**
 * Exécute localement des commandes Android explicites et limitées.
 * Aucun code arbitraire ni Intent fourni par le modèle n'est exécuté.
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
        "son" to Settings.ACTION_SOUND_SETTINGS,
        "parametres son" to Settings.ACTION_SOUND_SETTINGS,
        "reglages son" to Settings.ACTION_SOUND_SETTINGS,
        "applications" to Settings.ACTION_APPLICATION_SETTINGS,
        "applications installees" to Settings.ACTION_APPLICATION_SETTINGS,
        "date et heure" to Settings.ACTION_DATE_SETTINGS,
        "affichage" to Settings.ACTION_DISPLAY_SETTINGS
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

        when (normalized) {
            "retour accueil", "reviens a l accueil", "retourne a l accueil",
            "va a l accueil", "affiche l accueil", "ecran d accueil",
            "retour a l accueil" -> return goHome(context)
            "retour", "reviens en arriere", "retourne en arriere" ->
                return accessibilityAction(context, android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK, "Je reviens à l'écran précédent.")
            "affiche les notifications", "ouvre les notifications", "montre les notifications" ->
                return accessibilityAction(context, android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS, "J'affiche les notifications.")
            "ouvre les parametres rapides", "affiche les parametres rapides" ->
                return accessibilityAction(context, android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS, "J'ouvre les paramètres rapides.")
            "mets la video en pause", "mets en pause", "pause la video", "pause la musique", "mets la musique en pause" ->
                return mediaAction(context, false, "Je mets la lecture en pause.")
            "reprends la video", "reprends la musique", "reprends la lecture", "reprends" ->
                return mediaAction(context, true, "Je reprends la lecture.")
            "augmente le volume", "monte le volume", "augmente le son",
            "monte le son", "volume plus fort", "son plus fort" ->
                return adjustVolume(context, AudioManager.ADJUST_RAISE, "J'augmente le volume.")
            "baisse le volume", "diminue le volume", "baisse le son",
            "diminue le son", "volume moins fort", "son moins fort" ->
                return adjustVolume(context, AudioManager.ADJUST_LOWER, "Je baisse le volume.")
            "coupe le son", "mets le son en sourdine", "mode silencieux multimedia" ->
                return adjustVolume(context, AudioManager.ADJUST_MUTE, "Je coupe le son multimédia.")
            "remets le son", "retablis le son", "reactive le son", "enleve le mode muet" ->
                return adjustVolume(context, AudioManager.ADJUST_UNMUTE, "Je réactive le son multimédia.")
        }

        val prefix = launchPrefixes.firstOrNull { normalized.startsWith(it) } ?: return null
        val target = normalized.removePrefix(prefix).trim()
            .removePrefix("mon ").removePrefix("ma ").removePrefix("mes ")
            .removePrefix("le ").removePrefix("la ").removePrefix("les ").trim()

        if (target.isBlank()) return "Quelle application ou quel réglage veux-tu ouvrir ?"

        val settingsAction = settingsActions[target]
        if (settingsAction != null) {
            return launch(context, Intent(settingsAction), "J'ouvre les paramètres $target.")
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
                "Je n'ai pas trouvé l'application « $target » sur ce téléphone. Vérifie son installation ou donne-moi son nom exact."
            } else {
                val launchIntent = pm.getLaunchIntentForPackage(match.packageName)
                if (launchIntent == null) {
                    "J'ai trouvé " + pm.getApplicationLabel(match).toString() + ", mais Android ne propose pas de raccourci pour l'ouvrir."
                } else {
                    val label = pm.getApplicationLabel(match).toString()
                    launch(context, launchIntent, "J'ouvre $label.")
                }
            }
        } catch (error: Exception) {
            "Je n'ai pas pu ouvrir $target : " + (error.message ?: "erreur Android") + "."
        }
    }

    private fun accessibilityAction(context: Context, action: Int, successMessage: String): String {
        if (!com.jarvis.assistant.JarvisAccessibilityService.isEnabled(context)) {
            return "Pour cette commande, active d'abord le service d'accessibilité JARVIS dans les paramètres Android."
        }
        return if (com.jarvis.assistant.JarvisAccessibilityService.navigate(action)) successMessage
        else "Android n'a pas accepté cette action. Vérifie que le service JARVIS est toujours actif."
    }

    private fun mediaAction(context: Context, resume: Boolean, successMessage: String): String {
        if (!com.jarvis.assistant.JarvisAccessibilityService.isEnabled(context)) {
            return "Pour contrôler la lecture dans une autre application, active d'abord le service d'accessibilité JARVIS dans les paramètres Android."
        }
        return if (com.jarvis.assistant.JarvisAccessibilityService.clickMediaControl(resume)) successMessage
        else "Je n'ai pas trouvé de bouton Lecture ou Pause accessible sur l'écran actuel."
    }

    private fun adjustVolume(context: Context, direction: Int, successMessage: String): String {
        return try {
            val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI)
            successMessage
        } catch (error: Exception) {
            "Je n'ai pas pu modifier le volume : " + (error.message ?: "erreur Android") + "."
        }
    }

    private fun goHome(context: Context): String =
        launch(
            context,
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
            "Je retourne à l'écran d'accueil."
        )

    private fun launch(context: Context, intent: Intent, successMessage: String): String {
        return try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            successMessage
        } catch (error: Exception) {
            "Android a refusé l'action : " + (error.message ?: "fonction indisponible") + "."
        }
    }

    private fun normalize(value: String): String =
        Normalizer.normalize(value.lowercase(Locale.FRENCH), Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "")
            .replace(Regex("[^a-z0-9 ]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
}
