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

    fun combine(sherpaText: String, whisperText: String): Result {
        val sherpa = clean(sherpaText)
        val whisper = clean(whisperText)

        if (sherpa.isBlank() && whisper.isBlank()) {
            return Result(null, true, 0f, "Aucun moteur n'a reconnu la phrase.")
        }
        if (sherpa.isBlank()) {
            return Result(whisper, false, 0f, "Sherpa n'a pas fourni de résultat.")
        }
        if (whisper.isBlank()) {
            return Result(sherpa, false, 0f, "Whisper n'a pas fourni de résultat.")
        }

        val similarity = similarity(normalize(sherpa), normalize(whisper))
        return when {
            similarity >= 0.88f -> Result(
                chooseReadable(sherpa, whisper), false, similarity,
                "Les deux moteurs sont d'accord."
            )
            similarity >= 0.68f -> Result(
                null, true, similarity,
                "Les moteurs diffèrent sur certains mots : une répétition est nécessaire."
            )
            else -> Result(
                null, true, similarity,
                "Les deux moteurs donnent des phrases trop différentes."
            )
        }
    }

    private fun chooseReadable(a: String, b: String): String {
        // When hypotheses agree, prefer the more complete punctuation/casing without
        // automatically trusting a longer sentence.
        val aWords = a.trim().split(Regex("\\s+")).size
        val bWords = b.trim().split(Regex("\\s+")).size
        return if (bWords >= aWords) b else a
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
}
