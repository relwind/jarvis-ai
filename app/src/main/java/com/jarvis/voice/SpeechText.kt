package com.jarvis.voice

/** Prépare un texte pour la voix : Markdown retiré, symboles de maths lus en toutes lettres. */
object SpeechText {

    private val replacements = listOf(
        "km/h" to " kilomètres par heure ",
        "m/s" to " mètres par seconde ",
        "√" to " racine carrée de ",
        "²" to " au carré ",
        "³" to " au cube ",
        "×" to " fois ",
        "÷" to " divisé par ",
        "≤" to " inférieur ou égal à ",
        "≥" to " supérieur ou égal à ",
        "≠" to " différent de ",
        "≈" to " environ égal à ",
        "⇒" to " donc ",
        "→" to " donne ",
        "∞" to " l'infini ",
        "π" to " pi ",
        "Δ" to " delta ",
        "∑" to " somme ",
        "∫" to " intégrale ",
        "°C" to " degrés Celsius ",
        "°" to " degrés ",
        "%" to " pour cent ",
        "=" to " égale ",
        "+" to " plus ",
        "−" to " moins "
    )

    fun clean(input: String): String {
        var t = input
        t = t.replace(Regex("[*#`>~|]+"), " ").replace('_', ' ')
        // Nombre négatif (« x = -3 ») et soustraction (« 5 - 2 »).
        t = t.replace(Regex("(?<![\\p{L}\\d)])-(?=\\d)"), " moins ")
        t = t.replace(Regex("(?<=[\\d)x])\\s+-\\s+(?=[\\d(x])"), " moins ")
        t = t.replace(Regex("\\^\\s*(\\d+)"), " puissance $1 ")
        for ((symbol, words) in replacements) t = t.replace(symbol, words)
        t = t.replace(Regex("(\\d+)\\s*/\\s*(\\d+)"), "$1 sur $2")
        t = t.replace(Regex("(\\d)\\.(\\d)"), "$1,$2")
        t = t.replace(Regex("\\s*\\n+\\s*"), ". ")
        t = t.replace(Regex("\\s{2,}"), " ")
        return t.trim()
    }
}
