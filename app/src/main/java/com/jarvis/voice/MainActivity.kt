package com.jarvis.voice

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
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
 * Étape 4 : discuter avec Claude (ou Gemini) par écrit ou à la voix (écouteur Bluetooth compris).
 * Mains libres : JARVIS détecte la fin de ta phrase, répond à voix haute dès les premiers mots,
 * puis se remet à écouter. Le mode écran éteint viendra à l'étape suivante.
 */
class MainActivity : Activity(), TextToSpeech.OnInitListener {

    private companion object {
        const val PREFS = "jarvis_chat"
        const val MAX_MESSAGES = 40
        const val REQUEST_AUDIO = 2001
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
    private lateinit var cancelButton: Button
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
    private var handsFree = true
    private var utteranceCounter = 0
    private var streamQueued = 0       // nombre de caractères de la réponse déjà confiés à la voix
    private var streamActive = false   // une partie de la réponse a déjà été lancée à voix haute
    private var streamMuted = false    // l'utilisateur a coupé la voix pendant la réponse

    // ----- Enregistrement -----
    private lateinit var recorder: VoiceRecorder
    private var tone: ToneGenerator? = null
    private val uiHandler = Handler(Looper.getMainLooper())
    private var recording = false
    private var starting = false
    private var recordStartedAt = 0L
    private var lastAudio: ByteArray? = null // dictée à renvoyer si l'envoi a échoué
    private var loopActive = false  // mains libres : on se remet à écouter après chaque réponse
    private var emptyListens = 0
    private var inForeground = false
    private lateinit var btMic: BluetoothMic
    private var recognizer: SpeechRecognizer? = null
    private var sttMode = false        // l'écoute passe par la reconnaissance vocale d'Android
    private var sttSendNow = false     // l'utilisateur a touché ■ : on envoie ce qui a été compris
    private var sttRetries = 0
    private var partialText = ""
    private val dictation = StringBuilder()
    private var brain = "claude-fast"  // "claude-fast" | "claude-strong" | "gemini"
    private var ttsTriedDefault = false
    private val timerTick = object : Runnable {
        override fun run() {
            if (!recording || destroyed) return
            val seconds = ((SystemClock.elapsedRealtime() - recordStartedAt) / 1000).toInt()
            if (sttMode && !sttSendNow && seconds >= 180) {
                stopRecordingAndSend()
                return
            }
            val clock = "%d:%02d".format(Locale.FRANCE, seconds / 60, seconds % 60)
            val heard = (dictation.toString() + " " + partialText).trim()
            setStatusOnly(
                if (sttMode && heard.isNotEmpty()) "🎙 " + (if (heard.length > 70) "…" + heard.takeLast(70) else heard)
                else if (handsFree) "Je t'écoute… $clock — parle, j'envoie quand tu t'arrêtes"
                else "Je t'écoute… $clock — touche ■ quand tu as terminé"
            )
            uiHandler.postDelayed(this, 500)
        }
    }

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
    private val recordRed = Color.rgb(200, 50, 70)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = ink
        window.navigationBarColor = ink
        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        voiceOn = prefs.getBoolean("voice_on", true)
        rateIndex = prefs.getInt("rate", 1).coerceIn(0, RATE_VALUES.size - 1)
        handsFree = prefs.getBoolean("hands_free", true)
        brain = prefs.getString("brain", null)
            ?: if (!ClaudeKeyStore.has(this) && GeminiKeyStore.has(this)) "gemini" else "claude-fast"
        btMic = BluetoothMic(this)
        recorder = VoiceRecorder(this)
        recorder.onMaxReached = {
            runOnUiThread { if (!destroyed && recording) stopRecordingAndSend() }
        }
        recorder.onSilence = {
            runOnUiThread { if (!destroyed && recording) stopRecordingAndSend() }
        }
        recorder.onNoSpeech = {
            runOnUiThread { if (!destroyed && recording) noSpeechTimeout() }
        }
        tone = try { ToneGenerator(AudioManager.STREAM_MUSIC, 70) } catch (_: Exception) { null }
        createTts("com.google.android.tts")
        buildUi()
        loadHistory()
        refreshReadyState()
        refreshComposerButton()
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
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    refreshComposerButton()
                }
                override fun afterTextChanged(s: Editable?) = Unit
            })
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
        cancelButton = Button(this).apply {
            text = "✕"
            textSize = 18f
            setTextColor(Color.WHITE)
            isAllCaps = false
            background = circle(panel, border)
            visibility = View.GONE
            contentDescription = "Annuler la dictée"
            setOnClickListener { cancelRecording() }
        }
        sendButton = Button(this).apply {
            textSize = 22f
            setTextColor(Color.WHITE)
            isAllCaps = false
            setOnClickListener { onMainButton() }
        }
        val composer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(input, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(spacer(dp(8), 1))
            addView(stopButton, LinearLayout.LayoutParams(dp(48), dp(48)))
            addView(cancelButton, LinearLayout.LayoutParams(dp(48), dp(48)))
            addView(spacer(dp(6), 1))
            addView(sendButton, LinearLayout.LayoutParams(dp(56), dp(56)))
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
                text = "Touche le micro 🎙 et parle : je te réponds à voix haute, puis je t'écoute de nouveau. Tu peux aussi m'écrire."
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
                    setOnClickListener { sendText(suggestion) }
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
            "record" -> recordRed
            else -> green
        }
        statusDot.background = circle(color)
        setOrbActive(kind == "busy" || kind == "record")
    }

    private fun setStatusOnly(message: String) {
        statusText.text = message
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

    private fun isClaude() = brain != "gemini"

    private fun brainKey(): String? = if (isClaude()) ClaudeKeyStore.read(this) else GeminiKeyStore.read(this)

    private fun askBrainKey() = showKeyDialog(if (isClaude()) "claude" else "gemini")

    private fun brainLabel() = when (brain) {
        "claude-strong" -> "Claude puissant (Sonnet)"
        "gemini" -> "Gemini"
        else -> "Claude rapide (Haiku)"
    }

    private fun missingKeyMessage() =
        "Ajoute ta clé " + (if (isClaude()) "Claude" else "Gemini") + " dans les réglages ⚙"

    private fun refreshReadyState() {
        if (brainKey() != null) {
            setState("ready", "Prêt. Touche 🎙 pour parler ou écris un message.")
        } else {
            setState("error", missingKeyMessage())
        }
    }

    /** Le gros bouton rond change selon la situation : 🎙 parler, ↑ envoyer, ■ terminer, ↻ renvoyer. */
    private fun refreshComposerButton() {
        if (!::sendButton.isInitialized) return
        val hasText = input.text.toString().isNotBlank()
        when {
            recording -> {
                sendButton.text = "■"
                sendButton.background = circle(recordRed, Color.rgb(255, 130, 140))
                sendButton.contentDescription = "Terminer la dictée"
            }
            hasText -> {
                sendButton.text = "↑"
                sendButton.background = circle(blue, cyan)
                sendButton.contentDescription = "Envoyer"
            }
            lastAudio != null -> {
                sendButton.text = "↻"
                sendButton.background = circle(blue, cyan)
                sendButton.contentDescription = "Renvoyer la dictée"
            }
            else -> {
                sendButton.text = "🎙"
                sendButton.background = circle(blue, cyan)
                sendButton.contentDescription = "Parler à JARVIS"
            }
        }
        sendButton.isEnabled = recording || (!busy && !starting)
        cancelButton.visibility = if (recording) View.VISIBLE else View.GONE
        input.isEnabled = !recording
    }

    private fun hideKeyboard() {
        val manager = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        manager.hideSoftInputFromWindow(input.windowToken, 0)
    }

    private fun beep() {
        try { tone?.startTone(ToneGenerator.TONE_PROP_BEEP, 120) } catch (_: Exception) { }
    }

    // ---------- Réglages ----------

    private fun showSettings() {
        val items = arrayOf(
            if (ClaudeKeyStore.has(this)) "Clé Claude : enregistrée ✓" else "Clé Claude : à ajouter",
            if (GeminiKeyStore.has(this)) "Clé Gemini : enregistrée ✓" else "Clé Gemini : à ajouter",
            "Cerveau : " + brainLabel(),
            "Voix : " + (if (voiceOn) "activée" else "désactivée"),
            "Vitesse de la voix : ${RATE_LABELS[rateIndex]}",
            "Mains libres : " + (if (handsFree) "activé" else "désactivé"),
            "Tester la voix",
            "Nouvelle conversation"
        )
        AlertDialog.Builder(this)
            .setTitle("Réglages de JARVIS")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> showKeyDialog("claude")
                    1 -> showKeyDialog("gemini")
                    2 -> {
                        brain = when (brain) {
                            "claude-fast" -> "claude-strong"
                            "claude-strong" -> "gemini"
                            else -> "claude-fast"
                        }
                        saveSettings()
                        if (brainKey() == null) setState("error", missingKeyMessage())
                        else setState("ready", "Cerveau : " + brainLabel())
                    }
                    3 -> {
                        voiceOn = !voiceOn
                        saveSettings()
                        if (!voiceOn) stopSpeaking()
                        setState("ready", if (voiceOn) "Voix activée" else "Voix désactivée")
                    }
                    4 -> {
                        rateIndex = (rateIndex + 1) % RATE_VALUES.size
                        saveSettings()
                        tts?.setSpeechRate(RATE_VALUES[rateIndex])
                        setState("ready", "Vitesse de la voix : ${RATE_LABELS[rateIndex]}")
                    }
                    5 -> {
                        handsFree = !handsFree
                        if (!handsFree) loopActive = false
                        saveSettings()
                        setState(
                            "ready",
                            if (handsFree) "Mains libres activé : je détecte la fin de ta phrase."
                            else "Mains libres désactivé : touche ■ pour envoyer."
                        )
                    }
                    6 -> testVoice()
                    7 -> newConversation()
                }
            }
            .setNegativeButton("Fermer", null)
            .show()
    }

    private fun saveSettings() {
        getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean("voice_on", voiceOn)
            .putInt("rate", rateIndex)
            .putBoolean("hands_free", handsFree)
            .putString("brain", brain)
            .apply()
    }

    /** kind : "claude" ou "gemini". */
    private fun showKeyDialog(kind: String) {
        val claude = kind == "claude"
        val name = if (claude) "Claude" else "Gemini"
        val has = if (claude) ClaudeKeyStore.has(this) else GeminiKeyStore.has(this)
        val field = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            hint = "Colle ta clé API $name"
            setSingleLine(true)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(TextView(this@MainActivity).apply {
                textSize = 14f
                text = if (has) {
                    "Une clé est déjà enregistrée, chiffrée sur ce téléphone. Colle une nouvelle clé seulement pour la remplacer."
                } else if (claude) {
                    "Crée-la sur console.anthropic.com (compte API avec un peu de crédit). Elle est chiffrée avec le coffre-fort Android et n'est envoyée qu'à Anthropic."
                } else {
                    "Colle ta clé une seule fois. Elle est chiffrée avec le coffre-fort Android et n'est envoyée qu'à Google."
                }
            })
            addView(field)
        }
        AlertDialog.Builder(this)
            .setTitle("Clé $name")
            .setView(box)
            .setPositiveButton("Enregistrer") { _, _ ->
                val key = field.text.toString().trim()
                if (key.isNotEmpty()) {
                    runCatching {
                        if (claude) ClaudeKeyStore.save(this, key) else GeminiKeyStore.save(this, key)
                    }
                        .onSuccess {
                            models = null
                            if (claude && brain == "gemini") {
                                brain = "claude-fast"
                                saveSettings()
                            }
                            setState("ready", "Clé $name enregistrée. Touche 🎙 ou écris un message pour la tester.")
                        }
                        .onFailure { setState("error", "Impossible d'enregistrer la clé : ${it.message}") }
                }
            }
            .setNeutralButton("Effacer") { _, _ ->
                if (claude) ClaudeKeyStore.clear(this) else GeminiKeyStore.clear(this)
                models = null
                refreshReadyState()
            }
            .setNegativeButton("Annuler", null)
            .show()
    }

    private fun newConversation() {
        loopActive = false
        stopSpeaking()
        lastAudio = null
        history.clear()
        saveHistory()
        chatContainer.removeAllViews()
        showEmptyViewIfNeeded()
        refreshReadyState()
        refreshComposerButton()
    }

    // ---------- Bouton principal et dictée ----------

    private fun onMainButton() {
        val hasText = input.text.toString().isNotBlank()
        when {
            recording -> stopRecordingAndSend()
            hasText -> sendText(input.text.toString().trim())
            lastAudio != null -> {
                val audio = lastAudio
                if (audio != null && !busy) {
                    val bubble = addBubble("user", "🎙 Dictée renvoyée…")
                    startRequest(bubble, null, audio)
                }
            }
            else -> beginRecording()
        }
    }

    private fun beginRecording() {
        if (recording || starting || busy) return
        val sttAvailable = SpeechRecognizer.isRecognitionAvailable(this)
        if (sttAvailable) {
            if (brainKey() == null) {
                askBrainKey()
                return
            }
        } else if (GeminiKeyStore.read(this) == null) {
            showKeyDialog("gemini")
            setState("error", "La reconnaissance vocale d'Android manque : j'utilise Gemini, ajoute sa clé.")
            return
        }
        val needed = ArrayList<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= 31 &&
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        if (needed.isNotEmpty()) {
            requestPermissions(needed.toTypedArray(), REQUEST_AUDIO)
            return
        }
        stopSpeaking()
        hideKeyboard()
        starting = true
        setState("busy", "Connexion du micro…")
        refreshComposerButton()

        if (sttAvailable) {
            sttMode = true
            sttSendNow = false
            sttRetries = 0
            partialText = ""
            dictation.setLength(0)
            worker.execute {
                btMic.connect()
                runOnUiThread {
                    if (destroyed) {
                        btMic.release()
                        return@runOnUiThread
                    }
                    starting = false
                    loopActive = handsFree
                    recording = true
                    recordStartedAt = SystemClock.elapsedRealtime()
                    setState("record", "Je t'écoute…")
                    beep()
                    uiHandler.post(timerTick)
                    refreshComposerButton()
                    uiHandler.postDelayed({ startRecognizer() }, 300)
                }
            }
            return
        }

        sttMode = false
        recorder.autoStop = handsFree
        worker.execute {
            val error = recorder.start()
            runOnUiThread {
                if (destroyed) {
                    recorder.cancel()
                    return@runOnUiThread
                }
                starting = false
                if (error != null) {
                    loopActive = false
                    setState("error", error)
                } else {
                    loopActive = handsFree
                    recording = true
                    recordStartedAt = SystemClock.elapsedRealtime()
                    setState("record", "Je t'écoute…")
                    beep()
                    uiHandler.post(timerTick)
                }
                refreshComposerButton()
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_AUDIO) return
        val micIndex = permissions.indexOf(Manifest.permission.RECORD_AUDIO)
        val micGranted = micIndex < 0 || grantResults.getOrNull(micIndex) == PackageManager.PERMISSION_GRANTED
        if (micGranted && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            beginRecording()
        } else {
            setState("error", "Autorise le micro dans les réglages d'Android pour parler à JARVIS.")
        }
    }

    private fun stopRecordingAndSend() {
        if (!recording) return
        if (sttMode) {
            // Reconnaissance d'Android : on lui demande de conclure, puis on envoie ce qu'elle a compris.
            if (sttSendNow) return
            sttSendNow = true
            beep()
            setState("busy", "Je termine…")
            try { recognizer?.stopListening() } catch (_: Exception) { }
            uiHandler.postDelayed({
                if (recording && sttSendNow && !destroyed) {
                    appendPartial()
                    if (dictation.isBlank()) sttGiveUp("Je n'ai rien compris. Touche 🎙 et réessaie.", false)
                    else finishDictation()
                }
            }, 2500)
            return
        }
        recording = false
        uiHandler.removeCallbacks(timerTick)
        busy = true
        beep()
        setState("busy", "Fin de la dictée…")
        refreshComposerButton()
        worker.execute {
            val wav = recorder.stop()
            runOnUiThread {
                if (destroyed) return@runOnUiThread
                if (wav == null) {
                    busy = false
                    setState("error", "Dictée trop courte. Touche 🎙 et réessaie.")
                    refreshComposerButton()
                } else {
                    val bubble = addBubble("user", "🎙 Dictée envoyée…")
                    startRequest(bubble, null, wav)
                }
            }
        }
    }

    /** Mains libres : personne n'a parlé pendant 10 secondes, on arrête d'écouter. */
    private fun noSpeechTimeout() {
        if (!recording) return
        recording = false
        loopActive = false
        uiHandler.removeCallbacks(timerTick)
        worker.execute { recorder.cancel() }
        setState("ready", "Je n'ai rien entendu. Touche 🎙 pour reprendre.")
        refreshComposerButton()
    }

    private fun cancelRecording() {
        if (!recording) return
        loopActive = false
        recording = false
        sttMode = false
        sttSendNow = false
        dictation.setLength(0)
        partialText = ""
        stopRecognizerQuiet()
        btMic.release()
        uiHandler.removeCallbacks(timerTick)
        worker.execute { recorder.cancel() }
        setState("ready", "Dictée annulée.")
        refreshComposerButton()
    }

    // ---------- Conversation ----------

    private fun sendText(message: String) {
        if (message.isBlank() || busy || recording) return
        if (brainKey() == null) {
            askBrainKey()
            return
        }
        loopActive = false
        stopSpeaking()
        hideKeyboard()
        input.setText("")
        lastAudio = null
        addBubble("user", message)
        history.add("user" to message)
        trimHistory()
        saveHistory()
        startRequest(null, message, null)
    }

    /**
     * Envoie la conversation au cerveau choisi, avec une dictée audio en plus si [audio] n'est pas nul
     * (seulement quand la reconnaissance vocale d'Android manque : c'est alors Gemini qui écoute).
     * [typedText] sert à rendre le message à l'utilisateur en cas d'échec d'un envoi écrit.
     */
    private fun startRequest(audioBubble: TextView?, typedText: String?, audio: ByteArray?) {
        val useClaude = audio == null && isClaude()
        val key = if (useClaude) ClaudeKeyStore.read(this) else GeminiKeyStore.read(this)
        if (key == null) {
            busy = false
            showKeyDialog(if (useClaude) "claude" else "gemini")
            refreshComposerButton()
            return
        }
        busy = true
        showTyping()
        setState("busy", if (audio != null) "JARVIS écoute ta dictée…" else "JARVIS réfléchit…")
        refreshComposerButton()
        val snapshot = ArrayList(history)
        val knownModels = models
        streamQueued = 0
        streamActive = false
        streamMuted = false
        val isAudio = audio != null

        worker.execute {
            val result = runCatching {
                if (useClaude) {
                    val model = if (brain == "claude-strong") ClaudeClient.MODEL_STRONG else ClaudeClient.MODEL_FAST
                    val reply = ClaudeClient.generate(
                        key, model, snapshot,
                        onPartial = { soFar ->
                            runOnUiThread { if (!destroyed) speakStreaming(soFar, false, false) }
                        }
                    ) { notice ->
                        runOnUiThread { if (!destroyed) setState("busy", notice) }
                    }
                    emptyList<String>() to reply
                } else {
                    val list = knownModels ?: GeminiClient.rankedModels(key)
                    val reply = GeminiClient.generate(
                        key, list, snapshot, audio,
                        onPartial = { soFar ->
                            runOnUiThread { if (!destroyed) speakStreaming(soFar, isAudio, false) }
                        }
                    ) { notice ->
                        runOnUiThread { if (!destroyed) setState("busy", notice) }
                    }
                    // Le modèle qui a répondu passe en premier pour la prochaine fois.
                    list.sortedBy { if (it == reply.model) 0 else 1 } to reply
                }
            }
            runOnUiThread {
                if (destroyed) return@runOnUiThread
                busy = false
                hideTyping()
                result.onSuccess { (list, reply) ->
                    if (!useClaude) models = list
                    var answer = reply.text
                    if (audio != null) {
                        val parsed = parseVoiceReply(reply.text)
                        audioBubble?.text = "🎙 " + parsed.first
                        history.add("user" to parsed.first)
                        answer = parsed.second
                        lastAudio = null
                        if (parsed.first.contains("inaudible", ignoreCase = true)) emptyListens++ else emptyListens = 0
                        if (emptyListens >= 2) loopActive = false
                    }
                    history.add("model" to answer)
                    trimHistory()
                    saveHistory()
                    addBubble("model", answer)
                    if (voiceOn) speakStreaming(reply.text, isAudio, true)
                    if (voiceOn && streamActive) {
                        setState("busy", "JARVIS te répond…")
                        // Si tout a déjà été lu pendant l'écriture, on n'attend pas une fin qui ne viendra pas.
                        uiHandler.postDelayed({ speechFinished() }, 600)
                    } else if (voiceOn && !streamMuted) {
                        loopActive = false
                        setState("error", ttsMessage)
                    } else {
                        setState("ready", "Prêt")
                        scheduleListening()
                    }
                }.onFailure { error ->
                    if (audio != null) {
                        // On garde la dictée pour pouvoir la renvoyer d'un geste (bouton ↻).
                        lastAudio = audio
                        loopActive = false
                        audioBubble?.text = "🎙 Dictée non envoyée"
                        setState("error", "Échec. Touche ↻ pour renvoyer ta dictée.")
                    } else {
                        loopActive = false
                        // Sans réponse, on retire la question de l'historique et on la rend à l'utilisateur.
                        if (history.lastOrNull()?.first == "user") history.removeAt(history.size - 1)
                        saveHistory()
                        if (typedText != null) {
                            input.setText(typedText)
                            input.setSelection(input.text.length)
                        }
                        setState("error", "Échec. Touche ↑ pour réessayer.")
                    }
                    addBubble("model", error.message ?: error.javaClass.simpleName, isError = true)
                }
                refreshComposerButton()
            }
        }
    }

    /** Sépare « TRANSCRIPTION : … REPONSE : … » renvoyé par Gemini pour une dictée. */
    private fun parseVoiceReply(text: String): Pair<String, String> {
        val match = Regex("(?s)TRANSCRIPTION\\s*:\\s*(.*?)\\s*R[ÉE]PONSE\\s*:\\s*(.*)").find(text.trim())
        if (match != null) {
            val spoken = match.groupValues[1].trim().ifEmpty { "(dictée vocale)" }
            val answer = match.groupValues[2].trim().ifEmpty { text.trim() }
            return spoken to answer
        }
        return "(dictée vocale)" to text.trim()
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

    // ---------- Reconnaissance vocale d'Android ----------

    private val sttListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) = Unit
        override fun onBeginningOfSpeech() = Unit
        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() = Unit
        override fun onEvent(eventType: Int, params: Bundle?) = Unit

        override fun onPartialResults(partialResults: Bundle?) {
            val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull().orEmpty()
            if (text.isNotBlank()) partialText = text
        }

        override fun onResults(results: Bundle?) {
            if (!recording || destroyed || !sttMode) return
            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull().orEmpty().trim()
            partialText = ""
            if (text.isNotEmpty()) {
                if (dictation.isNotEmpty()) dictation.append(' ')
                dictation.append(text)
            }
            if (handsFree || sttSendNow) {
                if (dictation.isBlank()) sttGiveUp("Je n'ai rien compris. Touche 🎙 et réessaie.", false)
                else finishDictation()
            } else {
                restartRecognizerSoon()
            }
        }

        override fun onError(error: Int) {
            if (!recording || destroyed || !sttMode) return
            when (error) {
                SpeechRecognizer.ERROR_CLIENT -> Unit
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                    appendPartial()
                    if (handsFree || sttSendNow) {
                        if (dictation.isBlank()) sttGiveUp("Je n'ai rien entendu. Touche 🎙 pour reprendre.", false)
                        else finishDictation()
                    } else {
                        restartRecognizerSoon()
                    }
                }
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                    if (sttRetries < 3) {
                        sttRetries++
                        restartRecognizerSoon()
                    } else {
                        sttGiveUp("La reconnaissance vocale est occupée. Réessaie dans un instant.", true)
                    }
                }
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                    sttGiveUp("Autorise le micro dans les réglages d'Android pour parler à JARVIS.", true)
                SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT, SpeechRecognizer.ERROR_SERVER ->
                    sttGiveUp("La reconnaissance vocale de Google a besoin d'Internet. Vérifie ta connexion.", true)
                else -> sttGiveUp("La reconnaissance vocale a échoué (code $error).", true)
            }
        }
    }

    private fun appendPartial() {
        if (partialText.isNotBlank()) {
            if (dictation.isNotEmpty()) dictation.append(' ')
            dictation.append(partialText)
        }
        partialText = ""
    }

    private fun startRecognizer() {
        if (!recording || destroyed || !sttMode) return
        stopRecognizerQuiet()
        try {
            val rec = SpeechRecognizer.createSpeechRecognizer(this)
            rec.setRecognitionListener(sttListener)
            recognizer = rec
            partialText = ""
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "fr-FR")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1800L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
                putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            }
            rec.startListening(intent)
        } catch (_: Exception) {
            sttGiveUp("Impossible de démarrer la reconnaissance vocale d'Android.", true)
        }
    }

    private fun restartRecognizerSoon() {
        uiHandler.postDelayed({
            if (recording && !destroyed && sttMode && !sttSendNow) startRecognizer()
        }, 250)
    }

    private fun stopRecognizerQuiet() {
        val rec = recognizer
        recognizer = null
        if (rec != null) {
            try { rec.cancel() } catch (_: Exception) { }
            try { rec.destroy() } catch (_: Exception) { }
        }
    }

    /** On arrête d'écouter sans rien envoyer. */
    private fun sttGiveUp(message: String, isError: Boolean) {
        recording = false
        sttMode = false
        sttSendNow = false
        loopActive = false
        uiHandler.removeCallbacks(timerTick)
        stopRecognizerQuiet()
        btMic.release()
        dictation.setLength(0)
        partialText = ""
        setState(if (isError) "error" else "ready", message)
        refreshComposerButton()
    }

    /** La phrase est terminée : on rend le micro et on l'envoie au cerveau. */
    private fun finishDictation() {
        val said = dictation.toString().trim()
        recording = false
        sttMode = false
        sttSendNow = false
        uiHandler.removeCallbacks(timerTick)
        stopRecognizerQuiet()
        btMic.release()
        dictation.setLength(0)
        partialText = ""
        if (said.isEmpty()) {
            loopActive = false
            setState("ready", "Je n'ai rien compris. Touche 🎙 et réessaie.")
            refreshComposerButton()
            return
        }
        beep()
        addBubble("user", "🎙 $said")
        history.add("user" to said)
        trimHistory()
        saveHistory()
        startRequest(null, said, null)
    }

    // ---------- Voix de JARVIS ----------

    /** Essaie d'abord la voix de Google (plus naturelle), puis celle du téléphone. */
    private fun createTts(engineName: String?) {
        ttsReady = false
        tts = if (engineName == null) TextToSpeech(this, this) else TextToSpeech(this, this, engineName)
    }

    private fun pickBestVoice(engine: TextToSpeech) {
        try {
            val best = engine.voices
                ?.filter { it.locale.language == "fr" && it.features?.contains("notInstalled") != true }
                ?.maxByOrNull {
                    it.quality + (if (it.locale.country == "FR") 10 else 0) -
                        (if (it.isNetworkConnectionRequired) 150 else 0)
                }
            if (best != null) engine.voice = best
        } catch (_: Exception) { }
    }

    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS && !ttsTriedDefault) {
            ttsTriedDefault = true
            uiHandler.post {
                if (destroyed) return@post
                try { tts?.shutdown() } catch (_: Exception) { }
                createTts(null)
            }
            return
        }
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
                pickBestVoice(engine)
            }
        }
    }

    private fun speechFinished() {
        runOnUiThread {
            if (destroyed) return@runOnUiThread
            if (try { tts?.isSpeaking == true } catch (_: Exception) { false }) return@runOnUiThread
            stopButton.visibility = View.GONE
            if (!busy && !recording && !starting) {
                refreshReadyState()
                scheduleListening()
            }
        }
    }

    /** Mains libres : après la réponse, JARVIS se remet à écouter tout seul. */
    private fun scheduleListening() {
        if (!loopActive || !handsFree || destroyed) return
        uiHandler.postDelayed({
            val speaking = try { tts?.isSpeaking == true } catch (_: Exception) { false }
            if (loopActive && handsFree && inForeground && !destroyed && !busy && !recording && !starting && !speaking) {
                beginRecording()
            }
        }, 700)
    }

    /** Texte de la réponse dans ce que Gemini a écrit jusqu'ici (après « REPONSE : » pour une dictée). */
    private fun answerPart(text: String, audio: Boolean, final: Boolean): String? {
        if (!audio) return text
        val marker = Regex("R[ÉE]PONSE\\s*:\\s*").find(text)
        if (marker != null) return text.substring(marker.range.last + 1)
        return if (final) text else null
    }

    /** Lance à voix haute chaque phrase complète dès qu'elle arrive, sans attendre la fin de la réponse. */
    private fun speakStreaming(full: String, audio: Boolean, final: Boolean) {
        if (!voiceOn || !ttsReady || streamMuted) return
        val answer = answerPart(full, audio, final) ?: return
        if (answer.length < streamQueued) return
        val pending = answer.substring(streamQueued)
        val cut = if (final) pending.length else {
            val last = Regex("[.!?…]\\s|\\n").findAll(pending).lastOrNull()
            if (last == null) 0 else last.range.first + 1
        }
        if (cut <= 0) return
        val piece = pending.substring(0, cut)
        streamQueued += cut
        if (queueSpeech(piece, !streamActive)) streamActive = true
    }

    private fun speak(text: String): Boolean = queueSpeech(text, true)

    private fun queueSpeech(text: String, flush: Boolean): Boolean {
        val engine = tts
        if (!ttsReady || engine == null) return false
        val clean = SpeechText.clean(text)
        if (clean.isEmpty()) return false
        val chunks = splitForSpeech(clean)
        return try {
            chunks.forEachIndexed { index, chunk ->
                val mode = if (flush && index == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
                utteranceCounter++
                val id = "jarvis-$utteranceCounter"
                lastUtterance = id
                if (engine.speak(chunk, mode, null, id) != TextToSpeech.SUCCESS) return false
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
        if (busy) streamMuted = true
        try { tts?.stop() } catch (_: Exception) { }
        stopButton.visibility = View.GONE
    }

    // ---------- Cycle de vie ----------

    override fun onResume() {
        super.onResume()
        inForeground = true
    }

    override fun onPause() {
        // Tant que le mode écran éteint n'existe pas, le micro est rendu quand on quitte l'écran.
        inForeground = false
        loopActive = false
        if (recording) cancelRecording()
        super.onPause()
    }

    override fun onDestroy() {
        destroyed = true
        uiHandler.removeCallbacks(timerTick)
        orbAnimator?.cancel()
        typingAnimator?.cancel()
        recorder.onMaxReached = null
        recorder.onSilence = null
        recorder.onNoSpeech = null
        stopRecognizerQuiet()
        btMic.release()
        worker.execute { recorder.cancel() }
        worker.shutdown()
        try { tone?.release() } catch (_: Exception) { }
        try { tts?.stop(); tts?.shutdown() } catch (_: Exception) { }
        super.onDestroy()
    }
}
