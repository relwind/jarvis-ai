package com.jarvis.assistant

import android.Manifest
import android.animation.ValueAnimator
import android.app.Activity
import android.app.AlertDialog
import android.app.ActivityManager
import android.graphics.Color
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Build
import android.os.StatFs
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.text.InputType
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject
import com.jarvis.assistant.ai.GeminiChatEngine
import com.jarvis.assistant.skills.JarvisSkillRegistry
import com.jarvis.assistant.skills.LocalSkillExecutor
import com.jarvis.assistant.voice.asr.AsrModelInstaller
import org.vosk.LibVosk
import org.vosk.LogLevel
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.RecognitionListener
import org.vosk.android.SpeechService
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.text.Normalizer
import java.util.Locale
import java.util.zip.ZipInputStream

class MainActivity : Activity(), TextToSpeech.OnInitListener {
    companion object {
        private const val AUDIO_PERMISSION_REQUEST = 1001
        private const val LOCAL_MODEL_REQUEST = 1002
        private const val LOCAL_MODEL_NAME = "jarvis-model.gguf"
        private const val MODEL_NAME = "vosk-model-small-fr-0.22"
        private const val MODEL_URL = "https://alphacephei.com/vosk/models/vosk-model-small-fr-0.22.zip"
        private const val SAMPLE_RATE = 16000.0f
    }

    private lateinit var statusText: TextView
    private lateinit var transcriptText: TextView
    private lateinit var deviceInfoText: TextView
    private lateinit var dictationButton: Button
    private lateinit var messageInput: EditText
    private lateinit var sendMessageButton: Button
    private lateinit var settingsButton: Button
    private lateinit var wakeButton: Button
    private lateinit var catalogButton: Button
    private lateinit var onlineAiButton: Button
    private lateinit var geminiTestButton: Button
    private lateinit var localModelButton: Button
    private lateinit var asrModelsButton: Button
    private lateinit var accessibilityButton: Button
    private lateinit var ttsTestButton: Button
    private lateinit var geminiEngine: GeminiChatEngine
    private var geminiVerified = false
    @Volatile private var ttsReady = false
    private var ttsStatusMessage = "Voix française en préparation…"
    private lateinit var catalogText: TextView
    private var remoteSkills: List<SupabaseSkillCatalog.SkillSummary> = emptyList()
    private var model: Model? = null
    private var speechService: SpeechService? = null
    private var activeRecognizer: Recognizer? = null
    private var textToSpeech: TextToSpeech? = null
    @Volatile private var wakeModeEnabled = false
    @Volatile private var wakeEnabled = false
    @Volatile private var wakeAwaitingCommand = false
    @Volatile private var conversationMode = false
    private val conversationHandler = Handler(Looper.getMainLooper())
    private var turnSilenceRunnable: Runnable? = null
    private var orbAnimator: ValueAnimator? = null
    private var stopReceiverRegistered = false
    private val stopSessionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != VoiceSessionService.ACTION_STOP_SESSION) return
            runOnUiThread {
                if (destroyed) return@runOnUiThread
                wakeEnabled = false
                wakeAwaitingCommand = false
                conversationMode = false
                cancelTurnSilenceTimer()
                try { textToSpeech?.stop() } catch (_: Exception) { }
                wakeButton.isEnabled = true
                wakeButton.text = if (wakeModeEnabled) "RÉACTIVATION…" else "ACTIVER LA VEILLE VOCALE"
                refreshComposerAction()
                setOrbState("idle")
                statusText.text = "Conversation terminée."
                // Le service reprend lui-même l'écoute locale après « Jarvis, dors ».

            }
        }
    }
    private val voiceEventReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != VoiceSessionService.ACTION_EVENT || destroyed) return
            val type = intent.getStringExtra(VoiceSessionService.EXTRA_TYPE).orEmpty()
            val message = intent.getStringExtra(VoiceSessionService.EXTRA_MESSAGE).orEmpty()
            runOnUiThread {
                if (destroyed) return@runOnUiThread
                when (type) {
                    VoiceSessionService.EVENT_STATUS -> {
                        statusText.text = message
                        setOrbState(
                            if (message.contains("écoute", true)) "listening"
                            else if (message.contains("connexion", true) ||
                                message.contains("initialisation", true)) "thinking"
                            else "speaking"
                        )
                        if (VoiceSessionService.isRunning) {
                            wakeButton.isEnabled = true
                            wakeButton.text = "FERMER LA CONVERSATION"
                        }
                    }
                    VoiceSessionService.EVENT_INTERIM_INPUT -> {
                        statusText.text = "Je t'écoute : $message"
                    }
                    VoiceSessionService.EVENT_INPUT -> {
                        transcriptText.append("\\nTOI : $message")
                        statusText.text = "JARVIS t'écoute. Parle naturellement."
                    }
                    VoiceSessionService.EVENT_OUTPUT -> transcriptText.append("\\nJARVIS : $message")
                    VoiceSessionService.EVENT_TURN -> setOrbState("listening")
                    VoiceSessionService.EVENT_ERROR -> {
                        statusText.text = message
                        refreshComposerAction()
                        setOrbState("idle")
                        wakeButton.isEnabled = true
                        wakeButton.text = "RÉESSAYER JARVIS"
                    }
                }
            }
        }
    }
    private var pendingWakeStart = false
    private var pendingDirectVoiceStart = false
    private var voiceRestartAttempts = 0
    private var discardCurrentTurn = false
    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val localAiWorker = java.util.concurrent.Executors.newSingleThreadExecutor()
    // Mémoire locale temporaire du chat écrit, séparée du moteur vocal.
    private val localChatHistory = ArrayList<Pair<String, String>>()
    private val localChatHistoryLock = Any()
    private val maxLocalChatTurns = 4
    // L'arrêt audio ne doit jamais attendre un téléchargement ou une requête réseau.
    private val audioStopExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val transcript = StringBuilder()
    @Volatile private var destroyed = false
    private var finishPhraseDetected = false
    @Volatile private var stopRequested = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val stopFilter = IntentFilter(VoiceSessionService.ACTION_STOP_SESSION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(stopSessionReceiver, stopFilter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(stopSessionReceiver, stopFilter)
        }
        val eventFilter = IntentFilter(VoiceSessionService.ACTION_EVENT)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(voiceEventReceiver, eventFilter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(voiceEventReceiver, eventFilter)
        }
        stopReceiverRegistered = true
        textToSpeech = TextToSpeech(this, this)
        geminiEngine = GeminiChatEngine({ GeminiKeyStore.read(this) })
        val density = resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()
        val ink = Color.rgb(5, 10, 22)
        val panel = Color.rgb(14, 24, 43)
        val border = Color.rgb(38, 65, 94)
        val cyan = Color.rgb(82, 205, 255)
        val muted = Color.rgb(157, 180, 205)
        fun rounded(fill: Int, stroke: Int = border, radius: Int = 22) =
            android.graphics.drawable.GradientDrawable().apply {
                setColor(fill)
                cornerRadius = dp(radius).toFloat()
                setStroke(dp(1), stroke)
            }
        fun label(text: String, size: Float, color: Int, bold: Boolean = false) =
            TextView(this).apply {
                this.text = text
                textSize = size
                setTextColor(color)
                if (bold) setTypeface(null, android.graphics.Typeface.BOLD)
            }
        fun sectionTitle(text: String) = label(text, 11f, cyan, true).apply {
            letterSpacing = 0.12f
            setPadding(dp(2), dp(4), dp(2), dp(10))
        }
        fun actionButton(button: Button, fill: Int = panel) {
            button.isAllCaps = false
            button.textSize = 14f
            button.setTextColor(Color.WHITE)
            button.background = rounded(fill)
            button.minHeight = dp(50)
            button.setPadding(dp(14), dp(8), dp(14), dp(8))
        }
        fun card(): LinearLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(panel)
            setPadding(dp(16), dp(15), dp(16), dp(15))
        }
        fun addGap(parent: LinearLayout, height: Int = 10) {
            parent.addView(android.view.View(this), LinearLayout.LayoutParams(1, dp(height)))
        }

        statusText = label("Préparation de JARVIS…", 13f, cyan, true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = rounded(Color.rgb(10, 29, 48), Color.rgb(30, 83, 113), 18)
        }
        transcriptText = label(
            "Bonjour ! Je suis JARVIS. Écris-moi ou lance le mode vocal pour commencer.",
            16f, Color.rgb(226, 237, 248)
        ).apply {
            setPadding(dp(4), dp(8), dp(4), dp(8))
            minHeight = dp(180)
        }
        deviceInfoText = label(buildDeviceDiagnostics(), 11f, muted)
            .apply { setPadding(dp(4), dp(8), dp(4), dp(4)) }

        wakeButton = Button(this).apply {
            text = "MIC"
            textSize = 15f
            setTextColor(Color.WHITE)
            isAllCaps = false
            background = android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.rgb(12, 178, 220), Color.rgb(35, 82, 174), Color.rgb(54, 48, 145))
            ).apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setStroke(dp(3), cyan)
            }
            elevation = dp(12).toFloat()
            setOnClickListener { onWakeButtonPressed() }
        }
        dictationButton = Button(this).apply {
            text = "Démarrer une dictée longue"
            isEnabled = false
            actionButton(this)
            setOnClickListener { onDictationButtonPressed() }
        }
        catalogText = label(
            "Skills intégrés : conversation, étude, explications et analyse. Catalogue Supabase en attente.",
            12f, muted
        ).apply { setPadding(dp(4), dp(8), dp(4), dp(4)) }
        catalogButton = Button(this).apply {
            text = "Gérer les compétences"
            actionButton(this)
            setOnClickListener { if (remoteSkills.isEmpty()) loadSkillCatalog() else showSkillManager() }
        }
        onlineAiButton = Button(this).apply {
            text = if (geminiEngine.isAvailable) "Gemini configuré — clé mémorisée" else "Configurer Gemini"
            actionButton(this)
            setOnClickListener { showGeminiKeyDialog() }
        }
        geminiTestButton = Button(this).apply {
            text = "Tester la connexion Gemini"
            isEnabled = geminiEngine.isAvailable
            actionButton(this)
            setOnClickListener { testGeminiConnection() }
        }
        localModelButton = Button(this).apply {
            text = if (File(filesDir, LOCAL_MODEL_NAME).isFile) "Charger le cerveau local" else "Installer le cerveau local (GGUF)"
            actionButton(this)
            setOnClickListener { chooseLocalModelFile() }
        }
        asrModelsButton = Button(this).apply {
            text = if (AsrModelInstaller.isInstalled(this@MainActivity)) "MOTEURS VOCAUX INSTALLÉS — RÉINSTALLER"
                else "INSTALLER SHERPA + WHISPER (≈ 200 Mo)"
            actionButton(this)
            setOnClickListener { confirmAsrModelInstall() }
        }
        accessibilityButton = Button(this).apply {
            text = if (JarvisAccessibilityService.isEnabled(this@MainActivity)) {
                "ACCESSIBILITÉ JARVIS — ACTIVÉE"
            } else {
                "ACTIVER LE CONTRÔLE AVANCÉ DU TÉLÉPHONE"
            }
            actionButton(this)
            setOnClickListener {
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("Contrôle avancé du téléphone")
                    .setMessage(
                        "Ce service facultatif permet à JARVIS d'utiliser Retour, Notifications, Paramètres rapides et les commandes Lecture/Pause autorisées. " +
                        "Il ne collecte pas le texte de l'écran et n'envoie aucune capture. " +
                        "Android te demandera d'activer le service manuellement. Tu peux le désactiver à tout moment dans les paramètres d'accessibilité."
                    )
                    .setNegativeButton("Annuler", null)
                    .setPositiveButton("Ouvrir les paramètres") { _, _ ->
                        try {
                            startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS))
                        } catch (_: Exception) {
                            statusText.text = "Impossible d'ouvrir les paramètres d'accessibilité."
                        }
                    }
                    .show()
            }
        }
        ttsTestButton = Button(this).apply {
            text = "Tester la voix française"
            actionButton(this)
            setOnClickListener { testFrenchVoice() }
        }

        messageInput = EditText(this).apply {
            hint = "Écris à JARVIS…"
            setHintTextColor(Color.rgb(126, 151, 179))
            setTextColor(Color.WHITE)
            textSize = 16f
            maxLines = 5
            minLines = 1
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            background = rounded(Color.rgb(11, 20, 37), Color.rgb(45, 76, 108), 24)
            setPadding(dp(16), dp(13), dp(16), dp(13))
        }
        sendMessageButton = Button(this).apply {
            text = "🎙"
            textSize = 22f
            setTextColor(Color.WHITE)
            isAllCaps = false
            background = rounded(Color.rgb(19, 112, 190), Color.rgb(82, 205, 255), 22)
            minWidth = dp(54)
            minHeight = dp(54)
            contentDescription = "Activer le mode vocal"
            setOnClickListener {
                val message = messageInput.text.toString().trim()
                if (message.isNotBlank()) {
                    transcriptText.append("\n\nTOI : $message")
                    messageInput.setText("")
                    askJarvisLocal(message)
                } else {
                    onComposerVoicePressed()
                }
            }
        }
        messageInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                refreshComposerAction()
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })

        val brand = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(label("JARVIS", 30f, Color.WHITE, true))
            addView(label("TON ASSISTANT PERSONNEL", 10f, cyan, true))
        }
        settingsButton = Button(this).apply {
            text = "⚙"
            textSize = 23f
            setTextColor(Color.WHITE)
            isAllCaps = false
            background = rounded(Color.rgb(20, 34, 57), border, 18)
            minWidth = dp(52)
            minHeight = dp(48)
            setOnClickListener {
                val settingsContent = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(18), dp(8), dp(18), dp(18))
                    addView(sectionTitle("CERVEAU ET CONNEXION"))
                    addView(localModelButton)
                    addGap(this, 8)
                    addView(asrModelsButton)
                    addGap(this, 8)
                    addView(onlineAiButton)
                    addGap(this, 8)
                    addView(geminiTestButton)
                    addGap(this, 16)
                    addView(sectionTitle("VOIX ET COMPÉTENCES"))
                    addView(accessibilityButton)
                    addGap(this, 8)
                    addView(ttsTestButton)
                    addGap(this, 8)
                    addView(dictationButton)
                    addGap(this, 8)
                    addView(catalogButton)
                    addView(catalogText)
                    addGap(this, 12)
                    addView(sectionTitle("DIAGNOSTIC"))
                    addView(deviceInfoText)
                }
                val settingsScroll = ScrollView(this@MainActivity).apply { addView(settingsContent) }
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("Paramètres de JARVIS")
                    .setView(settingsScroll)
                    .setPositiveButton("Fermer", null)
                    .show()
            }
        }
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(brand, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(label("●  PRÊT", 10f, Color.rgb(105, 225, 180), true))
            addView(settingsButton)
        }
        val welcome = card().apply {
            addView(label("Bonjour !", 23f, Color.WHITE, true))
            addGap(this, 5)
            addView(label("Je suis là. Comment puis-je t'aider ?", 14f, muted))
        }
        val conversationPanel = card().apply {
            addView(sectionTitle("CONVERSATION"))
            addView(transcriptText)
        }
        val voicePanel = card().apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(wakeButton, LinearLayout.LayoutParams(dp(76), dp(76)))
            val voiceText = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), 0, 0, 0)
                addView(label("Mode vocal continu", 16f, Color.WHITE, true))
                addView(label("Une activation, puis parle librement.", 12f, muted))
            }
            addView(voiceText, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        val composer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(messageInput, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addGap(this, 0)
            addView(sendMessageButton, LinearLayout.LayoutParams(dp(56), dp(56)))
        }
        val settingsContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(sectionTitle("CERVEAU ET CONNEXION"))
            addView(localModelButton)
            addGap(this, 8)
            addView(asrModelsButton)
            addGap(this, 8)
            addView(onlineAiButton)
            addGap(this, 8)
            addView(geminiTestButton)
            addGap(this, 16)
            addView(sectionTitle("VOIX ET COMPÉTENCES"))
            addView(ttsTestButton)
            addGap(this, 8)
            addView(dictationButton)
            addGap(this, 8)
            addView(catalogButton)
            addView(catalogText)
            addGap(this, 12)
            addView(sectionTitle("DIAGNOSTIC"))
            addView(deviceInfoText)
        }
        val settingsScroll = ScrollView(this).apply { addView(settingsContent) }
        settingsButton.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Paramètres de JARVIS")
                .setView(settingsScroll)
                .setPositiveButton("Fermer", null)
                .show()
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(22), dp(18), dp(24))
            addView(topBar)
            addGap(this, 18)
            addView(statusText)
            addGap(this, 16)
            addView(welcome)
            addGap(this, 14)
            addView(conversationPanel, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            ))
            addGap(this, 12)
            addView(composer)
        }
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ink)
            addView(ScrollView(this@MainActivity).apply {
                isFillViewport = true
                addView(content)
            }, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            ))
        }
        setContentView(page)
        val skillPrefs = getSharedPreferences("jarvis_skill_settings", MODE_PRIVATE)
        JarvisSkillRegistry.all().forEach { skill ->
            val localEnabled = skillPrefs.getBoolean(skill.id, true)
            JarvisSkillRegistry.setEnabled(skill.id, localEnabled)
        }
        prepareOfflineModel()
        loadSkillCatalog()
        loadInstalledLocalModel()
    }

    /**
     * Affiche les caractéristiques utiles pour vérifier la compatibilité
     * d'un futur modèle IA local. Cette lecture ne modifie aucun réglage.
     */
    private fun buildDeviceDiagnostics(): String {
        val activityManager = getSystemService(ACTIVITY_SERVICE) as ActivityManager
        val memoryInfo = ActivityManager.MemoryInfo()
        activityManager.getMemoryInfo(memoryInfo)
        val storage = StatFs(filesDir.absolutePath)
        val availableStorageMb = storage.availableBytes / (1024L * 1024L)
        val totalRamMb = memoryInfo.totalMem / (1024L * 1024L)
        val freeRamMb = memoryInfo.availMem / (1024L * 1024L)
        val abis = Build.SUPPORTED_ABIS.joinToString(", ")
        val abi64 = Build.SUPPORTED_64_BIT_ABIS.joinToString(", ").ifBlank { "aucun" }

        return "DIAGNOSTIC POUR LE CERVEAU LOCAL\n" +
            "Téléphone : ${Build.MANUFACTURER} ${Build.MODEL}\n" +
            "Android : ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})\n" +
            "Architectures : $abis\n" +
            "Architecture 64 bits : $abi64\n" +
            "RAM totale : ${totalRamMb} Mo | disponible : ${freeRamMb} Mo\n" +
            "Mémoire Android standard : ${activityManager.memoryClass} Mo | grande mémoire : ${activityManager.largeMemoryClass} Mo\n" +
            "Stockage disponible : ${availableStorageMb} Mo\n" +
            "Moteur IA local : ${LocalLlamaNative.status()}"
    }

    /**
     * Charge uniquement les métadonnées des compétences publiées.
     * Aucune compétence téléchargée n'est exécutée ou installée ici.
     */
    private fun loadSkillCatalog() {
        catalogButton.isEnabled = false
        catalogButton.text = "SYNCHRONISATION…"
        catalogText.text = "Connexion au catalogue Supabase…"
        worker.execute {
            try {
                val skills = SupabaseSkillCatalog.fetchPublishedSkills()
                runOnUiThread {
                    if (destroyed) return@runOnUiThread
                    catalogButton.isEnabled = true
                    remoteSkills = skills
                    val prefs = getSharedPreferences("jarvis_skill_settings", MODE_PRIVATE)
                    skills.forEach { skill ->
                        val localEnabled = prefs.getBoolean(skill.id, true)
                        JarvisSkillRegistry.setEnabled(skill.id, skill.isEnabled && localEnabled)
                    }
                    catalogButton.text = "GÉRER LES SKILLS"
                    catalogText.text = if (skills.isEmpty()) {
                        "Connexion réussie. Aucune compétence n'est publiée pour le moment."
                    } else {
                        val preview = skills.take(8).joinToString("\n") {
                            "• ${it.name} — ${it.version} (${it.category})"
                        }
                        "Catalogue synchronisé : ${skills.size} compétence(s).\n$preview"
                    }
                }
            } catch (error: Exception) {
                runOnUiThread {
                    if (destroyed) return@runOnUiThread
                    catalogButton.isEnabled = true
                    catalogButton.text = "RÉESSAYER LA SYNCHRONISATION"
                    catalogText.text = "Catalogue indisponible : " +
                        (error.message ?: error.javaClass.simpleName)
                }
            }
        }
    }

    private fun showSkillManager() {
        val prefs = getSharedPreferences("jarvis_skill_settings", MODE_PRIVATE)
        val available = JarvisSkillRegistry.all()
        val labels = available.map { skill ->
            val remote = remoteSkills.firstOrNull { it.id == skill.id }
            val remotelyEnabled = remote?.isEnabled ?: true
            val locallyEnabled = prefs.getBoolean(skill.id, true)
            val enabled = remotelyEnabled && locallyEnabled
            (if (enabled) "☑" else "☐") + "  " + skill.name +
                (if (!remotelyEnabled) " (désactivé depuis Supabase)" else "")
        }.toTypedArray()
        val checked = BooleanArray(available.size) { index ->
            val remote = remoteSkills.firstOrNull { it.id == available[index].id }
            prefs.getBoolean(available[index].id, true) && (remote?.isEnabled ?: true)
        }
        AlertDialog.Builder(this)
            .setTitle("Gestion des Skills")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                val skill = available[which]
                val remoteEnabled = remoteSkills.firstOrNull { it.id == skill.id }?.isEnabled ?: true
                val effective = isChecked && remoteEnabled
                prefs.edit().putBoolean(skill.id, isChecked).apply()
                JarvisSkillRegistry.setEnabled(skill.id, effective)
            }
            .setPositiveButton("Terminé", null)
            .setNeutralButton("Synchroniser") { _, _ -> loadSkillCatalog() }
            .setNegativeButton("Fermer", null)
            .show()
    }
    private fun confirmAsrModelInstall() {
        AlertDialog.Builder(this)
            .setTitle("Installer les deux moteurs vocaux ?")
            .setMessage(
                "JARVIS va télécharger environ 200 Mo : le modèle français Sherpa-ONNX et le modèle Whisper tiny. " +
                    "Ils fonctionneront ensuite hors ligne. Utilise de préférence le Wi-Fi et garde au moins 260 Mo libres."
            )
            .setPositiveButton("Télécharger et installer") { _, _ -> installAsrModels() }
            .setNegativeButton("Annuler", null)
            .show()
    }

    private fun installAsrModels() {
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(18))
            setBackgroundColor(Color.rgb(14, 24, 43))
        }
        val title = TextView(this).apply {
            text = "Préparation des moteurs vocaux"
            textSize = 17f
            setTextColor(Color.WHITE)
            setTypeface(null, android.graphics.Typeface.BOLD)
        }
        val detail = TextView(this).apply {
            text = "Connexion aux serveurs de modèles…"
            textSize = 12f
            setTextColor(Color.rgb(157, 180, 205))
        }
        val progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            progressTintList = android.content.res.ColorStateList.valueOf(Color.rgb(82, 205, 255))
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(Color.rgb(38, 65, 94))
        }
        val stats = TextView(this).apply {
            text = "En attente du téléchargement…"
            textSize = 13f
            setTextColor(Color.rgb(226, 237, 248))
        }
        panel.addView(title)
        panel.addView(detail, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        panel.addView(progress, LinearLayout.LayoutParams(-1, dp(12)).apply { topMargin = dp(16) })
        panel.addView(stats, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        val dialog = AlertDialog.Builder(this)
            .setTitle("Installation Sherpa + Whisper")
            .setView(panel)
            .setCancelable(false)
            .setNegativeButton("Fermer en arrière-plan", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener { dialog.dismiss() }
        }
        dialog.show()

        asrModelsButton.isEnabled = false
        asrModelsButton.text = "TÉLÉCHARGEMENT EN COURS…"
        statusText.text = "Téléchargement des moteurs vocaux. Tu peux suivre chaque fichier."
        localAiWorker.execute {
            val result = runCatching {
                AsrModelInstaller.install(
                    this@MainActivity,
                    onProgress = { update ->
                        runOnUiThread {
                            if (destroyed || !dialog.isShowing) return@runOnUiThread
                            title.text = "Fichier ${update.fileIndex}/${update.fileCount}"
                            detail.text = update.fileName
                            progress.isIndeterminate = update.totalBytes <= 0L
                            if (update.totalBytes > 0L) progress.progress = update.percent
                            val downloadedMb = update.downloadedBytes / (1024.0 * 1024.0)
                            val totalMb = if (update.totalBytes > 0L) " / ${"%.1f".format(Locale.US, update.totalBytes / (1024.0 * 1024.0))} Mo" else ""
                            val speedMb = update.bytesPerSecond / (1024.0 * 1024.0)
                            val eta = if (update.remainingSeconds >= 0L) {
                                val seconds = update.remainingSeconds
                                " • reste ${seconds / 60} min ${seconds % 60} s"
                            } else ""
                            stats.text = "${update.percent}% • ${"%.1f".format(Locale.US, downloadedMb)} Mo$totalMb\n${"%.2f".format(Locale.US, speedMb)} Mo/s$eta"
                        }
                    },
                    onStatus = { message ->
                        runOnUiThread {
                            if (!destroyed && dialog.isShowing) {
                                title.text = "Installation"
                                detail.text = message
                            }
                        }
                    }
                )
            }
            runOnUiThread {
                if (destroyed) return@runOnUiThread
                asrModelsButton.isEnabled = true
                asrModelsButton.text = if (result.isSuccess) {
                    "SHERPA + WHISPER INSTALLÉS — VÉRIFIER"
                } else {
                    "RÉESSAYER L'INSTALLATION DES MOTEURS"
                }
                if (result.isSuccess) {
                    progress.isIndeterminate = false
                    progress.progress = 100
                    title.text = "Installation terminée"
                    detail.text = "Sherpa-ONNX et Whisper.cpp sont téléchargés et vérifiés."
                    stats.text = "100% • Les deux modèles sont prêts à être testés."
                } else {
                    title.text = "Installation interrompue"
                    detail.text = result.exceptionOrNull()?.message ?: "Erreur inconnue"
                    stats.text = "Tu peux réessayer. Les fichiers incomplets seront retéléchargés."
                }
                statusText.text = if (result.isSuccess) {
                    "Les deux modèles sont installés. La prochaine conversation locale utilisera Sherpa et Whisper ensemble."
                } else {
                    "Installation incomplète : ${result.exceptionOrNull()?.message ?: "erreur inconnue"}"
                }
                deviceInfoText.text = buildDeviceDiagnostics()
            }
        }
    }

    private fun chooseLocalModelFile() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivityForResult(intent, LOCAL_MODEL_REQUEST)
    }

    @Deprecated("Use the document picker result")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != LOCAL_MODEL_REQUEST || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        localModelButton.isEnabled = false
        localModelButton.text = "COPIE DU MODÈLE EN COURS…"
        statusText.text = "Copie du modèle GGUF dans le stockage privé de JARVIS. Garde l'application ouverte."
        localAiWorker.execute {
            val result = runCatching {
                val target = File(filesDir, LOCAL_MODEL_NAME)
                val temporary = File(filesDir, "$LOCAL_MODEL_NAME.part")
                contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(temporary).use { output ->
                        input.copyTo(output, 1024 * 1024)
                        output.fd.sync()
                    }
                } ?: throw IOException("Impossible de lire le fichier sélectionné.")
                if (temporary.length() < 10L * 1024L * 1024L) {
                    temporary.delete()
                    throw IOException("Le fichier est trop petit pour être un modèle GGUF.")
                }
                if (target.exists() && !target.delete()) throw IOException("Impossible de remplacer l'ancien modèle.")
                if (!temporary.renameTo(target)) throw IOException("Impossible d'enregistrer le modèle dans le téléphone.")
                LocalLlamaNative.loadModel(target).getOrThrow()
                target
            }
            runOnUiThread {
                if (destroyed) return@runOnUiThread
                localModelButton.isEnabled = true
                if (result.isSuccess) {
                    localModelButton.text = "REMPLACER LE MODÈLE LOCAL"
                    statusText.text = "Cerveau local chargé. JARVIS peut maintenant générer des réponses sans Internet."
                } else {
                    localModelButton.text = "RÉESSAYER L'IMPORTATION GGUF"
                    statusText.text = "Chargement du modèle impossible : " + (result.exceptionOrNull()?.message ?: "erreur inconnue")
                }
                deviceInfoText.text = buildDeviceDiagnostics()
            }
        }
    }

    private fun loadInstalledLocalModel() {
        val file = File(filesDir, LOCAL_MODEL_NAME)
        if (!file.isFile) return
        localModelButton.isEnabled = false
        localModelButton.text = "CHARGEMENT DU CERVEAU LOCAL…"
        localAiWorker.execute {
            val result = LocalLlamaNative.loadModel(file)
            runOnUiThread {
                if (destroyed) return@runOnUiThread
                localModelButton.isEnabled = true
                localModelButton.text = if (result.isSuccess) "REMPLACER LE MODÈLE LOCAL" else "RÉESSAYER LE CHARGEMENT LOCAL"
                statusText.text = if (result.isSuccess) "Modèle IA local prêt." else
                    "Modèle local non chargé : " + (result.exceptionOrNull()?.message ?: "erreur inconnue")
                deviceInfoText.text = buildDeviceDiagnostics()
            }
        }
    }

    private fun prepareOfflineModel() {
        dictationButton.isEnabled = false
        statusText.text = "Téléchargement du modèle français (environ 41 Mo), une seule fois…"
        worker.execute {
            try {
                val directory = ensureModelInstalled()
                val loadedModel = Model(directory.absolutePath)
                LibVosk.setLogLevel(LogLevel.INFO)
                model = loadedModel
                runOnUiThread {
                    if (destroyed) return@runOnUiThread
                    statusText.text = "Moteur français prêt. La reconnaissance fonctionnera hors ligne."
                    dictationButton.text = "COMMENCER LA DICTÉE"
                    dictationButton.isEnabled = true
                    if (wakeModeEnabled) {
                        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                            startWakeDetection()
                        } else {
                            pendingWakeStart = true
                            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), AUDIO_PERMISSION_REQUEST)
                        }
                    }
                }
            } catch (error: Exception) {
                runOnUiThread {
                    if (destroyed) return@runOnUiThread
                    statusText.text = "Préparation impossible : " + (error.message ?: error.javaClass.simpleName)
                    dictationButton.text = "RÉESSAYER LE TÉLÉCHARGEMENT"
                    dictationButton.isEnabled = true
                }
            }
        }
    }

    private fun ensureModelInstalled(): File {
        val modelDirectory = File(filesDir, MODEL_NAME)
        val requiredFile = File(modelDirectory, "am/final.mdl")
        if (requiredFile.isFile && File(modelDirectory, "conf/model.conf").isFile) return modelDirectory

        val archive = File(cacheDir, "$MODEL_NAME.zip.part")
        val completedArchive = File(cacheDir, "$MODEL_NAME.zip")
        val connection = (URL(MODEL_URL).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20000
            readTimeout = 90000
            requestMethod = "GET"
            instanceFollowRedirects = true
        }
        try {
            connection.connect()
            if (connection.responseCode !in 200..299) {
                throw IOException("Téléchargement du modèle : HTTP " + connection.responseCode)
            }
            BufferedInputStream(connection.inputStream).use { input ->
                FileOutputStream(archive).use { fileOutput ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        fileOutput.write(buffer, 0, count)
                    }
                    fileOutput.fd.sync()
                }
            }
        } finally {
            connection.disconnect()
        }
        if (!archive.renameTo(completedArchive)) {
            archive.copyTo(completedArchive, overwrite = true)
            archive.delete()
        }

        if (modelDirectory.exists()) modelDirectory.deleteRecursively()
        val root = filesDir.canonicalFile
        ZipInputStream(BufferedInputStream(FileInputStream(completedArchive))).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                val output = File(filesDir, entry.name).canonicalFile
                if (!output.path.startsWith(root.path + File.separator)) {
                    throw IOException("Archive du modèle invalide.")
                }
                if (entry.isDirectory) {
                    output.mkdirs()
                } else {
                    output.parentFile?.mkdirs()
                    BufferedOutputStream(FileOutputStream(output)).use { stream ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val count = zip.read(buffer)
                            if (count < 0) break
                            stream.write(buffer, 0, count)
                        }
                    }
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
        completedArchive.delete()
        if (!requiredFile.isFile || !File(modelDirectory, "conf/model.conf").isFile) {
            throw IOException("Le modèle français téléchargé est incomplet.")
        }
        return modelDirectory
    }

    /**
     * Anime le bouton central selon l'état réel de la conversation.
     * idle = repos, listening = écoute, thinking = traitement, speaking = réponse.
     */
    private fun setOrbState(state: String) {
        if (!::wakeButton.isInitialized) return
        orbAnimator?.cancel()
        orbAnimator = null
        wakeButton.animate().cancel()
        wakeButton.scaleX = 1f
        wakeButton.scaleY = 1f
        wakeButton.alpha = 1f
        if (state == "idle") return

        val duration = when (state) {
            "thinking" -> 1250L
            "speaking" -> 520L
            else -> 900L
        }
        val amount = when (state) {
            "thinking" -> 0.045f
            "speaking" -> 0.085f
            else -> 0.065f
        }
        orbAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            this.duration = duration
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            addUpdateListener { animator ->
                val phase = animator.animatedValue as Float
                val scale = 1f + amount * phase
                wakeButton.scaleX = scale
                wakeButton.scaleY = scale
                wakeButton.alpha = 1f - (0.06f * phase)
            }
            start()
        }
    }

    private fun refreshComposerAction() {
        if (!::sendMessageButton.isInitialized || !::messageInput.isInitialized) return
        val active = VoiceSessionService.isRunning || conversationMode
        val hasText = messageInput.text.toString().isNotBlank()
        sendMessageButton.text = when {
            active -> "■"
            hasText -> "↑"
            else -> "🎙"
        }
        sendMessageButton.contentDescription = when {
            active -> "Arrêter le mode vocal"
            hasText -> "Envoyer le message"
            else -> "Activer le mode vocal"
        }
    }

    /** Démarre immédiatement la conversation vocale, sans attendre le mot de réveil. */
    private fun onComposerVoicePressed() {
        if (VoiceSessionService.isServiceActive) {
            wakeModeEnabled = false
            startService(Intent(this, VoiceSessionService::class.java).setAction(VoiceSessionService.ACTION_STOP))
            statusText.text = "Fermeture du mode vocal…"
            refreshComposerAction()
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingDirectVoiceStart = true
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), AUDIO_PERMISSION_REQUEST)
            return
        }
        startDirectVoiceSession()
    }

    private fun startDirectVoiceSession() {
        if (destroyed || VoiceSessionService.isServiceActive) return
        wakeEnabled = true
        wakeAwaitingCommand = false
        conversationMode = true
        wakeModeEnabled = false
        setOrbState("thinking")
        statusText.text = "JARVIS prépare le mode vocal… Parle naturellement."
        refreshComposerAction()
        val serviceIntent = Intent(this, VoiceSessionService::class.java)
            .setAction(VoiceSessionService.ACTION_LOCAL_START)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(serviceIntent)
            else startService(serviceIntent)
        } catch (error: Exception) {
            wakeEnabled = false
            conversationMode = false
            statusText.text = error.message ?: "Impossible de démarrer le mode vocal."
            setOrbState("idle")
            refreshComposerAction()
        }
    }

    private fun onWakeButtonPressed() {
        if (VoiceSessionService.isServiceActive) {
            wakeModeEnabled = false
            startService(Intent(this, VoiceSessionService::class.java).setAction(VoiceSessionService.ACTION_STOP))
            wakeButton.isEnabled = false
            statusText.text = "Arrêt de JARVIS…"
            return
        }
        wakeModeEnabled = true
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingWakeStart = true
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), AUDIO_PERMISSION_REQUEST)
            return
        }
        startWakeDetection()
    }

    private fun startStandbyService() {
        if (destroyed || !wakeModeEnabled || VoiceSessionService.isServiceActive) return
        val serviceIntent = Intent(this, VoiceSessionService::class.java)
            .setAction(VoiceSessionService.ACTION_STANDBY)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(serviceIntent)
            else startService(serviceIntent)
            wakeButton.isEnabled = false
            wakeButton.text = "DÉMARRAGE DE LA VEILLE…"
            statusText.text = "Démarrage de la veille locale dans le service Android…"
        } catch (error: Exception) {
            wakeButton.isEnabled = true
            wakeButton.text = "RÉESSAYER LA VEILLE"
            statusText.text = error.message ?: "Impossible de démarrer la veille de JARVIS."
        }
    }

    private fun startLiveConversation() {
        if (destroyed || !wakeModeEnabled || VoiceSessionService.isRunning) return
        wakeEnabled = true
        wakeAwaitingCommand = true
        conversationMode = true
        wakeButton.isEnabled = false
        wakeButton.text = "CONNEXION…"
        setOrbState("thinking")
        statusText.text = "Réveil détecté. Connexion à JARVIS…"
        val serviceIntent = Intent(this, VoiceSessionService::class.java)
            .setAction(VoiceSessionService.ACTION_LOCAL_START)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(serviceIntent)
            else startService(serviceIntent)
        } catch (error: Exception) {
            wakeEnabled = false
            conversationMode = false
            wakeButton.isEnabled = true
            wakeButton.text = "RÉESSAYER LA VEILLE"
            setOrbState("idle")
            statusText.text = error.message ?: "Impossible de démarrer le service vocal."
            conversationHandler.postDelayed({ if (wakeModeEnabled) startWakeDetection() }, 1200L)
        }
    }

    /** Wake listening is hosted by VoiceSessionService, not by this Activity. */
    private fun startWakeDetection() {
        if (destroyed || !wakeModeEnabled) return
        if (model == null) {
            statusText.text = "Préparation du moteur français pour détecter « Jarvis, une fois »…"
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingWakeStart = true
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), AUDIO_PERMISSION_REQUEST)
            return
        }
        startStandbyService()
    }

    private fun onWakePhraseDetected(service: SpeechService) {
        if (!wakeEnabled || !wakeModeEnabled || wakeAwaitingCommand || VoiceSessionService.isRunning) return
        wakeAwaitingCommand = true
        statusText.post { if (!destroyed) statusText.text = "« Jarvis, une fois » détecté. Réveil en cours…" }
        audioStopExecutor.execute {
            releaseSpeechResources(service)
            runOnUiThread {
                if (destroyed || !wakeModeEnabled) return@runOnUiThread
                vibrateForWake()
                startLiveConversation()
            }
        }
    }

    private fun isWakeCommand(value: String): Boolean {
        val normalized = Normalizer.normalize(value.lowercase(Locale.ROOT), Normalizer.Form.NFD)
            .replace("\\p{Mn}+".toRegex(), "")
            .replace("[^a-z0-9 ]".toRegex(), " ")
            .replace("\\s+".toRegex(), " ")
            .trim()
        return normalized.contains("jarvis une fois") ||
            normalized.contains("jarvis une foix")
    }

    @Suppress("DEPRECATION")
    private fun vibrateForWake() {
        try {
            val vibrator = if (Build.VERSION.SDK_INT >= 31) {
                (getSystemService(VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
            } else {
                getSystemService(VIBRATOR_SERVICE) as Vibrator
            }
            if (Build.VERSION.SDK_INT >= 26) {
                vibrator.vibrate(VibrationEffect.createOneShot(100, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                vibrator.vibrate(100)
            }
        } catch (_: Exception) { }
    }

    private fun pauseWakeForDictation(onPaused: () -> Unit) {
        val idleListener = speechService
        if (!wakeEnabled || idleListener == null) {
            onPaused()
            return
        }
        wakeAwaitingCommand = true
        audioStopExecutor.execute {
            releaseSpeechResources(idleListener)
            runOnUiThread { if (!destroyed) onPaused() }
        }
    }

    private fun resumeWakeDetectionAfterSpeech() {
        if (!wakeEnabled || destroyed || speechService != null) return
        wakeAwaitingCommand = false
        startWakeDetection()
    }

    private fun onDictationButtonPressed() {
        if (speechService != null && (!wakeEnabled || wakeAwaitingCommand)) {
            stopDictation(byVoice = false)
            return
        }
        if (model == null) {
            prepareOfflineModel()
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), AUDIO_PERMISSION_REQUEST)
            return
        }
        pauseWakeForDictation { startDictation() }
    }

    private fun scheduleConversationRestart(reason: String) {
        if (!conversationMode || !wakeEnabled || destroyed) return
        if (voiceRestartAttempts >= 3) {
            statusText.text = "$reason L'écoute ne redémarre pas. Ferme puis relance la conversation."
            setOrbState("idle")
            return
        }
        voiceRestartAttempts++
        statusText.text = "$reason Je relance l'écoute (${voiceRestartAttempts}/3)…"
        conversationHandler.postDelayed({
            if (!destroyed && conversationMode && wakeEnabled && speechService == null) {
                startDictation()
            }
        }, 900L)
    }

    private fun startDictation() {
        try {
            transcript.setLength(0)
            finishPhraseDetected = false
            stopRequested = false
            transcriptText.text = ""
            val recognizer = Recognizer(model, SAMPLE_RATE)
            activeRecognizer = recognizer
            val service = SpeechService(recognizer, SAMPLE_RATE)
            speechService = service
            dictationButton.text = "ARRÊTER LA DICTÉE"
            setOrbState("listening")
            statusText.text = "J'écoute en continu. Tu peux faire de longues pauses."
            service.startListening(object : RecognitionListener {
                override fun onPartialResult(hypothesis: String?) {
                    val text = extractText(hypothesis, "partial")
                    if (text.isNotBlank()) runOnUiThread {
                        if (!destroyed) {
                            cancelTurnSilenceTimer()
                            voiceRestartAttempts = 0
                            showTranscript(text)
                        }
                    }
                }

                override fun onResult(hypothesis: String?) {
                    val text = extractText(hypothesis, "text")
                    if (text.isBlank()) return
                    // Toujours conserver le segment reconnu : il peut contenir
                    // la demande ET la commande de fin dans le même résultat Vosk.
                    runOnUiThread {
                        if (destroyed) return@runOnUiThread
                        appendTranscript(text)
                        if (conversationMode && isSleepCommand(text)) {
                            conversationMode = false
                            wakeEnabled = false
                            wakeAwaitingCommand = false
                            cancelTurnSilenceTimer()
                            stopService(Intent(this@MainActivity, VoiceSessionService::class.java))
                                            setOrbState("idle")
                            statusText.text = "Conversation terminée."
                            stopDictation(byVoice = true)
                        } else if (conversationMode) {
                            scheduleConversationTurnEnd()
                        }
                        if (!conversationMode && isFinishCommand(text)) {
                            finishPhraseDetected = true
                            stopDictation(byVoice = true)
                        }
                    }
                }

                override fun onFinalResult(hypothesis: String?) {
                    val finalText = extractText(hypothesis, "text")
                    runOnUiThread {
                        if (destroyed) return@runOnUiThread
                        if (discardCurrentTurn) {
                            discardCurrentTurn = false
                            releaseSpeechResources(service)
                            cancelTurnSilenceTimer()
                            stopRequested = false
                            transcript.setLength(0)
                            transcriptText.text = ""
                            dictationButton.text = "RECOMMENCER LA DICTÉE"
                            dictationButton.isEnabled = true
                            return@runOnUiThread
                        }
                        if (finalText.isNotBlank() && !isFinishCommand(finalText)) appendTranscript(finalText)
                        releaseSpeechResources(service)
                        cancelTurnSilenceTimer()
                        stopRequested = false
                        dictationButton.text = "RECOMMENCER LA DICTÉE"
                        dictationButton.isEnabled = true
                        val prompt = transcript.toString().trim()
                        statusText.text = if (prompt.isNotBlank()) {
                            "Dictée terminée. Envoi de ta demande à Gemini…"
                        } else {
                            "Aucune parole exploitable n'a été reconnue."
                        }
                        // Le bouton ARRÊTER LA DICTÉE doit lui aussi envoyer la demande.
                        // Avant cette correction, seul l'arrêt par commande vocale le faisait.
                        if (prompt.isNotBlank()) {
                            val isHomework = JarvisSkillRegistry.selectFor(prompt)
                                .any { it.id == "homework_solver" || it.id == "homework_dictation" }
                            if (isHomework) {
                                conversationMode = false
                                prepareHomeworkDictation(prompt)
                            } else if (conversationMode && !isSleepCommand(prompt)) {
                                askJarvisLocal(prompt)
                            } else if (!isSleepCommand(prompt)) {
                                askJarvisLocal(prompt)
                            }
                        } else if (conversationMode) {
                            statusText.text = "Je n'ai pas bien entendu. Je reste à l'écoute."
                            startDictation()
                        } else {
                            speakText("Je n'ai pas reçu de demande. Tu peux recommencer.", "empty-request")
                        }
                    }
                }

                override fun onError(exception: Exception?) {
                    runOnUiThread {
                        if (destroyed) return@runOnUiThread
                        releaseSpeechResources(service)
                        stopRequested = false
                        dictationButton.text = "RECOMMENCER LA DICTÉE"
                        dictationButton.isEnabled = true
                        val reason = "Erreur de reconnaissance : " +
                            (exception?.message ?: "inconnue") + "."
                        statusText.text = reason
                        scheduleConversationRestart(reason)
                    }
                }

                override fun onTimeout() {
                    runOnUiThread {
                        if (!destroyed) {
                            val reason = "Le moteur vocal a interrompu l'écoute."
                            statusText.text = reason
                            releaseSpeechResources(service)
                            scheduleConversationRestart(reason)
                            stopRequested = false
                            dictationButton.text = "RECOMMENCER LA DICTÉE"
                            dictationButton.isEnabled = true
                        }
                    }
                }
            })
        } catch (error: Exception) {
            releaseSpeechResources()
            dictationButton.text = "RECOMMENCER LA DICTÉE"
            dictationButton.isEnabled = true
            val reason = "Impossible de démarrer le microphone : " +
                (error.message ?: error.javaClass.simpleName)
            statusText.text = reason
            scheduleConversationRestart(reason)
        }
    }

    private fun showGeminiKeyDialog() {
        val field = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            hint = "Colle ici ta clé API Gemini"
            setSingleLine(true)
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 16, 48, 0)
            addView(TextView(this@MainActivity).apply {
                text = if (geminiEngine.isAvailable) "Une clé Gemini est déjà enregistrée de façon chiffrée sur ce téléphone. Tu n'as pas besoin de la saisir à nouveau. Tu peux la remplacer seulement si nécessaire." else "Colle ta clé Gemini une seule fois. JARVIS la conservera de façon chiffrée sur ce téléphone."
                textSize = 14f
            })
            addView(field)
        }
        AlertDialog.Builder(this)
            .setTitle("Configurer Gemini")
            .setView(content)
            .setPositiveButton("Enregistrer") { _, _ ->
                val key = field.text.toString().trim()
                if (key.isNotBlank()) {
                    runCatching { GeminiKeyStore.save(this, key) }
                        .onSuccess {
                            geminiVerified = false
                            onlineAiButton.text = "GEMINI CONFIGURÉ — CLÉ MÉMORISÉE"
                            geminiTestButton.isEnabled = true
                            geminiTestButton.text = "TESTER LA CONNEXION GEMINI"
                            statusText.text = "Clé enregistrée. Lance le test pour vérifier que Google accepte la clé et que le modèle répond."
                        }
                        .onFailure {
                            statusText.text = "Impossible de protéger la clé : " + (it.message ?: "erreur")
                        }
                }
            }
            .setNeutralButton("Effacer la clé") { _, _ ->
                GeminiKeyStore.clear(this)
                geminiVerified = false
                onlineAiButton.text = "CONFIGURER GEMINI UNE SEULE FOIS"
                geminiTestButton.isEnabled = false
                geminiTestButton.text = "TESTER LA CONNEXION GEMINI"
                statusText.text = "Clé Gemini effacée."
            }
            .setNegativeButton("Annuler", null)
            .show()
    }

    /**
     * Effectue une vraie requête au service Gemini.
     * La présence d'une clé ne suffit pas pour afficher un état connecté.
     */
    private fun testGeminiConnection() {
        if (!geminiEngine.isAvailable) {
            geminiVerified = false
            statusText.text = "Aucune clé Gemini enregistrée. Configure d'abord la clé."
            return
        }
        geminiTestButton.isEnabled = false
        geminiTestButton.text = "TEST DE GEMINI EN COURS…"
        geminiVerified = false
        onlineAiButton.text = "GEMINI NON ENCORE VÉRIFIÉ"
        statusText.text = "J'envoie une demande de test à Google Gemini…"

        geminiEngine.generate("Réponds exactement avec ce texte, sans rien ajouter : JARVIS_OK") { result ->
            runOnUiThread {
                if (destroyed) return@runOnUiThread
                geminiTestButton.isEnabled = true
                geminiTestButton.text = "RETESTER GEMINI"
                result.onSuccess { answer ->
                    if (answer.contains("JARVIS_OK", ignoreCase = true)) {
                        geminiVerified = true
                        onlineAiButton.text = "GEMINI CONNECTÉ ET VÉRIFIÉ"
                        statusText.text = "Connexion réussie : Google Gemini a reçu la demande et a répondu. Tu peux maintenant lui parler."
                        speakText("La connexion avec Gemini fonctionne.", "gemini-test-success")
                    } else {
                        geminiVerified = false
                        onlineAiButton.text = "RÉPONSE GEMINI À VÉRIFIER"
                        statusText.text = "Gemini a répondu, mais le test de validation n'a pas reçu le code attendu. Réponse : $answer"
                    }
                }.onFailure { error ->
                    geminiVerified = false
                    onlineAiButton.text = "GEMINI NON CONNECTÉ"
                    statusText.text = "Échec du test Gemini : " + (error.message ?: "erreur inconnue") +
                        ". Vérifie la clé, Internet et l'accès au modèle."
                }
            }
        }
    }

    /**
     * Pour un devoir dicté, Gemini remet d'abord la reconnaissance vocale au propre.
     * L'utilisateur relit et confirme l'énoncé avant que Jarvis commence la résolution.
     */
    private fun prepareHomeworkDictation(rawDictation: String) {
        if (!geminiEngine.isAvailable) {
            statusText.text = "Configure Gemini pour vérifier et comprendre le devoir dicté."
            speakText("Je peux écouter ton devoir, mais j'ai besoin de Gemini pour vérifier le texte avant de le résoudre.", "homework-needs-gemini")
            transcriptText.text = "DICTÉE BRUTE :\n$rawDictation"
            return
        }

        statusText.text = "Je relis ta dictée pour corriger les mots et organiser l'énoncé…"
        val correctionPrompt =
            "Tu es chargé de TRANSCRIRE et de comprendre un devoir dicté à la voix. " +
            "Voici la reconnaissance vocale brute, qui peut contenir des erreurs, des mots collés " +
            "et une ponctuation absente. Reconstitue un énoncé propre, lisible et fidèle. " +
            "Corrige uniquement les erreurs évidentes de langue et de transcription. " +
            "Conserve exactement les nombres, signes, unités, noms propres, données et ordre des questions. " +
            "Ne résous pas le devoir, ne complète pas les données manquantes et n'invente aucune partie. " +
            "Si un passage est ambigu, marque-le entre crochets avec 'à confirmer'. " +
            "Retourne uniquement l'énoncé remis au propre, avec une ponctuation et une numérotation utiles.\n\n" +
            "DICTÉE BRUTE :\n" + rawDictation

        geminiEngine.generate(correctionPrompt) { result ->
            runOnUiThread {
                if (destroyed) return@runOnUiThread
                result.onSuccess { cleaned ->
                    showHomeworkConfirmation(cleaned)
                }.onFailure { error ->
                    statusText.text = "Je n'ai pas pu vérifier la dictée : " +
                        (error.message ?: "erreur inconnue")
                    transcriptText.text = "DICTÉE RECONNUE :\n$rawDictation"
                    speakText("Je n'ai pas pu vérifier le texte. Tu peux le relire et recommencer.", "homework-transcription-error")
                }
            }
        }
    }

    private fun showHomeworkConfirmation(cleanedText: String) {
        val editable = EditText(this).apply {
            setText(cleanedText)
            textSize = 17f
            minLines = 5
            maxLines = 14
            gravity = Gravity.TOP
            setPadding(24, 16, 24, 16)
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 8, 24, 0)
            addView(TextView(this@MainActivity).apply {
                text = "Relis l'énoncé. Tu peux corriger un mot, un nombre ou une formule avant de demander la résolution."
                textSize = 14f
            })
            addView(editable, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (resources.displayMetrics.density * 280).toInt()
            ))
        }
        AlertDialog.Builder(this)
            .setTitle("Vérification du devoir dicté")
            .setView(container)
            .setNegativeButton("Recommencer") { _, _ ->
                statusText.text = "Tu peux recommencer la dictée du devoir."
                dictationButton.text = "COMMENCER LA DICTÉE"
            }
            .setNeutralButton("Corriger le texte", null)
            .setPositiveButton("Confirmer et résoudre") { _, _ ->
                val confirmed = editable.text.toString().trim()
                if (confirmed.isBlank()) {
                    statusText.text = "Le texte du devoir est vide. Recommence la dictée."
                } else {
                    transcriptText.text = "ÉNONCÉ CONFIRMÉ :\n$confirmed"
                    askJarvisLocal(
                        "Voici l'énoncé du devoir que j'ai dicté et que je viens de confirmer. " +
                        "Résous toutes les questions dans l'ordre, explique les étapes simplement, " +
                        "et signale clairement toute information manquante.\n\n" + confirmed
                    )
                }
            }
            .show()
    }

    private fun askJarvisLocal(prompt: String) {
        val localSkillAnswer = runCatching { LocalSkillExecutor.execute(this, prompt) }
            .getOrElse { error -> "Le Skill local a rencontré une erreur : " + (error.message ?: "erreur inconnue") }
        if (localSkillAnswer != null) {
            rememberLocalChatTurn(prompt, localSkillAnswer)
            showJarvisAnswer(prompt, localSkillAnswer, "Skill local exécuté sur le téléphone.")
            return
        }

        if (LocalLlamaNative.isModelLoaded()) {
            val activeSkills = JarvisSkillRegistry.selectFor(prompt).joinToString(", ") { it.name }
            setOrbState("thinking")
            statusText.text = "JARVIS réfléchit sur le téléphone… Skills disponibles : " + activeSkills
            localAiWorker.execute {
                val result = runCatching {
                    val searchContext = com.jarvis.assistant.skills.IntelligentSearchSkill.searchIfRequested(prompt)
                    val skillInstructions = JarvisSkillRegistry.instructionsFor(prompt)
                    val localPrompt = buildString {
                        val history = localChatHistorySnapshot()
                        if (history.isNotEmpty()) {
                            append("CONTEXTE DES DERNIERS ÉCHANGES (mémoire temporaire locale) :\n")
                            history.forEach { (role, text) ->
                                append(if (role == "user") "Utilisateur : " else "JARVIS : ")
                                append(text)
                                append("\n")
                            }
                        }
                        append("Instructions des compétences pertinentes :\n")
                        append(skillInstructions)
                        if (searchContext != null) {
                            append("\n\nRÉSULTATS WEB :\n")
                            append(searchContext)
                            append("\nCompare les sources et indique les limites. Ne prétends pas avoir vérifié les pages complètes.\n")
                        }
                        append("\n\nDemande de l'utilisateur :\n")
                        append(prompt)
                    }
                    LocalLlamaNative.generate(localPrompt, if (searchContext != null) 420 else 220)
                }
                runOnUiThread {
                    if (destroyed) return@runOnUiThread
                    if (result.isSuccess && result.getOrNull().orEmpty().isNotBlank()) {
                        rememberLocalChatTurn(prompt, result.getOrThrow())
                        showJarvisAnswer(prompt, result.getOrThrow(), "Réponse produite par le cerveau local, sans Internet.")
                    } else {
                        statusText.text = "Le cerveau local n'a pas pu répondre : " +
                            (result.exceptionOrNull()?.message ?: "réponse vide") +
                            ". Aucune donnée n'a été envoyée à Gemini."
                        speakText("Je n'ai pas réussi à répondre avec mon cerveau local. Réessaie avec une demande plus courte.", "local-ai-error")
                        if (conversationMode) startDictation()
                    }
                }
            }
            return
        }
        statusText.text = "Le cerveau local n'est pas encore installé. Importe le fichier GGUF pour discuter hors ligne."
        speakText("Mon cerveau local n'est pas encore installé. Importe le modèle GGUF pour que nous puissions discuter sans Internet.", "local-ai-not-installed")
        if (conversationMode) startDictation()
    }

    private fun localChatHistorySnapshot(): List<Pair<String, String>> = synchronized(localChatHistoryLock) {
        localChatHistory.toList()
    }

    private fun rememberLocalChatTurn(prompt: String, answer: String) {
        synchronized(localChatHistoryLock) {
            localChatHistory.add("user" to prompt.take(700))
            localChatHistory.add("assistant" to answer.take(700))
            while (localChatHistory.size > maxLocalChatTurns * 2) {
                localChatHistory.removeAt(0)
            }
        }
    }

    private fun showJarvisAnswer(prompt: String, answer: String, status: String) {
        transcriptText.text = "TOI :\n" + prompt + "\n\nJARVIS :\n" + answer
        statusText.text = status
        if (!speakText(answer, "jarvis-answer")) {
            statusText.text = status + " " + ttsStatusMessage
            if (conversationMode) startDictation()
        }
    }

    private fun askGeminiOnline(prompt: String) {
        if (!geminiEngine.isAvailable) {
            statusText.text = "Aucun cerveau IA n'est configuré. Importe un modèle GGUF ou configure Gemini."
            if (!speakText("Je suis prêt, mais aucun cerveau IA n'est configuré.", "ai-not-configured") && conversationMode) startDictation()
            return
        }
        val activeSkills = JarvisSkillRegistry.selectFor(prompt).joinToString(", ") { it.name }
        setOrbState("thinking")
        statusText.text = "JARVIS réfléchit avec Gemini… Skills activés : " + activeSkills
        geminiEngine.generate(prompt) { result ->
            runOnUiThread {
                if (destroyed) return@runOnUiThread
                result.onSuccess { answer ->
                    showJarvisAnswer(prompt, answer, "Réponse reçue de Gemini.")
                }.onFailure { error ->
                    statusText.text = "Gemini indisponible : " + (error.message ?: "erreur réseau") +
                        ". Le cerveau local n'est pas chargé."
                    if (!speakText("Je n'arrive pas à joindre Gemini. Vérifie la connexion ou installe un modèle local.", "gemini-error") && conversationMode) startDictation()
                }
            }
        }
    }

    private fun extractText(json: String?, key: String): String {
        if (json.isNullOrBlank()) return ""
        return try { JSONObject(json).optString(key, "").trim() } catch (_: Exception) { "" }
    }

    private fun normalize(value: String): String {
        val withoutAccents = Normalizer.normalize(value.lowercase(Locale.FRENCH), Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "")
        return withoutAccents.replace(Regex("[^a-z0-9' ]"), " ")
            .replace(Regex("\\s+"), " ").trim()
    }

    private fun isSleepCommand(value: String): Boolean {
        val normalized = normalize(value)
        return listOf("jarvis dors", "dors jarvis", "arrete la conversation", "arrete de m ecouter", "fin de conversation", "bonne nuit jarvis").any { normalized.contains(it) }
    }

    private fun scheduleConversationTurnEnd() {
        cancelTurnSilenceTimer()
        val task = Runnable {
            if (conversationMode && speechService != null && !stopRequested) {
                statusText.text = "Pause détectée. Je prépare ma réponse…"
                stopDictation(byVoice = true)
            }
        }
        turnSilenceRunnable = task
        conversationHandler.postDelayed(task, 2400L)
    }

    private fun cancelTurnSilenceTimer() {
        turnSilenceRunnable?.let { conversationHandler.removeCallbacks(it) }
        turnSilenceRunnable = null
    }

    private fun isFinishCommand(value: String): Boolean {
        // Certains mots de fin peuvent arriver dans un segment Vosk différent.
        // On vérifie donc aussi la fin de la phrase complète déjà reconnue.
        val normalized = normalize(transcript.toString() + " " + value)
        val endings = listOf(
            "jarvis j ai termine",
            "jarvis j'ai termine",
            "j ai termine",
            "j'ai termine",
            "j ai fini",
            "j'ai fini",
            "c est fini",
            "c'est fini",
            "tu peux commencer a traiter",
            "tu peux commencer a repondre",
            "tu peux traiter",
            "tu peux repondre",
            "tu peux analyser"
        )
        return endings.any { normalized == it || normalized.endsWith(" $it") }
    }

    private fun appendTranscript(value: String) {
        val clean = value.trim()
        if (clean.isBlank()) return
        if (transcript.toString().trim().endsWith(clean)) return
        if (transcript.isNotEmpty()) transcript.append(' ')
        transcript.append(clean)
        transcriptText.text = transcript.toString()
    }

    private fun showTranscript(partial: String) {
        val committed = transcript.toString().trim()
        transcriptText.text = if (committed.isBlank()) partial else "$committed $partial"
    }

    private fun stopDictation(byVoice: Boolean) {
        val service = speechService ?: return
        if (stopRequested) return
        stopRequested = true
        finishPhraseDetected = byVoice
        dictationButton.isEnabled = false
        statusText.text = if (byVoice) "Commande de fin détectée. Je termine…" else "Arrêt de la dictée…"

        // stop() attend la fin du thread audio : on ne bloque donc pas l'écran.
        // On conserve le service jusqu'à onFinalResult pour ne pas perdre les derniers mots.
        audioStopExecutor.execute {
            try {
                service.stop()
            } catch (error: Exception) {
                runOnUiThread {
                    if (destroyed) return@runOnUiThread
                    releaseSpeechResources(service)
                    if (discardCurrentTurn) {
                        discardCurrentTurn = false
                        transcript.setLength(0)
                        transcriptText.text = ""
                    }
                    stopRequested = false
                    dictationButton.isEnabled = true
                    dictationButton.text = "RECOMMENCER LA DICTÉE"
                    statusText.text = "Arrêt audio impossible : " +
                        (error.message ?: error.javaClass.simpleName)
                }
            }
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == AUDIO_PERMISSION_REQUEST) {
            val granted = grantResults.isNotEmpty() &&
                grantResults[0] == PackageManager.PERMISSION_GRANTED
            val resumeDirectVoice = pendingDirectVoiceStart
            val resumeWake = pendingWakeStart
            // Consume both pending actions for every permission result. A denied
            // request must not leave an old action that hijacks the next attempt.
            pendingDirectVoiceStart = false
            pendingWakeStart = false

            if (granted) {
                when {
                    resumeDirectVoice -> startDirectVoiceSession()
                    resumeWake -> if (wakeModeEnabled) startStandbyService() else startLiveConversation()
                    else -> startDictation()
                }
            } else {
                wakeModeEnabled = false
                wakeEnabled = false
                conversationMode = false
                statusText.text = "Autorisation du microphone refusée. Autorise le micro dans les paramètres Android puis réessaie."
                setOrbState("idle")
                refreshComposerAction()
            }
        }
    }

    override fun onInit(status: Int) {
        ttsReady = false
        if (status != TextToSpeech.SUCCESS) {
            ttsStatusMessage = "Le moteur vocal Android n'a pas démarré. Vérifie le moteur de synthèse vocale dans les paramètres du téléphone."
            runOnUiThread { if (!destroyed) statusText.text = ttsStatusMessage }
            return
        }
        val engine = textToSpeech ?: return
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                runOnUiThread { if (!destroyed) setOrbState("speaking") }
            }
            override fun onDone(utteranceId: String?) {
                runOnUiThread {
                    if (destroyed || !wakeEnabled) return@runOnUiThread
                    if (utteranceId == "wake-ack") {
                        startDictation()
                    } else if (conversationMode && speechService == null) {
                        startDictation()
                    } else if (wakeAwaitingCommand && speechService == null) {
                        resumeWakeDetectionAfterSpeech()
                    }
                }
            }
            @Deprecated("Deprecated in Android")
            override fun onError(utteranceId: String?) {
                runOnUiThread {
                    if (!destroyed && wakeEnabled && utteranceId == "wake-ack") startDictation()
                    else if (!destroyed && conversationMode && speechService == null) {
                        scheduleConversationRestart("La lecture vocale a été interrompue.")
                    }
                }
            }
        })
        val languageResult = engine.setLanguage(Locale.FRENCH)
        when (languageResult) {
            TextToSpeech.LANG_MISSING_DATA -> ttsStatusMessage = "Les données de la voix française manquent. Installe le français dans les paramètres de synthèse vocale Android."
            TextToSpeech.LANG_NOT_SUPPORTED -> ttsStatusMessage = "Le moteur vocal installé ne prend pas en charge le français."
            else -> {
                ttsReady = true
                ttsStatusMessage = "Voix française prête."
                engine.setSpeechRate(0.95f)
            }
        }
        runOnUiThread {
            if (!destroyed) {
                ttsTestButton.isEnabled = ttsReady
                statusText.text = ttsStatusMessage
            }
        }
    }

    private fun speakText(text: String, utteranceId: String): Boolean {
        val engine = textToSpeech
        if (!ttsReady || engine == null) return false
        return try {
            val result = engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
            if (result == TextToSpeech.SUCCESS) true else {
                ttsStatusMessage = "Le moteur vocal a refusé de lire le texte (code $result)."
                false
            }
        } catch (error: Exception) {
            ttsStatusMessage = "Erreur de lecture vocale : ${error.message ?: error.javaClass.simpleName}"
            false
        }
    }

    private fun testFrenchVoice() {
        if (!ttsReady) {
            statusText.text = ttsStatusMessage
            return
        }
        val spoken = speakText("Bonjour. Je suis Jarvis. Ma voix française fonctionne correctement.", "french-voice-test")
        statusText.text = if (spoken) "Test vocal lancé : écoute la phrase de JARVIS." else ttsStatusMessage
    }

    /** Ferme ensemble le flux audio et le recognizer natif qui lui appartient. */
    private fun releaseSpeechResources(expectedService: SpeechService? = null) {
        val currentService = speechService
        if (expectedService != null && currentService !== expectedService) return

        // Détacher d'abord les références évite qu'un ancien callback ferme une nouvelle session.
        speechService = null
        val recognizer = activeRecognizer
        activeRecognizer = null

        try { currentService?.shutdown() } catch (_: Exception) { }
        try { recognizer?.close() } catch (_: Exception) { }
    }

    override fun onResume() {
        super.onResume()
        if (::accessibilityButton.isInitialized) {
            accessibilityButton.text = if (JarvisAccessibilityService.isEnabled(this)) {
                "ACCESSIBILITÉ JARVIS — ACTIVÉE"
            } else {
                "ACTIVER LE CONTRÔLE AVANCÉ DU TÉLÉPHONE"
            }
        }
        if (VoiceSessionService.isServiceActive) {
            wakeEnabled = VoiceSessionService.isRunning
            conversationMode = VoiceSessionService.isRunning
            wakeButton.isEnabled = true
            wakeButton.text = if (VoiceSessionService.isRunning) "FERMER LA CONVERSATION" else "DÉSACTIVER LA VEILLE"
            statusText.text = if (VoiceSessionService.isRunning) {
                "La conversation JARVIS continue en arrière-plan."
            } else {
                "JARVIS est en veille locale. Dis « Jarvis, une fois »."
            }
            setOrbState(if (VoiceSessionService.isRunning) "listening" else "idle")
            refreshComposerAction()
        } else if (wakeModeEnabled && model != null &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            startStandbyService()
        }
    }

    override fun onPause() {
        // La session vocale appartient au service, pas à l'écran.
        super.onPause()
    }

    override fun onDestroy() {
        destroyed = true
        if (stopReceiverRegistered) {
            try { unregisterReceiver(stopSessionReceiver) } catch (_: IllegalArgumentException) { }
            try { unregisterReceiver(voiceEventReceiver) } catch (_: IllegalArgumentException) { }
            stopReceiverRegistered = false
        }
        orbAnimator?.cancel()
        orbAnimator = null
        conversationMode = false
        voiceRestartAttempts = 0
        cancelTurnSilenceTimer()
        val service = speechService
        wakeEnabled = false
        try { service?.cancel() } catch (_: Exception) { }
        releaseSpeechResources(service)
        worker.shutdownNow()
        localAiWorker.shutdownNow()
        audioStopExecutor.shutdownNow()
        try { model?.close() } catch (_: Exception) { }
        model = null
        textToSpeech?.shutdown()
        geminiEngine.close()
        super.onDestroy()
    }
}
