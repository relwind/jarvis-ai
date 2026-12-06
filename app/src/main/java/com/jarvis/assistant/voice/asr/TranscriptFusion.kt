package com.jarvis.assistant.voice.asr

import java.text.Normalizer
import java.util.Locale

/**
 * Combines two final hypotheses for the same utterance.
 * It deliberately refuses to guess when the engines disagree substantially.
 */
object TranscriptFusion {
    data class Result(
        val text: String?,
        val needsRepeat: Boolean,
        val agreement: Float,
        val reason: String,
    )

    // Phrases que Whisper « invente » sur du silence ou du bruit (sous-titres de vidéos).
    private val whisperHallucinations = listOf(
        "sous titres", "sous titrage", "merci d avoir regarde", "amara org",
        "abonnez vous", "merci a tous", "musique"
    )

    /**
     * Sherpa (streaming) est le moteur principal ; Whisper sert uniquement de secours
     * quand Sherpa n'a rien reconnu. Une répétition n'est demandée que si aucun
     * moteur n'a produit de texte exploitable.
     */
    fun select(sherpaText: String, whisperText: String?): Result {
        val sherpa = clean(sherpaText)
        if (normalize(sherpa).isNotBlank()) {
            return Result(sherpa, false, 1f, "Reconnu par Sherpa.")
        }
        val whisper = clean(whisperText.orEmpty())
        val normalizedWhisper = normalize(whisper)
        if (normalizedWhisper.isBlank() || whisperHallucinations.any { normalizedWhisper.contains(it) }) {
            return Result(null, true, 0f, "Je n'ai rien entendu d'exploitable.")
        }
        return Result(whisper, false, 0.5f, "Reconnu par Whisper (secours).")
    }

    fun combine(sherpaText: String, whisperText: String): Result {
        val sherpa = clean(sherpaText)
        val whisper = clean(whisperText)

        if (sherpa.isBlank() && whisper.isBlank()) {
            return Result(null, true, 0f, "Aucun moteur n'a reconnu la phrase.")
        }
        if (sherpa.isBlank() || whisper.isBlank()) {
            return Result(
                null, true, 0f,
                "Un seul moteur a reconnu la phrase. Répète-la pour que les deux puissent la vérifier."
            )
        }

        val normalizedSherpa = normalize(sherpa)
        val normalizedWhisper = normalize(whisper)
        if (normalizedSherpa.isBlank() || normalizedWhisper.isBlank()) {
            return Result(
                null, true, 0f,
                "La reconnaissance n'a produit aucun mot exploitable. Répète la phrase."
            )
        }

        val characterAgreement = similarity(normalizedSherpa, normalizedWhisper)
        val wordAgreement = tokenSimilarity(normalizedSherpa, normalizedWhisper)
        val sameWords = normalizedSherpa.split(' ') == normalizedWhisper.split(' ')
        // Ignore accents and punctuation, but never hide a different, missing,
        // added, or reordered word behind a high score on a long sentence.
        val agreement = minOf(characterAgreement, wordAgreement)

        return when {
            characterAgreement >= 0.88f && sameWords -> Result(
                chooseReadable(sherpa, whisper), false, agreement,
                "Les deux moteurs sont d'accord."
            )
            characterAgreement >= 0.68f || wordAgreement >= 0.50f -> Result(
                null, true, agreement,
                "Les moteurs diffèrent sur certains mots : une répétition est nécessaire."
            )
            else -> Result(
                null, true, agreement,
                "Les deux moteurs donnent des phrases trop différentes."
            )
        }
    }

    private fun chooseReadable(a: String, b: String): String {
        // Sherpa is the streaming lead; Whisper is an independent verifier.
        // Never select a hypothesis merely because it contains more words.
        return a
    }

    private fun clean(value: String): String =
        value.trim().replace(Regex("\\s+"), " ").trim()

    private fun normalize(value: String): String =
        Normalizer.normalize(value.lowercase(Locale.ROOT), Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "")
            .replace(Regex("[^a-z0-9 ]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

    private fun similarity(a: String, b: String): Float {
        if (a == b) return 1f
        if (a.isEmpty() || b.isEmpty()) return 0f
        val previous = IntArray(b.length + 1) { it }
        val current = IntArray(b.length + 1)
        for (i in a.indices) {
            current[0] = i + 1
            for (j in b.indices) {
                val cost = if (a[i] == b[j]) 0 else 1
                current[j + 1] = minOf(
                    current[j] + 1,
                    previous[j + 1] + 1,
                    previous[j] + cost,
                )
            }
            for (j in previous.indices) previous[j] = current[j]
        }
        return 1f - previous[b.length].toFloat() / maxOf(a.length, b.length)
    }

    private fun tokenSimilarity(a: String, b: String): Float {
        if (a == b) return 1f
        if (a.isBlank() || b.isBlank()) return 0f

        val first = a.split(' ')
        val second = b.split(' ')
        val previous = IntArray(second.size + 1) { it }
        val current = IntArray(second.size + 1)

        for (i in first.indices) {
            current[0] = i + 1
            for (j in second.indices) {
                val cost = if (first[i] == second[j]) 0 else 1
                current[j + 1] = minOf(
                    current[j] + 1,
                    previous[j + 1] + 1,
                    previous[j] + cost,
                )
            }
            for (j in previous.indices) previous[j] = current[j]
        }

        return 1f - previous[second.size].toFloat() / maxOf(first.size, second.size)
    }
}
