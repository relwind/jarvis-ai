package com.jarvis.assistant.skills

/**
 * Skills built into the Android application.
 *
 * Skills are trusted, versioned instruction modules selected locally.
 * They never contain downloaded executable code and cannot grant permissions.
 */
data class JarvisSkill(
    val id: String,
    val name: String,
    val description: String,
    val triggers: List<String>,
    val instruction: String
)

object JarvisSkillRegistry {
    private val skills = listOf(
        JarvisSkill(
            id = "natural_conversation",
            name = "Conversation naturelle",
            description = "Comprend les phrases libres, les pauses et le contexte récent.",
            triggers = emptyList(),
            instruction = "CONVERSATION NATURELLE : réponds comme un assistant humain, " +
                "comprends les formulations imparfaites et les fautes de reconnaissance vocale. " +
                "Ne demande une précision que si elle est vraiment nécessaire. " +
                "Garde le fil des échanges précédents."
        ),
        JarvisSkill(
            id = "study_coach",
            name = "Coach d'étude",
            description = "Explique progressivement et corrige les exercices étape par étape.",
            triggers = listOf(
                "bep", "exercice", "examen", "revision", "cours", "mecanique",
                "mathematique", "maths", "physique", "chimie", "usinage",
                "technologie", "dessin technique", "corrige", "corriger"
            ),
            instruction = "COACH D'ÉTUDE : explique en français facile, lentement et par petites étapes. " +
                "Commence par l'idée essentielle, donne une définition courte si utile, puis un exemple. " +
                "Ne donne pas toute la solution d'un exercice si l'utilisateur veut apprendre : " +
                "corrige son étape et propose une seule étape suivante."
        ),
        JarvisSkill(
            id = "clear_explainer",
            name = "Explication claire",
            description = "Décompose les sujets difficiles en étapes simples.",
            triggers = listOf(
                "explique", "je ne comprends", "je comprends pas", "comment fonctionne",
                "pourquoi", "definition", "c'est quoi", "quest ce que"
            ),
            instruction = "EXPLICATION CLAIRE : évite le jargon. Décompose le sujet en étapes courtes, " +
                "définis les mots difficiles et vérifie la compréhension sans multiplier les questions."
        ),
        JarvisSkill(
            id = "calculator",
            name = "Calculatrice",
            description = "Effectue localement des calculs arithmétiques simples.",
            triggers = listOf("calcule", "calcul", "combien font", "combien fait", "fais le calcul"),
            instruction = "CALCULATRICE : si une expression mathématique est fournie, vérifie les opérations et explique brièvement le résultat."
        ),
        JarvisSkill(
            id = "notes",
            name = "Notes personnelles",
            description = "Enregistre et retrouve les notes locales de l'utilisateur.",
            triggers = listOf("note que", "prends note", "enregistre une note", "ajoute une note", "mes notes", "rappelle moi mes notes"),
            instruction = "NOTES : utilise uniquement les notes réellement enregistrées dans l'application. Ne prétends jamais enregistrer une note si l'outil local n'a pas confirmé l'enregistrement."
        ),
        JarvisSkill(
            id = "reasoning",
            name = "Analyse et raisonnement",
            description = "Structure les demandes complexes et distingue faits, hypothèses et limites.",
            triggers = listOf(
                "analyse", "compare", "plan", "strategie", "diagnostic", "audite",
                "avantage", "inconvenient", "organise", "resous"
            ),
            instruction = "ANALYSE : identifie l'objectif, décompose le problème, vérifie les hypothèses, " +
                "présente les étapes dans un ordre logique et signale clairement toute incertitude. " +
                "Ne prétends jamais avoir utilisé un outil ou vérifié une information si ce n'est pas le cas."
        )
    )

    fun all(): List<JarvisSkill> = skills

    fun selectFor(userText: String): List<JarvisSkill> {
        val normalized = normalize(userText)
        val selected = skills.filter { skill ->
            skill.triggers.isNotEmpty() && skill.triggers.any { trigger ->
                normalized.contains(normalize(trigger))
            }
        }
        return listOf(skills.first()) + selected
            .filterNot { it.id == "natural_conversation" }
            .distinctBy { it.id }
    }

    fun instructionsFor(userText: String): String =
        selectFor(userText).joinToString("\n\n") { it.instruction }

    private fun normalize(value: String): String =
        java.text.Normalizer.normalize(value.lowercase(java.util.Locale.FRENCH), java.text.Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "")
            .replace(Regex("[^a-z0-9 ]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
}
