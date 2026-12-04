package com.jarvis.assistant

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.ActivityManager
import android.graphics.Color
import android.content.pm.PackageManager
import android.content.Intent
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
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject
import com.jarvis.assistant.ai.GeminiChatEngine
import com.openwakeword.OpenWakeWord
import com.jarvis.assistant.skills.JarvisSkillRegistry
import com.jarvis.assistant.skills.LocalSkillExecutor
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
        private const val MODEL_NAME = "vosk-model-small-fr-0.22"
        private const val MODEL_URL = "https://alphacephei.com/vosk/models/vosk-model-small-fr-0.22.zip"
        private const val SAMPLE_RATE = 16000.0f
    }

    private lateinit var statusText: TextView
    private lateinit var transcriptText: TextView
    private lateinit var deviceInfoText: TextView
    private lateinit var dictationButton: Button
    private lateinit var wakeButton: Button
    private lateinit var catalogButton: Button
    private lateinit var onlineAiButton: Button
    private lateinit var geminiTestButton: Button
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
    private var wakeDetector: OpenWakeWord? = null
    @Volatile private var wakeEnabled = false
    @Volatile private var wakeAwaitingCommand = false
    @Volatile private var conversationMode = false
    private val conversationHandler = Handler(Looper.getMainLooper())
    private var turnSilenceRunnable: Runnable? = null
    private var pendingWakeStart = false
    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor()
    // L'arrêt audio ne doit jamais attendre un téléchargement ou une requête réseau.
    private val audioStopExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val transcript = StringBuilder()
    @Volatile private var destroyed = false
    private var finishPhraseDetected = false
    @Volatile private var stopRequested = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        textToSpeech = TextToSpeech(this, this)
        geminiEngine = GeminiChatEngine({ GeminiKeyStore.read(this) })
        val density = resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()
        fun panelBackground(): android.graphics.drawable.GradientDrawable =
            android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.rgb(18, 31, 49))
                cornerRadius = dp(22).toFloat()
                setStroke(dp(1), Color.rgb(37, 58, 82))
            }
        fun label(text: String, size: Float, color: Int, bold: Boolean = false) =
            TextView(this).apply {
                this.text = text
                textSize = size
                setTextColor(color)
                if (bold) setTypeface(null, android.graphics.Typeface.BOLD)
            }

        statusText = label("Préparation de JARVIS…", 14f, Color.rgb(127, 211, 255), true).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(8))
        }
        transcriptText = label(
            "Notre conversation apparaîtra ici.\n\nDis « Hey Jarvis » pour commencer.",
            16f, Color.rgb(226, 237, 248)
        ).apply { setPadding(dp(16), dp(16), dp(16), dp(16)) }
        deviceInfoText = label(buildDeviceDiagnostics(), 11f, Color.rgb(153, 174, 197))
            .apply { setPadding(dp(4), dp(8), dp(4), dp(8)) }

        wakeButton = Button(this).apply {
            text = "JARVIS\\nCOMMENCER À PARLER"
            textSize = 17f
            setTextColor(Color.WHITE)
            isAllCaps = false
            background = android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.rgb(20, 126, 190), Color.rgb(33, 72, 139))
            ).apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setStroke(dp(3), Color.rgb(88, 198, 255))
            }
            setOnClickListener { onWakeButtonPressed() }
        }
        dictationButton = Button(this).apply {
            text = "Démarrer une dictée longue"
            isEnabled = false
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = panelBackground()
            setOnClickListener { onDictationButtonPressed() }
        }
        catalogText = label(
            "Skills intégrés : conversation, étude, explications et analyse.\\nCatalogue Supabase : synchronisation en attente.",
            12f, Color.rgb(168, 190, 211)
        ).apply { setPadding(dp(12), dp(8), dp(12), dp(8)) }
        catalogButton = Button(this).apply {
            text = "Gérer les skills"
            isAllCaps = false
            setOnClickListener { if (remoteSkills.isEmpty()) loadSkillCatalog() else showSkillManager() }
        }
        onlineAiButton = Button(this).apply {
            text = if (geminiEngine.isAvailable) "Configurer le cerveau Gemini" else "Connecter Gemini"
            isAllCaps = false
            setOnClickListener { showGeminiKeyDialog() }
        }
        geminiTestButton = Button(this).apply {
            text = "Tester la connexion Gemini"
            isEnabled = geminiEngine.isAvailable
            isAllCaps = false
            setOnClickListener { testGeminiConnection() }
        }
        ttsTestButton = Button(this).apply {
            text = "Tester la voix française"
            isAllCaps = false
            setOnClickListener { testFrenchVoice() }
        }

        val conversationPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = panelBackground()
            setPadding(dp(4), dp(4), dp(4), dp(4))
            addView(transcriptText)
        }
        val titleBlock = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(label("JARVIS", 27f, Color.WHITE, true))
            addView(label("TON ASSISTANT PERSONNEL", 10f, Color.rgb(111, 190, 235), true))
        }
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(titleBlock, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(label("● LOCAL + IA", 11f, Color.rgb(100, 221, 170), true))
        }
        val hero = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(0, dp(20), 0, dp(18))
            addView(label("Bonjour. Je suis à ton écoute.", 19f, Color.WHITE, true))
            addView(label("Parle naturellement, je m'occupe du reste.", 12f, Color.rgb(166, 188, 211)).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(6), 0, dp(16))
            })
            addView(wakeButton, LinearLayout.LayoutParams(dp(174), dp(174)))
            addView(label("Dis « Hey Jarvis » pour m'appeler.", 12f, Color.rgb(130, 201, 240)).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(12), 0, dp(4))
            })
        }
        val conversationHeader = label("CONVERSATION", 11f, Color.rgb(112, 191, 235), true).apply {
            setPadding(dp(4), dp(16), dp(4), dp(8))
        }
        val settingsHeader = label("RÉGLAGES ET OUTILS", 11f, Color.rgb(112, 191, 235), true).apply {
            setPadding(dp(4), dp(18), dp(4), dp(6))
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(22), dp(20), dp(28))
            addView(topBar)
            addView(statusText)
            addView(hero)
            addView(conversationHeader)
            addView(conversationPanel)
            addView(dictationButton, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(52)
            ).apply { topMargin = dp(12) })
            addView(settingsHeader)
            addView(onlineAiButton)
            addView(geminiTestButton)
            addView(ttsTestButton)
            addView(catalogButton)
            addView(catalogText)
            addView(label("DIAGNOSTIC DU TÉLÉPHONE", 10f, Color.rgb(112, 191, 235), true))
            addView(deviceInfoText)
        }
        val page = ScrollView(this).apply {
            setBackgroundColor(Color.rgb(7, 15, 27))
            addView(content)
        }
        setContentView(page)
        val skillPrefs = getSharedPreferences("jarvis_skill_settings", MODE_PRIVATE)
        JarvisSkillRegistry.all().forEach { skill ->
            val localEnabled = skillPrefs.getBoolean(skill.id, true)
            JarvisSkillRegistry.setEnabled(skill.id, localEnabled)
        }
        prepareOfflineModel()
        loadSkillCatalog()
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
            "Mémoire autorisée par Android pour l'application : ${activityManager.memoryClass} Mo\n" +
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

    private fun onWakeButtonPressed() {
        // Une seule activation ouvre une vraie session de conversation.
        // Aucun mot-clé « Hey Jarvis » n'est ensuite nécessaire entre les échanges.
        if (wakeEnabled) {
            wakeEnabled = false
            wakeAwaitingCommand = false
            conversationMode = false
            cancelTurnSilenceTimer()
            stopService(Intent(this, VoiceSessionService::class.java))
            wakeButton.text = "COMMENCER À PARLER"
            statusText.text = "Conversation fermée. Le microphone est arrêté."
            val current = speechService
            if (current != null) stopDictation(byVoice = false)
            audioStopExecutor.execute { try { wakeDetector?.stop() } catch (_: Exception) { } }
            return
        }
        if (model == null || !ttsReady) {
            statusText.text = "Attends que le modèle français et la voix soient prêts."
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingWakeStart = true
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), AUDIO_PERMISSION_REQUEST)
            return
        }
        wakeEnabled = true
        wakeAwaitingCommand = true
        conversationMode = true
        wakeButton.text = "FERMER LA CONVERSATION"
        statusText.text = "Conversation active. Parle naturellement, je t'écoute."
        val serviceIntent = Intent(this, VoiceSessionService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(serviceIntent) else startService(serviceIntent)
        startDictation()
    }

    private fun startWakeDetection() {
        if (!wakeEnabled && speechService != null) return
        try {
            if (wakeDetector == null) {
                wakeDetector = OpenWakeWord.Builder(this)
                    .setModel(OpenWakeWord.BuiltInModel.HEY_JARVIS)
                    .setThreshold(0.5f)
                    .setDebounceMs(2500L)
                    .build()
            }
            wakeEnabled = true
            wakeAwaitingCommand = false
            wakeButton.text = "FERMER LA CONVERSATION"
            statusText.text = "En veille locale : prononce « Hey Jarvis »."
            wakeDetector?.start {
                if (!wakeEnabled || wakeAwaitingCommand || speechService != null) return@start
                wakeAwaitingCommand = true
                conversationMode = true
                statusText.text = "Mot-clé détecté. Je prépare le microphone…"
                audioStopExecutor.execute {
                    try {
                        wakeDetector?.stop()
                    } finally {
                        runOnUiThread {
                            if (destroyed || !wakeEnabled) return@runOnUiThread
                            vibrateForWake()
                            if (!speakText("Oui, je t'écoute.", "wake-ack")) {
                                startDictation()
                            }
                        }
                    }
                }
            }
        } catch (error: Exception) {
            wakeEnabled = false
            wakeButton.text = "RÉESSAYER « HEY JARVIS »"
            statusText.text = "Détection impossible : " + (error.message ?: error.javaClass.simpleName)
        }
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
        if (wakeDetector == null || !wakeEnabled) {
            onPaused()
            return
        }
        wakeAwaitingCommand = true
        audioStopExecutor.execute {
            try {
                wakeDetector?.stop()
            } finally {
                runOnUiThread { if (!destroyed) onPaused() }
            }
        }
    }

    private fun resumeWakeDetectionAfterSpeech() {
        if (!wakeEnabled || destroyed || speechService != null) return
        wakeAwaitingCommand = false
        startWakeDetection()
    }

    private fun onDictationButtonPressed() {
        if (speechService != null) {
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
            statusText.text = "J'écoute en continu. Tu peux faire de longues pauses."
            service.startListening(object : RecognitionListener {
                override fun onPartialResult(hypothesis: String?) {
                    val text = extractText(hypothesis, "partial")
                    if (text.isNotBlank()) runOnUiThread {
                        if (!destroyed) {
                            cancelTurnSilenceTimer()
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
                                askGemini(prompt)
                            } else if (!isSleepCommand(prompt)) {
                                askGemini(prompt)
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
                        statusText.text = "Erreur de reconnaissance : " +
                            (exception?.message ?: "inconnue")
                    }
                }

                override fun onTimeout() {
                    runOnUiThread {
                        if (!destroyed) {
                            statusText.text = "Le moteur vocal a interrompu l'écoute. Tu peux recommencer."
                            releaseSpeechResources(service)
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
            statusText.text = "Impossible de démarrer le microphone : " +
                (error.message ?: error.javaClass.simpleName)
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
                text = "Crée une clé dans Google AI Studio, puis colle-la ici. Elle sera chiffrée sur ce téléphone."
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
                            onlineAiButton.text = "CLÉ GEMINI ENREGISTRÉE — À TESTER"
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
                onlineAiButton.text = "CONFIGURER GEMINI"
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
                    askGemini(
                        "Voici l'énoncé du devoir que j'ai dicté et que je viens de confirmer. " +
                        "Résous toutes les questions dans l'ordre, explique les étapes simplement, " +
                        "et signale clairement toute information manquante.\n\n" + confirmed
                    )
                }
            }
            .show()
    }

    private fun askGemini(prompt: String) {
        // Les Skills locaux prioritaires s'exécutent sur le téléphone, sans appel réseau.
        val localSkillAnswer = runCatching { LocalSkillExecutor.execute(this, prompt) }
            .getOrElse { error -> "Le Skill local a rencontré une erreur : ${error.message ?: "erreur inconnue"}" }
        if (localSkillAnswer != null) {
            transcriptText.text = "TOI :\\n$prompt\\n\\nJARVIS :\\n$localSkillAnswer"
            statusText.text = "Skill local exécuté sur le téléphone."
            if (!speakText(localSkillAnswer, "jarvis-local-skill")) {
                statusText.text = "Résultat affiché. " + ttsStatusMessage
                if (conversationMode) startDictation()
            }
            return
        }

        if (!geminiEngine.isAvailable) {
            statusText.text = "Cerveau en ligne non configuré. Appuie sur CONFIGURER LE CERVEAU EN LIGNE."
            if (!speakText("Je suis prêt, mais le cerveau en ligne n'est pas encore configuré.", "gemini-not-configured") && conversationMode) startDictation()
            return
        }

        val activeSkills = JarvisSkillRegistry.selectFor(prompt).joinToString(", ") { it.name }
        statusText.text = "JARVIS réfléchit… Skills activés : $activeSkills"
        geminiEngine.generate(prompt) { result ->
            runOnUiThread {
                if (destroyed) return@runOnUiThread
                result.onSuccess { answer ->
                    transcriptText.text = "TOI :\n$prompt\n\nJARVIS :\n$answer"
                    statusText.text = "Réponse reçue de Gemini."
                    if (!speakText(answer, "jarvis-answer")) {
                        statusText.text = "Réponse reçue et affichée. " + ttsStatusMessage
                        if (conversationMode) startDictation()
                    }
                }.onFailure { error ->
                    statusText.text = "Gemini indisponible : " + (error.message ?: "erreur réseau") +
                        ". Le cerveau local sera ajouté comme secours."
                    if (!speakText("Je n'arrive pas à joindre le cerveau en ligne. Réessaie quand la connexion sera disponible.", "gemini-error") && conversationMode) startDictation()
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
        conversationHandler.postDelayed(task, 1400L)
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
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                if (pendingWakeStart) {
                    pendingWakeStart = false
                    wakeEnabled = true
                    wakeAwaitingCommand = true
                    conversationMode = true
                    wakeButton.text = "FERMER LA CONVERSATION"
                    statusText.text = "Conversation active. Parle naturellement, je t'écoute."
                    startDictation()
                } else {
                    startDictation()
                }
            } else {
                statusText.text = "Autorisation du microphone refusée."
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
            override fun onStart(utteranceId: String?) { }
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

    override fun onPause() {
        // Ne pas arrêter la session lorsque l'utilisateur change d'application.
        super.onPause()
    }

    override fun onDestroy() {
        destroyed = true
        stopService(Intent(this, VoiceSessionService::class.java))
        conversationMode = false
        cancelTurnSilenceTimer()
        val service = speechService
        wakeEnabled = false
        try { wakeDetector?.release() } catch (_: Exception) { }
        wakeDetector = null
        try { service?.cancel() } catch (_: Exception) { }
        releaseSpeechResources(service)
        worker.shutdownNow()
        audioStopExecutor.shutdownNow()
        try { model?.close() } catch (_: Exception) { }
        model = null
        textToSpeech?.shutdown()
        geminiEngine.close()
        super.onDestroy()
    }
}
