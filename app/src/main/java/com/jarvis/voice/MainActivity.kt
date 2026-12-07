package com.jarvis.voice

import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Étape 1 : discuter avec Gemini par écrit et entendre la réponse à voix haute.
 * Le micro, le mode mains libres et le contrôle du téléphone viennent aux étapes suivantes.
 */
class MainActivity : Activity(), TextToSpeech.OnInitListener {

    private companion object {
        const val PREFS = "jarvis_chat"
        const val MAX_MESSAGES = 40
        val RATE_VALUES = floatArrayOf(0.8f, 0.95f, 1.15f)
        val RATE_LABELS = arrayOf("lente", "normale", "rapide")
    }

    // ----- Vues -----
    private lateinit var orb: View
    private lateinit var statusDot: View
    private lateinit var statusText: TextView
    private lateinit var chatContainer: LinearLayout
    private lateinit var chatScroll: ScrollView
    private lateinit var input: EditText
    private lateinit var sendButton: Button
    private lateinit var stopButton: Button
    private lateinit var emptyView: LinearLayout
    private var orbAnimator: ObjectAnimator? = null
    private var typingBubble: TextView? = null
    private var typingAnimator: ObjectAnimator? = null

    // ----- Voix -----
    private var tts: TextToSpeech? = null
    @Volatile private var ttsReady = false
    @Volatile private var ttsMessage = "La voix est en préparation."
    @Volatile private var lastUtterance = ""
    private var voiceOn = true
    private var rateIndex = 1

    // ----- Données -----
    private val worker = Executors.newSingleThreadExecutor()
    private val history = ArrayList<Pair<String, String>>() // ("user" | "model", texte)
    private var models: List<String>? = null
    @Volatile private var destroyed = false
    @Volatile private var busy = false

    // ----- Couleurs -----
    private val ink = Color.rgb(5, 10, 22)
    private val panel = Color.rgb(14, 24, 43)
    private val border = Color.rgb(38, 65, 94)
    private val cyan = Color.rgb(82, 205, 255)
    private val blue = Color.rgb(19, 112, 190)
    private val green = Color.rgb(105, 225, 180)
    private val warning = Color.rgb(255, 170, 90)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = ink
        window.navigationBarColor = ink
        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        voiceOn = prefs.getBoolean("voice_on", true)
        rateIndex = prefs.getInt("rate", 1).coerceIn(0, RATE_VALUES.size - 1)
        tts = TextToSpeech(this, this)
        buildUi()
        loadHistory()
        refreshReadyState()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun rounded(fill: Int, stroke: Int = border, radius: Int = 20) =
        GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dp(radius).toFloat()
            setStroke(dp(1), stroke)
        }

    private fun circle(fill: Int, stroke: Int = fill) =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(fill)
            setStroke(dp(1), stroke)
        }

    private fun spacer(width: Int, height: Int) = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(width, height)
    }

    // ---------- Interface ----------

    private fun buildUi() {
        // Pastille lumineuse « réacteur » à côté du titre.
        orb = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                gradientType = GradientDrawable.RADIAL_GRADIENT
                gradientRadius = dp(22).toFloat()
                colors = intArrayOf(Color.rgb(200, 240, 255), cyan, blue)
                setStroke(dp(2), cyan)
            }
        }
        val titleBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, 0, 0)
            addView(TextView(this@MainActivity).apply {
                text = "JARVIS"
                textSize = 24f
                setTextColor(Color.WHITE)
                setTypeface(null, Typeface.BOLD)
                letterSpacing = 0.08f
            })
            addView(TextView(this@MainActivity).apply {
                text = "TON ASSISTANT VOCAL"
                textSize = 10f
                setTextColor(cyan)
                setTypeface(null, Typeface.BOLD)
                letterSpacing = 0.12f
            })
        }
        val settingsButton = Button(this).apply {
            text = "⚙"
            textSize = 20f
            setTextColor(Color.WHITE)
            isAllCaps = false
            background = rounded(panel, border, 16)
            minWidth = dp(48)
            minHeight = dp(44)
            contentDescription = "Réglages"
            setOnClickListener { showSettings() }
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(orb, LinearLayout.LayoutParams(dp(44), dp(44)))
            addView(titleBox, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(settingsButton, LinearLayout.LayoutParams(dp(52), dp(46)))
        }

        statusDot = View(this).apply { background = circle(green) }
        statusText = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.rgb(200, 220, 240))
            setPadding(dp(8), 0, 0, 0)
        }
        val statusRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = rounded(Color.rgb(10, 24, 42), Color.rgb(30, 60, 90), 16)
            addView(statusDot, LinearLayout.LayoutParams(dp(9), dp(9)))
            addView(statusText, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }

        chatContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), dp(4), dp(4), dp(12))
        }
        chatScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(chatContainer)
        }
        buildEmptyView()

        input = EditText(this).apply {
            hint = "Écris à JARVIS…"
            setHintTextColor(Color.rgb(126, 151, 179))
            setTextColor(Color.WHITE)
            textSize = 16f
            maxLines = 5
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            background = rounded(Color.rgb(11, 20, 37), Color.rgb(45, 76, 108), 26)
            setPadding(dp(18), dp(12), dp(18), dp(12))
        }
        stopButton = Button(this).apply {
            text = "■"
            textSize = 18f
            setTextColor(Color.WHITE)
            isAllCaps = false
            background = circle(Color.rgb(120, 40, 50), Color.rgb(255, 120, 130))
            visibility = View.GONE
            contentDescription = "Couper la voix"
            setOnClickListener { stopSpeaking() }
        }
        sendButton = Button(this).apply {
            text = "↑"
            textSize = 22f
            setTextColor(Color.WHITE)
            isAllCaps = false
            background = circle(blue, cyan)
            contentDescription = "Envoyer"
            setOnClickListener { sendMessage(input.text.toString().trim()) }
        }
        val composer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(input, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(spacer(dp(8), 1))
            addView(stopButton, LinearLayout.LayoutParams(dp(48), dp(48)))
            addView(spacer(dp(6), 1))
            addView(sendButton, LinearLayout.LayoutParams(dp(52), dp(52)))
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ink)
            setPadding(dp(16), dp(20), dp(16), dp(14))
            addView(header)
            addView(spacer(1, dp(12)))
            addView(statusRow)
            addView(spacer(1, dp(8)))
            addView(chatScroll, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            ))
            addView(spacer(1, dp(8)))
            addView(composer)
        }
        setContentView(root)
    }

    /** Écran d'accueil avec des suggestions, affiché tant que la conversation est vide. */
    private fun buildEmptyView() {
        emptyView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(8), dp(28), dp(8), dp(8))
            addView(TextView(this@MainActivity).apply {
                text = "Bonjour, que puis-je faire pour toi ?"
                textSize = 20f
                setTextColor(Color.WHITE)
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
            })
            addView(TextView(this@MainActivity).apply {
                text = "Écris un message ou choisis une suggestion. Je te réponds par écrit et à voix haute."
                textSize = 14f
                setTextColor(Color.rgb(157, 180, 205))
                gravity = Gravity.CENTER
                setPadding(0, dp(8), 0, dp(18))
            })
            listOf(
                "Explique-moi une leçon simplement",
                "Aide-moi à résoudre un exercice",
                "Donne-moi un conseil pour mieux étudier"
            ).forEach { suggestion ->
                addView(Button(this@MainActivity).apply {
                    text = suggestion
                    isAllCaps = false
                    textSize = 14f
                    setTextColor(Color.WHITE)
                    background = rounded(panel, border, 18)
                    setOnClickListener { sendMessage(suggestion) }
                }, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(48)
                ).apply { topMargin = dp(8) })
            }
        }
    }

    private fun showEmptyViewIfNeeded() {
        if (history.isEmpty() && emptyView.parent == null) chatContainer.addView(emptyView)
    }

    private fun addBubble(role: String, text: String, isError: Boolean = false): TextView {
        (emptyView.parent as? ViewGroup)?.removeView(emptyView)
        val mine = role == "user"
        val bubble = TextView(this).apply {
            this.text = text
            textSize = 16f
            setTextColor(Color.WHITE)
            setTextIsSelectable(true)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            maxWidth = (resources.displayMetrics.widthPixels * 0.82f).toInt()
            background = when {
                isError -> rounded(Color.rgb(50, 28, 24), warning, 18)
                mine -> rounded(blue, cyan, 18)
                else -> rounded(panel, border, 18)
            }
        }
        val params = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = if (mine) Gravity.END else Gravity.START
            topMargin = dp(8)
        }
        chatContainer.addView(bubble, params)
        scrollToBottom()
        return bubble
    }

    private fun scrollToBottom() {
        chatScroll.post { chatScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun showTyping() {
        val bubble = addBubble("model", "●  ●  ●")
        typingBubble = bubble
        typingAnimator = ObjectAnimator.ofFloat(bubble, "alpha", 1f, 0.3f).apply {
            duration = 650
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            start()
        }
    }

    private fun hideTyping() {
        typingAnimator?.cancel()
        typingAnimator = null
        typingBubble?.let { (it.parent as? ViewGroup)?.removeView(it) }
        typingBubble = null
    }

    /** kind : "ready", "busy" ou "error". */
    private fun setState(kind: String, message: String) {
        statusText.text = message
        val color = when (kind) {
            "busy" -> cyan
            "error" -> warning
            else -> green
        }
        statusDot.background = circle(color)
        setOrbActive(kind == "busy")
    }

    private fun setOrbActive(active: Boolean) {
        if (active) {
            if (orbAnimator?.isRunning == true) return
            orbAnimator = ObjectAnimator.ofPropertyValuesHolder(
                orb,
                PropertyValuesHolder.ofFloat("scaleX", 1f, 1.14f),
                PropertyValuesHolder.ofFloat("scaleY", 1f, 1.14f)
            ).apply {
                duration = 700
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE
                start()
            }
        } else {
            orbAnimator?.cancel()
            orbAnimator = null
            orb.scaleX = 1f
            orb.scaleY = 1f
        }
    }

    private fun refreshReadyState() {
        if (GeminiKeyStore.has(this)) {
            setState("ready", "Prêt")
        } else {
            setState("error", "Ajoute ta clé Gemini dans les réglages ⚙")
        }
    }

    private fun hideKeyboard() {
        val manager = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        manager.hideSoftInputFromWindow(input.windowToken, 0)
    }

    // ---------- Réglages ----------

    private fun showSettings() {
        val items = arrayOf(
            if (GeminiKeyStore.has(this)) "Clé Gemini : enregistrée ✓" else "Clé Gemini : à ajouter",
            "Voix : " + (if (voiceOn) "activée" else "désactivée"),
            "Vitesse de la voix : ${RATE_LABELS[rateIndex]}",
            "Tester la voix",
            "Nouvelle conversation"
        )
        AlertDialog.Builder(this)
            .setTitle("Réglages de JARVIS")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> showKeyDialog()
                    1 -> {
                        voiceOn = !voiceOn
                        saveSettings()
                        if (!voiceOn) stopSpeaking()
                        setState("ready", if (voiceOn) "Voix activée" else "Voix désactivée")
                    }
                    2 -> {
                        rateIndex = (rateIndex + 1) % RATE_VALUES.size
                        saveSettings()
                        tts?.setSpeechRate(RATE_VALUES[rateIndex])
                        setState("ready", "Vitesse de la voix : ${RATE_LABELS[rateIndex]}")
                    }
                    3 -> testVoice()
                    4 -> newConversation()
                }
            }
            .setNegativeButton("Fermer", null)
            .show()
    }

    private fun saveSettings() {
        getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean("voice_on", voiceOn)
            .putInt("rate", rateIndex)
            .apply()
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
                            models = null
                            setState("ready", "Clé enregistrée. Écris un message pour la tester.")
                        }
                        .onFailure { setState("error", "Impossible d'enregistrer la clé : ${it.message}") }
                }
            }
            .setNeutralButton("Effacer") { _, _ ->
                GeminiKeyStore.clear(this)
                models = null
                refreshReadyState()
            }
            .setNegativeButton("Annuler", null)
            .show()
    }

    private fun newConversation() {
        stopSpeaking()
        history.clear()
        saveHistory()
        chatContainer.removeAllViews()
        showEmptyViewIfNeeded()
        refreshReadyState()
    }

    // ---------- Conversation ----------

    private fun sendMessage(message: String) {
        if (message.isBlank() || busy) return
        val key = GeminiKeyStore.read(this)
        if (key == null) {
            showKeyDialog()
            return
        }
        stopSpeaking()
        hideKeyboard()
        input.setText("")
        addBubble("user", message)
        history.add("user" to message)
        trimHistory()
        saveHistory()
        busy = true
        sendButton.isEnabled = false
        showTyping()
        setState("busy", "JARVIS réfléchit…")
        val snapshot = ArrayList(history)
        val knownModels = models

        worker.execute {
            val result = runCatching {
                val list = knownModels ?: GeminiClient.rankedModels(key)
                val reply = GeminiClient.generate(key, list, snapshot) { notice ->
                    runOnUiThread { if (!destroyed) setState("busy", notice) }
                }
                // Le modèle qui a répondu passe en premier pour la prochaine fois.
                list.sortedBy { if (it == reply.model) 0 else 1 } to reply
            }
            runOnUiThread {
                if (destroyed) return@runOnUiThread
                busy = false
                sendButton.isEnabled = true
                hideTyping()
                result.onSuccess { (list, reply) ->
                    models = list
                    history.add("model" to reply.text)
                    trimHistory()
                    saveHistory()
                    addBubble("model", reply.text)
                    if (voiceOn && speak(reply.text)) {
                        setState("busy", "JARVIS parle…")
                    } else if (voiceOn) {
                        setState("error", ttsMessage)
                    } else {
                        setState("ready", "Prêt")
                    }
                }.onFailure { error ->
                    // Sans réponse, on retire la question de l'historique et on la rend à l'utilisateur.
                    if (history.lastOrNull()?.first == "user") history.removeAt(history.size - 1)
                    saveHistory()
                    input.setText(message)
                    input.setSelection(input.text.length)
                    addBubble("model", error.message ?: error.javaClass.simpleName, isError = true)
                    setState("error", "Échec. Touche ↑ pour réessayer.")
                }
            }
        }
    }

    private fun trimHistory() {
        while (history.size > MAX_MESSAGES) history.removeAt(0)
    }

    private fun saveHistory() {
        val array = JSONArray()
        history.forEach { (role, text) ->
            array.put(JSONObject().put("r", role).put("t", text))
        }
        getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("history", array.toString())
            .apply()
    }

    private fun loadHistory() {
        val raw = getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("history", null)
        if (!raw.isNullOrEmpty()) {
            try {
                val array = JSONArray(raw)
                for (i in 0 until array.length()) {
                    val item = array.getJSONObject(i)
                    history.add(item.getString("r") to item.getString("t"))
                }
            } catch (_: Exception) {
                history.clear()
            }
        }
        history.forEach { (role, text) -> addBubble(role, text) }
        showEmptyViewIfNeeded()
    }

    // ---------- Voix ----------

    override fun onInit(status: Int) {
        val engine = tts
        if (status != TextToSpeech.SUCCESS || engine == null) {
            ttsMessage = "Le moteur vocal d'Android n'a pas démarré. Vérifie Réglages > Synthèse vocale."
            return
        }
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                runOnUiThread { if (!destroyed) stopButton.visibility = View.VISIBLE }
            }

            override fun onDone(utteranceId: String?) {
                if (utteranceId == lastUtterance) speechFinished()
            }

            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                speechFinished()
            }

            @Deprecated("Deprecated in Android")
            override fun onError(utteranceId: String?) {
                speechFinished()
            }
        })
        when (engine.setLanguage(Locale.FRENCH)) {
            TextToSpeech.LANG_MISSING_DATA ->
                ttsMessage = "La voix française n'est pas installée. Installe-la dans Réglages > Synthèse vocale."
            TextToSpeech.LANG_NOT_SUPPORTED ->
                ttsMessage = "Le moteur vocal ne gère pas le français."
            else -> {
                ttsReady = true
                ttsMessage = "Voix française prête."
                engine.setSpeechRate(RATE_VALUES[rateIndex])
            }
        }
    }

    private fun speechFinished() {
        runOnUiThread {
            if (destroyed) return@runOnUiThread
            stopButton.visibility = View.GONE
            if (!busy) setState("ready", "Prêt")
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
        val chunks = splitForSpeech(clean)
        lastUtterance = "jarvis-${chunks.size - 1}"
        return try {
            chunks.forEachIndexed { index, chunk ->
                val mode = if (index == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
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

    private fun testVoice() {
        if (!ttsReady) {
            setState("error", ttsMessage)
            return
        }
        if (!speak("Bonjour, je suis Jarvis. Ma voix française fonctionne correctement.")) {
            setState("error", ttsMessage)
        }
    }

    private fun stopSpeaking() {
        try { tts?.stop() } catch (_: Exception) { }
        stopButton.visibility = View.GONE
    }

    override fun onDestroy() {
        destroyed = true
        orbAnimator?.cancel()
        typingAnimator?.cancel()
        worker.shutdownNow()
        try { tts?.stop(); tts?.shutdown() } catch (_: Exception) { }
        super.onDestroy()
    }
}
