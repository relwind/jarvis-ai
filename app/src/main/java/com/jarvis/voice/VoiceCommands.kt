package com.jarvis.voice

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import java.text.Normalizer

/**
 * Commandes vocales qui touchent au téléphone : ouvrir une app, lire les notifications,
 * lire l'écran de l'app ouverte. Appelé avant d'envoyer la phrase à Claude.
 * handle() renvoie une réponse directe (à dire à voix haute) ou null ; dans ce cas,
 * la dernière phrase de l'historique a pu être enrichie avec le texte lu.
 */
object VoiceCommands {

    private fun norm(s: String): String =
        Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD)
            .replace(Regex("\\p{M}+"), "")
            .replace("'", " ").replace("’", " ")
            .replace(Regex("[.,!?;:]"), " ")
            .replace(Regex("\\s+"), " ").trim()

    private val OPEN = Regex(
        "^(?:jarvis )?(?:s il te plait )?(?:peux tu |tu peux )?(?:ouvre|ouvrir|lance|lancer|demarre|demarrer)" +
            "(?: moi)? (?:l application |l app |application |app |le |la |les |l )?(.+?)(?: s il te plait| stp)?$"
    )

    private val ALIASES = mapOf(
        "camera" to "appareil photo", "photo" to "appareil photo", "photos" to "galerie",
        "reglages" to "parametres", "navigateur" to "chrome", "internet" to "chrome",
        "sms" to "messages", "horloge" to "horloge", "calculatrice" to "calculatrice"
    )

    fun handle(ctx: Context, history: MutableList<Pair<String, String>>): String? {
        val lastIndex = history.indexOfLast { it.first == "user" }
        if (lastIndex < 0) return null
        val original = history[lastIndex].second
        val n = norm(original)
        if (n.isEmpty() || n.length > 120) return null

        // 1) Retour à l'accueil
        if (n in setOf("va a l accueil", "retourne a l accueil", "retour a l accueil", "ecran d accueil", "va sur l ecran d accueil")) {
            val service = JarvisAccessibilityService.instance
                ?: return needAccessibility(ctx)
            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            return "D'accord, je reviens à l'accueil."
        }

        // 2) Ouvrir une application
        val open = OPEN.find(n)
        if (open != null) {
            val wanted = open.groupValues[1].trim()
            if (wanted.isNotEmpty() && wanted.split(" ").size <= 4) {
                return openApp(ctx, wanted)
            }
        }

        // 3) Notifications
        if ("notification" in n && n.length < 90) {
            val listener = JarvisNotificationListener.instance
                ?: return needNotifications(ctx)
            val summary = listener.summary()
            history[lastIndex] = "user" to
                "Voici les notifications actuelles du téléphone :\n" +
                (if (summary.isBlank()) "(aucune notification)" else summary) +
                "\n\nDemande de l'utilisateur : $original\n" +
                "Réponds à voix haute, brièvement, en citant les plus importantes."
            return null
        }

        // 4) Lire l'écran de l'app ouverte
        val verbs = listOf("lis", "lire", "regarde", "resume", "explique", "qu est ce", "quoi", "comprends", "vois", "affiche", "dit")
        val wantsScreen = ("ecran" in n && verbs.any { n.contains(it) } && n.length < 100) ||
            (n.contains("tu vois") && n.length < 60)
        if (wantsScreen) {
            val service = JarvisAccessibilityService.instance ?: return needAccessibility(ctx)
            val screen = service.readScreen()
                ?: return "Je n'arrive pas à lire cet écran. Il est peut-être protégé."
            if (screen.first == ctx.packageName) {
                return "Je suis moi-même à l'écran. Dis d'abord « ouvre » suivi du nom de l'application à lire."
            }
            history[lastIndex] = "user" to
                "Texte lu sur l'écran du téléphone (application ${screen.first}) :\n${screen.second}\n\n" +
                "Demande de l'utilisateur : $original\n" +
                "Réponds à voix haute, clairement, sans Markdown."
            return null
        }
        return null
    }

    private fun openApp(ctx: Context, wantedRaw: String): String {
        val wanted = ALIASES[wantedRaw] ?: wantedRaw
        val pm = ctx.packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(launcher, PackageManager.MATCH_ALL)
            .filter { it.activityInfo.packageName != ctx.packageName }
            .map { norm(it.loadLabel(pm).toString()) to it }
        val found = apps.firstOrNull { it.first == wanted }
            ?: apps.firstOrNull { it.first.contains(wanted) }
            ?: apps.firstOrNull { it.first.length >= 3 && wanted.contains(it.first) }
            ?: return "Je ne trouve pas d'application qui s'appelle $wantedRaw."
        val intent = pm.getLaunchIntentForPackage(found.second.activityInfo.packageName)
            ?: return "Je n'arrive pas à ouvrir ${found.second.loadLabel(pm)}."
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            ctx.startActivity(intent)
            "J'ouvre ${found.second.loadLabel(pm)}."
        } catch (_: Exception) {
            "Je n'arrive pas à ouvrir ${found.second.loadLabel(pm)}."
        }
    }

    private fun needAccessibility(ctx: Context): String {
        try {
            ctx.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) { }
        return "Pour lire l'écran, active JARVIS dans les réglages d'accessibilité que je viens d'ouvrir. " +
            "Cherche JARVIS, puis appuie sur Activer."
    }

    private fun needNotifications(ctx: Context): String {
        try {
            ctx.startActivity(Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) { }
        return "Pour lire tes notifications, autorise JARVIS dans les réglages que je viens d'ouvrir."
    }
}
