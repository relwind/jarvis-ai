package com.jarvis.voice

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Étape 1 : discuter avec Gemini par écrit et entendre la réponse à voix haute.
 * Le micro, le mode mains libres et le contrôle du téléphone viennent aux étapes suivantes.
 */
class MainActivity : Activity(), TextToSpeech.OnInitListener {

    private lateinit var statusText: TextView
    private lateinit var conversationText: TextView
    private lateinit var conversationScroll: ScrollView
    private lateinit var input: EditText
    private lateinit var sendButton: Button
    private lateinit var keyButton: Button
    private lateinit var stopVoiceButton: Button

    private var tts: TextToSpeech? = null
    @Volatile private var ttsReady = false
    @Volatile private var ttsMessage = "Voix en préparation…"

    private val worker = Executors.newSingleThreadExecutor()
    private val history = ArrayList<Pair<String, String>>() // ("user" | "model", texte)
    private var model: String? = null
    @Volatile private var destroyed = false
    @Volatile private var busy = false

    private val ink = Color.rgb(5, 10, 22)
    private val panel = Color.rgb(14, 24, 43)
    private val border = Color.rgb(38, 65, 94)
    private val cyan = Color.rgb(82, 205, 255)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        tts = TextToSpeech(this, this)
        buildUi()
        refreshKeyState()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun rounded(fill: Int, stroke: Int = border, radius: Int = 20) =
        GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dp(radius).toFloat()
            setStroke(dp(1), stroke)
        }

    private fun styledButton(label: String): Button = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 14f
        setTextColor(Color.WHITE)
        background = rounded(panel)
        minHeight = dp(46)
    }

    private fun buildUi() {
        statusText = TextView(this).apply {
            textSize = 13f
            setTextColor(cyan)
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = rounded(Color.rgb(10, 29, 48), Color.rgb(30, 83, 113), 16)
        }
        conversationText = TextView(this).apply {
            textSize = 16f
            setTextColor(Color.rgb(226, 237, 248))
            setPadding(dp(14), dp(12), dp(14), dp(12))
            setTextIsSelectable(true)
            text = "Bonjour, je suis JARVIS. Écris-moi un message : je te répondrai par écrit et à voix haute."
        }
        conversationScroll = ScrollView(this).apply {
            background = rounded(panel)
            addView(conversationText)
        }
        input = EditText(this).apply {
            hint = "Écris à JARVIS…"
            setHintTextColor(Color.rgb(126, 151, 179))
            setTextColor(Color.WHITE)
            textSize = 16f
            maxLines = 5
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            background = rounded(Color.rgb(11, 20, 37), Color.rgb(45, 76, 108), 22)
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        sendButton = styledButton("Envoyer").apply {
            background = rounded(Color.rgb(19, 112, 190), cyan, 20)
            setOnClickListener { onSend() }
        }
        keyButton = styledButton("Clé Gemini").apply { setOnClickListener { showKeyDialog() } }
        stopVoiceButton = styledButton("Couper la voix").apply { setOnClickListener { stopSpeaking() } }

        val title = TextView(this).apply {
            text = "JARVIS"
            textSize = 28f
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
        }
        val subtitle = TextView(this).apply {
            text = "ASSISTANT VOCAL — ÉTAPE 1"
            textSize = 10f
            setTextColor(cyan)
            setTypeface(null, Typeface.BOLD)
        }

        val toolsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(keyButton, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(View(this@MainActivity), LinearLayout.LayoutParams(dp(8), 1))
            addView(stopVoiceButton, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        val composer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(input, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(View(this@MainActivity), LinearLayout.LayoutParams(dp(8), 1))
            addView(sendButton, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(52)))
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ink)
            setPadding(dp(16), dp(24), dp(16), dp(16))
            addView(title)
            addView(subtitle)
            addView(View(this@MainActivity), LinearLayout.LayoutParams(1, dp(12)))
            addView(statusText)
            addView(View(this@MainActivity), LinearLayout.LayoutParams(1, dp(12)))
            addView(conversationScroll, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            ))
            addView(View(this@MainActivity), LinearLayout.LayoutParams(1, dp(10)))
            addView(toolsRow)
            addView(View(this@MainActivity), LinearLayout.LayoutParams(1, dp(10)))
            addView(composer)
        }
        setContentView(root)
    }

    private fun refreshKeyState() {
        if (GeminiKeyStore.has(this)) {
            keyButton.text = "Clé Gemini ✓"
            setStatus("Prêt. Écris un message à JARVIS.")
        } else {
            keyButton.text = "Ajouter la clé Gemini"
            setStatus("Ajoute d'abord ta clé Gemini (bouton en bas).")
        }
    }

    private fun setStatus(message: String) {
        statusText.text = message
    }

    private fun showKeyDialog() {
        val field = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            hint = "Colle ta clé API Gemini"
            setSingleLine(true)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(TextView(this@MainActivity).apply {
                textSize = 14f
                text = if (GeminiKeyStore.has(this@MainActivity)) {
                    "Une clé est déjà enregistrée, chiffrée sur ce téléphone. Colle une nouvelle clé seulement pour la remplacer."
                } else {
                    "Colle ta clé une seule fois. Elle est chiffrée avec le coffre-fort Android et n'est envoyée qu'à Google."
                }
            })
            addView(field)
        }
        AlertDialog.Builder(this)
            .setTitle("Clé Gemini")
            .setView(box)
            .setPositiveButton("Enregistrer") { _, _ ->
                val key = field.text.toString().trim()
                if (key.isNotEmpty()) {
                    runCatching { GeminiKeyStore.save(this, key) }
                        .onSuccess {
                            model = null
                            refreshKeyState()
                            setStatus("Clé enregistrée. Écris un message pour la tester.")
                        }
                        .onFailure { setStatus("Impossible d'enregistrer la clé : ${it.message}") }
                }
            }
            .setNeutralButton("Effacer") { _, _ ->
                GeminiKeyStore.clear(this)
                model = null
                refreshKeyState()
            }
            .setNegativeButton("Annuler", null)
            .show()
    }

    private fun onSend() {
        val message = input.text.toString().trim()
        if (message.isEmpty() || busy) return
        val key = GeminiKeyStore.read(this)
        if (key == null) {
            showKeyDialog()
            return
        }
        stopSpeaking()
        input.setText("")
        appendConversation("TOI : $message")
        history.add("user" to message)
        trimHistory()
        busy = true
        sendButton.isEnabled = false
        setStatus("JARVIS réfléchit…")
        val snapshot = ArrayList(history)

        worker.execute {
            val result = runCatching {
                val chosen = model ?: GeminiClient.pickModel(key).also { model = it }
                GeminiClient.generate(key, chosen, snapshot)
            }
            runOnUiThread {
                if (destroyed) return@runOnUiThread
                busy = false
                sendButton.isEnabled = true
                result.onSuccess { answer ->
                    history.add("model" to answer)
                    trimHistory()
                    appendConversation("JARVIS : $answer")
                    if (speak(answer)) {
                        setStatus("JARVIS te répond…")
                    } else {
                        setStatus(ttsMessage)
                    }
                }.onFailure { error ->
                    // Le message n'a pas reçu de réponse : on le retire pour garder l'historique cohérent.
                    if (history.lastOrNull()?.first == "user") history.removeAt(history.size - 1)
                    appendConversation("⚠ ${error.message ?: error.javaClass.simpleName}")
                    setStatus("Échec de la demande. Vérifie Internet et la clé Gemini.")
                }
            }
        }
    }

    private fun trimHistory() {
        while (history.size > 20) history.removeAt(0)
    }

    private fun appendConversation(line: String) {
        val current = conversationText.text.toString()
        conversationText.text = if (current.isBlank()) line else "$current\n\n$line"
        conversationScroll.post { conversationScroll.fullScroll(View.FOCUS_DOWN) }
    }

    // ---------- Voix ----------

    override fun onInit(status: Int) {
        val engine = tts
        if (status != TextToSpeech.SUCCESS || engine == null) {
            ttsMessage = "Le moteur vocal d'Android n'a pas démarré. Vérifie la synthèse vocale dans les réglages."
            return
        }
        when (engine.setLanguage(Locale.FRENCH)) {
            TextToSpeech.LANG_MISSING_DATA ->
                ttsMessage = "La voix française n'est pas installée. Installe-la dans Réglages > Synthèse vocale."
            TextToSpeech.LANG_NOT_SUPPORTED ->
                ttsMessage = "Le moteur vocal ne gère pas le français."
            else -> {
                ttsReady = true
                ttsMessage = "Voix française prête."
                engine.setSpeechRate(0.95f)
            }
        }
    }

    private fun speak(text: String): Boolean {
        val engine = tts
        if (!ttsReady || engine == null) return false
        val clean = text
            .replace(Regex("[*_#`>~]+"), "")
            .replace(Regex("\\s*\\n+\\s*"), ". ")
            .trim()
        if (clean.isEmpty()) return false
        return try {
            var first = true
            splitForSpeech(clean).forEachIndexed { index, chunk ->
                val mode = if (first) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
                first = false
                if (engine.speak(chunk, mode, null, "jarvis-$index") != TextToSpeech.SUCCESS) return false
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    /** Le moteur vocal refuse les textes trop longs : on découpe aux fins de phrases. */
    private fun splitForSpeech(text: String): List<String> {
        val limit = 500
        val chunks = ArrayList<String>()
        var current = StringBuilder()
        Regex("(?<=[.!?…])\\s+").split(text).forEach { sentence ->
            var part = sentence
            while (part.length > limit) {
                if (current.isNotEmpty()) { chunks.add(current.toString()); current = StringBuilder() }
                chunks.add(part.substring(0, limit))
                part = part.substring(limit)
            }
            if (current.length + part.length + 1 > limit && current.isNotEmpty()) {
                chunks.add(current.toString())
                current = StringBuilder()
            }
            if (current.isNotEmpty()) current.append(' ')
            current.append(part)
        }
        if (current.isNotEmpty()) chunks.add(current.toString())
        return chunks
    }

    private fun stopSpeaking() {
        try { tts?.stop() } catch (_: Exception) { }
    }

    override fun onDestroy() {
        destroyed = true
        worker.shutdownNow()
        try { tts?.stop(); tts?.shutdown() } catch (_: Exception) { }
        super.onDestroy()
    }
}
