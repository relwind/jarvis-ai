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
    @Volatile private var disabledSkillIds: Set<String> = emptySet()

    fun setEnabled(skillId: String, enabled: Boolean) {
        disabledSkillIds = if (enabled) disabledSkillIds - skillId else disabledSkillIds + skillId
    }

    fun isEnabled(skillId: String): Boolean = skillId !in disabledSkillIds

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
            id = "homework_dictation",
            name = "Compréhension et dictée des devoirs",
            description = "Comprend les devoirs dictés, remet l'énoncé au propre et demande confirmation avant résolution.",
            triggers = listOf(
                "dicter", "dictee", "dictée", "je vais te dicter",
                "ecoute mon devoir", "écoute mon devoir", "enonce dicte",
                "énoncé dicté", "je te dicte", "dictation"
            ),
            instruction = "COMPRÉHENSION DE DICTÉE : traite le texte comme un énoncé dicté à la voix. " +
                "Tiens compte des erreurs possibles de reconnaissance vocale, des pauses, des nombres " +
                "prononcés et des unités. Ne transforme jamais une donnée incertaine en certitude. " +
                "Aide à reconstituer une consigne claire et fidèle, puis demande confirmation si un passage " +
                "peut changer le résultat. Ne commence pas une résolution si l'énoncé est manifestement incomplet."
        ),
        JarvisSkill(
            id = "homework_solver",
            name = "Devoirs intelligents",
            description = "Comprend, résout et explique les devoirs dans plusieurs matières et niveaux.",
            triggers = listOf(
                "devoir", "devoirs", "fais cet exercice", "fais l exercice",
                "resous cet exercice", "resous l exercice", "traite ce sujet",
                "corrige ce sujet", "sujet d examen", "sujet examen",
                "reponds aux questions", "réponds aux questions",
                "aide moi a faire", "aide moi pour cet exercice",
                "fais mon exercice", "fais mon devoir", "corrige mon devoir",
                "question de cours", "application", "probleme de mathematique",
                "dissertation", "commentaire compose", "redaction",
                "traduction", "conjugaison", "bep", "examen blanc"
            ),
            instruction = "SKILL DEVOIRS INTELLIGENTS : tu es un professeur particulier polyvalent, " +
                "patient et rigoureux. Tu aides pour les mathématiques, physique-chimie, français, " +
                "anglais, histoire-géographie, SVT, informatique, mécanique, dessin technique, " +
                "technologie, électricité et les autres matières scolaires ou professionnelles. " +
                "Commence par identifier la matière, le niveau et ce que la consigne demande. " +
                "Si le niveau n'est pas indiqué, adapte-toi au vocabulaire et à la difficulté du sujet " +
                "sans inventer le niveau. Traite toutes les questions visibles et numérote les réponses " +
                "dans le même ordre que le sujet. Pour un calcul, écris les données, la formule, " +
                "le remplacement des valeurs, les étapes du calcul, l'unité et la réponse finale. " +
                "Pour une question de cours, donne une réponse exacte, claire et facile à mémoriser. " +
                "Pour une rédaction ou dissertation, construis un plan cohérent puis rédige un texte " +
                "adapté à la consigne. Pour une langue, respecte la grammaire et explique les corrections " +
                "si c'est utile. Pour un schéma, une figure ou un tableau absent ou illisible, ne devine " +
                "pas : demande précisément la partie manquante. Ne fabrique jamais de données, de mesures, " +
                "de citations ou de résultats. Vérifie les calculs, les signes, les unités et la cohérence " +
                "avant de répondre. Utilise un français simple, des étapes courtes et des exemples utiles. " +
                "Quand l'utilisateur demande la correction complète, donne-la entièrement avec explications. " +
                "Quand il veut apprendre progressivement, ne révèle que l'étape nécessaire puis propose " +
                "une seule étape suivante. Termine par une réponse finale clairement identifiable. " +
                "N'affirme pas pouvoir lire une photo ou un document joint si son contenu n'est pas réellement " +
                "accessible dans la conversation."
        ),
        JarvisSkill(
            id = "study_coach",
            name = "Coach d'étude",
            description = "Explique progressivement et corrige les exercices étape par étape.",
            triggers = listOf(
                "revision", "cours", "mecanique", "mathematique", "maths", "physique",
                "chimie", "usinage", "technologie", "dessin technique", "corrige", "corriger",
                "explique moi", "explique", "apprends moi", "montre moi comment"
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
            id = "phone_control",
            name = "Contrôle du téléphone",
            description = "Ouvre les applications installées et certains réglages Android à la demande vocale.",
            triggers = listOf(
                "ouvre", "ouvrir", "lance", "lancer", "demarre", "demarrer",
                "ouvre l application", "ouvre les parametres", "ouvre le wifi",
                "ouvre le bluetooth", "augmente le volume", "baisse le volume",
                "diminue le volume", "coupe le son", "remets le son",
                "retour accueil", "retour a l accueil", "ecran d accueil",
                "retour", "reviens en arriere", "affiche les notifications",
                "ouvre les notifications", "parametres rapides", "mets la video en pause",
                "pause la video", "pause la musique", "reprends la video",
                "reprends la musique", "reprends la lecture"
            ),
            instruction = "CONTRÔLE DU TÉLÉPHONE : utilise uniquement les actions Android locales explicitement disponibles : ouvrir une application, ouvrir un écran de réglages, régler le volume multimédia, revenir à l'accueil ou à l'écran précédent, afficher les notifications et paramètres rapides, et contrôler les boutons Lecture/Pause visibles. " +
                "Le contrôle avancé exige que l'utilisateur ait activé le service d'accessibilité JARVIS dans Android. " +
                "Ne prétends jamais avoir effectué une action si l'exécution locale ne l'a pas confirmée. " +
                "Les actions sensibles (envoi, suppression, achat, paiement, compte, réseau ou sécurité) ne sont jamais déclenchées par une pression générique. " +
                "Si une action n'est pas prise en charge, explique clairement sa limite."
        ),
        JarvisSkill(
            id = "intelligent_search",
            name = "Recherche intelligente",
            description = "Recherche sur le Web, confronte plusieurs résultats et distingue les informations vérifiées des éléments incertains.",
            triggers = listOf(
                "recherche sur internet", "cherche sur internet", "fais une recherche",
                "recherche web", "sur le web", "recherche la formule", "cherche la formule",
                "recherche", "cherche", "informations recentes", "information recente",
                "actualites", "les actualites", "derniere nouvelle", "dernieres nouvelles",
                "quel est le prix actuel", "prix aujourd hui", "a quelle date", "source officielle"
            ),
            instruction = "RECHERCHE INTELLIGENTE : utilise uniquement les résultats Web réellement fournis dans le contexte de recherche. " +
                "Compare les informations provenant de plusieurs sources indépendantes, repère les accords et contradictions, " +
                "privilégie les sources officielles et récentes, distingue les faits confirmés des affirmations non vérifiées, " +
                "et indique les dates lorsque disponibles. Cite les titres, domaines et liens fournis. " +
                "Ne prétends jamais avoir consulté une page qui n'apparaît pas dans les résultats. " +
                "Si la recherche échoue ou si les sources sont insuffisantes, dis-le clairement et demande si l'utilisateur souhaite réessayer."
        ),
        JarvisSkill(
            id = "reasoning",
            name = "Analyse et raisonnement",
            description = "Structure les demandes complexes et distingue faits, hypothèses et limites.",
            triggers = listOf(
                "analyse", "compare", "strategie", "diagnostic", "audite",
                "avantage", "inconvenient", "organise", "raisonne", "decompose"
            ),
            instruction = "ANALYSE : identifie l'objectif, décompose le problème, vérifie les hypothèses, " +
                "présente les étapes dans un ordre logique et signale clairement toute incertitude. " +
                "Ne prétends jamais avoir utilisé un outil ou vérifié une information si ce n'est pas le cas."
        )
    )

    fun all(): List<JarvisSkill> = skills

    /**
     * Selects every relevant skill for a compound request.
     * Whole-word/phrase matching avoids accidental partial-word matches.
     */
    fun selectFor(userText: String): List<JarvisSkill> {
        val normalized = normalize(userText)
        val paddedText = " $normalized "
        val priority = mapOf(
            "phone_control" to 5,
            "intelligent_search" to 10,
            "homework_dictation" to 20,
            "homework_solver" to 30,
            "calculator" to 40,
            "study_coach" to 50,
            "clear_explainer" to 60,
            "reasoning" to 70,
            "notes" to 80
        )

        val selected = skills.mapNotNull { skill ->
            if (skill.id == "natural_conversation" || !isEnabled(skill.id)) {
                null
            } else {
                val matchedTriggers = skill.triggers
                    .map { normalize(it) }
                    .filter { trigger -> trigger.isNotBlank() && paddedText.contains(" $trigger ") }
                if (matchedTriggers.isEmpty()) null
                else skill to matchedTriggers.maxOf { it.length }
            }
        }.sortedWith(
            compareByDescending<Pair<JarvisSkill, Int>> { it.second }
                .thenBy { priority[it.first.id] ?: 100 }
        ).map { it.first }

        val conversation = skills.first()
        return listOf(conversation) + selected.distinctBy { it.id }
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
