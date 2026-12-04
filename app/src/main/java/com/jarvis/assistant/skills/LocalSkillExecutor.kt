package com.jarvis.assistant.skills

import android.content.Context
import java.text.Normalizer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Exécuteur local des Skills qui ne nécessitent aucun service distant.
 * Les expressions sont évaluées par un parseur limité (pas de code dynamique).
 */
object LocalSkillExecutor {
    private const val PREFS = "jarvis_local_skills"
    private const val NOTES_KEY = "notes"
    private val dateFormat = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.FRANCE)

    fun execute(context: Context, userText: String): String? {
        val normalized = normalize(userText)

        PhoneControlSkill.execute(context, userText)?.let { return it }

        if (JarvisSkillRegistry.isEnabled("notes") && isNoteListRequest(normalized)) {
            val notes = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(NOTES_KEY, "").orEmpty()
                .lines()
                .filter { it.isNotBlank() }
            return if (notes.isEmpty()) {
                "Tu n'as pas encore enregistré de note."
            } else {
                "Voici tes notes :\n" + notes.mapIndexed { index, note -> "${index + 1}. $note" }
                    .joinToString("\n")
            }
        }

        val note = if (JarvisSkillRegistry.isEnabled("notes")) extractNote(userText, normalized) else null
        if (note != null) {
            val cleanNote = note.trim().take(1000)
            if (cleanNote.isBlank()) return "Dis-moi ce que tu veux que je note."
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val existing = prefs.getString(NOTES_KEY, "").orEmpty()
            val entry = "${dateFormat.format(Date())} — $cleanNote"
            val updated = (existing.lines().filter { it.isNotBlank() } + entry).takeLast(100)
            prefs.edit().putString(NOTES_KEY, updated.joinToString("\n")).apply()
            return "C'est noté. J'ai enregistré : $cleanNote"
        }

        if (!JarvisSkillRegistry.isEnabled("calculator")) return null
        val expression = extractCalculation(userText, normalized) ?: return null
        return try {
            val value = SafeArithmeticParser(expression).parse()
            val formatted = if (value.isFinite()) {
                String.format(Locale.FRANCE, "%.8f", value).trimEnd('0').trimEnd(',')
            } else {
                value.toString()
            }
            "Le résultat est $formatted."
        } catch (_: IllegalArgumentException) {
            "Je n'ai pas reconnu ce calcul. Utilise les nombres et les signes +, -, ×, ÷ ou les parenthèses."
        } catch (_: ArithmeticException) {
            "Je ne peux pas diviser par zéro."
        }
    }

    private fun isNoteListRequest(text: String): Boolean =
        text.contains("mes notes") && listOf("lis", "affiche", "montre", "quelles", "liste", "rappelle").any { text.contains(it) }

    private fun extractNote(original: String, normalized: String): String? {
        val prefixes = listOf("note que", "prends note que", "enregistre une note", "ajoute une note", "souviens toi que")
        val prefix = prefixes.firstOrNull { normalized.startsWith(it) } ?: return null
        return original.drop(prefix.length).trim().trimStart(':', ',', ' ')
    }

    private fun extractCalculation(original: String, normalized: String): String? {
        val prefixes = listOf("calcule", "calcul", "combien font", "combien fait", "fais le calcul de")
        val prefix = prefixes.firstOrNull { normalized.startsWith(it) } ?: return null
        var expression = original.drop(prefix.length).trim().trimStart(':', ',', ' ')
        expression = expression
            .replace("fois", "*", ignoreCase = true)
            .replace("multiplié par", "*", ignoreCase = true)
            .replace("multiplie par", "*", ignoreCase = true)
            .replace("divisé par", "/", ignoreCase = true)
            .replace("divise par", "/", ignoreCase = true)
            .replace("plus", "+", ignoreCase = true)
            .replace("moins", "-", ignoreCase = true)
            .replace("×", "*")
            .replace("÷", "/")
            .replace(',', '.')
        return expression.takeIf { it.isNotBlank() }
    }

    private fun normalize(value: String): String =
        Normalizer.normalize(value.lowercase(Locale.FRENCH), Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "")
            .replace(Regex("[^a-z0-9+*/()., -]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
}

private class SafeArithmeticParser(private val source: String) {
    private var position = 0

    fun parse(): Double {
        require(source.length <= 120) { "Expression trop longue" }
        val result = expression()
        skipSpaces()
        require(position == source.length) { "Caractère inattendu" }
        require(result.isFinite()) { "Résultat non fini" }
        return result
    }

    private fun expression(): Double {
        var value = term()
        while (true) {
            skipSpaces()
            value = when {
                consume('+') -> value + term()
                consume('-') -> value - term()
                else -> return value
            }
        }
    }

    private fun term(): Double {
        var value = factor()
        while (true) {
            skipSpaces()
            value = when {
                consume('*') -> value * factor()
                consume('/') -> {
                    val divisor = factor()
                    if (divisor == 0.0) throw ArithmeticException("Division par zéro")
                    value / divisor
                }
                else -> return value
            }
        }
    }

    private fun factor(): Double {
        skipSpaces()
        if (consume('+')) return factor()
        if (consume('-')) return -factor()
        if (consume('(')) {
            val value = expression()
            skipSpaces()
            require(consume(')')) { "Parenthèse fermante manquante" }
            return value
        }
        val start = position
        var dots = 0
        while (position < source.length) {
            val char = source[position]
            if (char == '.') {
                dots++
                require(dots <= 1) { "Nombre invalide" }
                position++
            } else if (char.isDigit()) {
                position++
            } else break
        }
        require(position > start) { "Nombre attendu" }
        return source.substring(start, position).toDouble()
    }

    private fun consume(char: Char): Boolean {
        if (position < source.length && source[position] == char) {
            position++
            return true
        }
        return false
    }

    private fun skipSpaces() {
        while (position < source.length && source[position].isWhitespace()) position++
    }
}
