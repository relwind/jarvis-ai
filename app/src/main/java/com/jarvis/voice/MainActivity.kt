package com.jarvis.voice

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.View
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import org.nehuatl.llamacpp.LlamaHelper
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors

/**
 * JARVIS : l'interface (assets/jarvis.html) tourne dans une WebView.
 * Cette activité fournit le « pont » JarvisNative : micro (reconnaissance vocale d'Android,
 * écouteur Bluetooth compris), voix (synthèse vocale d'Android) et cerveau Claude.
 */
class MainActivity : Activity(), TextToSpeech.OnInitListener {

    private companion object {
        const val PAGE = "file:///android_asset/jarvis.html"
        const val REQUEST_AUDIO = 2001
        const val REQUEST_MODEL = 2002
        const val CLOSE_PANELS_JS =
            "(function(){var s=document.getElementById('sheet'),v=document.getElementById('voice')," +
            "a=document.getElementById('app');if(a&&a.classList.contains('nav')){a.classList.remove('nav');return true;}" +
            "if((s&&!s.hidden)||(v&&!v.hidden)){document.dispatchEvent(new KeyboardEvent('keydown',{key:'Escape'}));return true;}" +
            "return false;})()"
    }

    private lateinit var web: WebView
    private lateinit var btMic: BluetoothMic
    private val ui = Handler(Looper.getMainLooper())
    private val pool = Executors.newCachedThreadPool()
    @Volatile private var destroyed = false

    // ----- Voix -----
    private var tts: TextToSpeech? = null
    @Volatile private var ttsReady = false
    private var ttsTriedDefault = false
    private var utteranceCounter = 0
    @Volatile private var lastUtterance = ""

    // ----- Dictée -----
    private var recognizer: SpeechRecognizer? = null
    private var dictating = false
    private var dictationSeq = 0
    private var partial = ""
    private val stopConversation = Runnable { ConversationService.stop(this@MainActivity) }

    // ----- Cerveau local (Qwen3 en .gguf choisi par l'utilisateur) -----
    private val localScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val localFlow = MutableSharedFlow<LlamaHelper.LLMEvent>(
        replay = 0, extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    private var llama: LlamaHelper? = null
    @Volatile private var localReady = false
    @Volatile private var localBusy = false
    private var pendingModelId: String? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val bg = Color.parseColor("#F7F5F0")
        window.statusBarColor = bg
        window.navigationBarColor = bg
        window.decorView.systemUiVisibility =
            View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        btMic = BluetoothMic(this)
        createTts("com.google.android.tts")

        web = WebView(this)
        web.setBackgroundColor(bg)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.mediaPlaybackRequiresUserGesture = false
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString().orEmpty()
                return !url.startsWith("file:///android_asset/")
            }
        }
        web.webChromeClient = WebChromeClient()
        web.addJavascriptInterface(NativeBridge(), "JarvisNative")
        setContentView(web)
        web.loadUrl(PAGE)
    }

    // ---------- Échanges avec la page ----------

    private fun js(code: String) {
        ui.post { if (!destroyed) web.evaluateJavascript(code, null) }
    }

    private fun resolve(id: String, json: JSONObject = JSONObject()) =
        js("JarvisBridge._resolve(${JSONObject.quote(id)}, ${JSONObject.quote(json.toString())})")

    private fun reject(id: String, message: String) =
        js("JarvisBridge._reject(${JSONObject.quote(id)}, ${JSONObject.quote(message)})")

    private fun emit(event: String, json: JSONObject = JSONObject()) =
        js("JarvisBridge._emit(${JSONObject.quote(event)}, ${JSONObject.quote(json.toString())})")

    private inner class NativeBridge {
        @JavascriptInterface
        fun call(method: String, argsJson: String, id: String) {
            val args = try { JSONObject(argsJson) } catch (_: Exception) { JSONObject() }
            try {
                when (method) {
                    "getInfo" -> pool.execute {
                        resolve(
                            id,
                            JSONObject()
                                .put("stt", SpeechRecognizer.isRecognitionAvailable(this@MainActivity))
                                .put("tts", true)
                                .put("local", localReady)
                                .put("skills", false)
                                .put("claude", true)
                                .put("claudeKey", ClaudeKeyStore.has(this@MainActivity))
                                .put("version", "7")
                        )
                    }
                    "setClaudeKey" -> pool.execute {
                        try {
                            val key = args.optString("key").trim()
                            if (key.isEmpty()) throw IllegalArgumentException("Colle d'abord ta clé.")
                            ClaudeKeyStore.save(this@MainActivity, key)
                            resolve(id)
                        } catch (error: Exception) {
                            reject(id, error.message ?: "Impossible d'enregistrer la clé.")
                        }
                    }
                    "claudeGenerate" -> generateWithClaude(id, args)
                    "speak" -> ui.post {
                        speakNow(args.optString("text"), args.optString("lang", "fr-FR"), args.optDouble("rate", 1.0).toFloat())
                        resolve(id)
                    }
                    "stopSpeaking" -> ui.post {
                        try { tts?.stop() } catch (_: Exception) { }
                        resolve(id)
                    }
                    "startDictation" -> ui.post { beginDictation(id, args.optString("lang", "fr-FR")) }
                    "stopDictation" -> ui.post { stopDictation(id) }
                    "loadLocal" -> ui.post { loadLocalModel(id) }
                    "localStatus" -> resolve(
                        id,
                        JSONObject().put("ready", localReady)
                            .put("message", if (localReady) "Cerveau local prêt." else "Pas encore chargé.")
                    )
                    "localGenerate" -> generateLocally(id, args)
                    "getSkills" -> resolve(id, JSONObject().put("skills", org.json.JSONArray()))
                    else -> reject(id, "Fonction inconnue : $method")
                }
            } catch (error: Exception) {
                reject(id, error.message ?: "Erreur dans l'app")
            }
        }
    }

    // ---------- Cerveau Claude ----------

    private fun generateWithClaude(id: String, args: JSONObject) {
        val key = ClaudeKeyStore.read(this)
        if (key == null) {
            reject(id, "Ajoute ta clé API Claude dans les paramètres.")
            return
        }
        val history = ArrayList<Pair<String, String>>()
        val turns = args.optJSONArray("turns")
        if (turns != null) {
            for (i in 0 until turns.length()) {
                val turn = turns.optJSONObject(i) ?: continue
                val content = turn.optString("content")
                if (content.isNotBlank()) history.add(turn.optString("role", "user") to content)
            }
        }
        val system = args.optString("system").ifBlank { null }
        val model = if (args.optString("tier") == "quick" || args.optString("tier").isEmpty())
            ClaudeClient.MODEL_FAST else ClaudeClient.MODEL_STRONG
        pool.execute {
            try {
                val direct = VoiceCommands.handle(this@MainActivity, history)
                if (direct != null) {
                    resolve(id, JSONObject().put("text", direct))
                    return@execute
                }
                val reply = ClaudeClient.generate(
                    key, model, history, system = system,
                    onPartial = { soFar -> emit("claudeText", JSONObject().put("text", soFar)) }
                ) { notice -> emit("claudeNotice", JSONObject().put("message", notice)) }
                resolve(id, JSONObject().put("text", reply.text))
            } catch (error: Exception) {
                reject(id, error.message ?: "Claude n'a pas répondu.")
            }
        }
    }

    // ---------- Cerveau local ----------

    private fun loadLocalModel(id: String) {
        if (localReady) {
            resolve(id, JSONObject().put("ready", true).put("message", "Cerveau local prêt."))
            return
        }
        val saved = getSharedPreferences("jarvis_local", MODE_PRIVATE).getString("model_uri", null)
        if (saved != null) {
            startLocalLoad(id, saved)
            return
        }
        pendingModelId = id
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        try {
            startActivityForResult(intent, REQUEST_MODEL)
        } catch (_: Exception) {
            pendingModelId = null
            reject(id, "Impossible d'ouvrir le sélecteur de fichiers.")
        }
    }

    @Deprecated("Deprecated in Android")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_MODEL) return
        val id = pendingModelId ?: return
        pendingModelId = null
        val uri = data?.data
        if (resultCode != RESULT_OK || uri == null) {
            resolve(id, JSONObject().put("ready", false).put("message", "Aucun fichier choisi."))
            return
        }
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: Exception) { }
        getSharedPreferences("jarvis_local", MODE_PRIVATE).edit().putString("model_uri", uri.toString()).apply()
        startLocalLoad(id, uri.toString())
    }

    private fun startLocalLoad(id: String, uri: String) {
        emit("localProgress", JSONObject().put("message", "Chargement du cerveau local… (jusqu'à une minute)"))
        pool.execute {
            try {
                val helper = LlamaHelper(contentResolver, localScope, localFlow)
                llama = helper
                helper.load(path = uri, contextLength = 2048) {
                    localReady = true
                    resolve(id, JSONObject().put("ready", true).put("message", "Cerveau local prêt."))
                }
            } catch (error: Throwable) {
                localReady = false
                getSharedPreferences("jarvis_local", MODE_PRIVATE).edit().remove("model_uri").apply()
                reject(id, "Le modèle n'a pas pu être chargé : ${error.message ?: "erreur inconnue"}. Choisis à nouveau le fichier.")
            }
        }
    }

    /** Format de conversation de Qwen3, avec la « réflexion » désactivée pour répondre vite. */
    private fun buildQwenPrompt(args: JSONObject): String {
        val system = args.optString("system").take(1800)
        val turns = ArrayList<Pair<String, String>>()
        val array = args.optJSONArray("turns")
        if (array != null) {
            for (i in 0 until array.length()) {
                val turn = array.optJSONObject(i) ?: continue
                val content = turn.optString("content")
                if (content.isNotBlank()) turns.add(turn.optString("role", "user") to content)
            }
        }
        val kept = ArrayList<Pair<String, String>>()
        var total = 0
        for (turn in turns.asReversed()) {
            val size = minOf(turn.second.length, 1200)
            if (total + size > 2500 && kept.isNotEmpty()) break
            kept.add(0, turn.first to turn.second.take(1200))
            total += size
        }
        val sb = StringBuilder()
        if (system.isNotBlank()) sb.append("<|im_start|>system\n").append(system).append("<|im_end|>\n")
        for ((role, content) in kept) {
            sb.append("<|im_start|>").append(if (role == "assistant") "assistant" else "user").append("\n")
                .append(content).append("<|im_end|>\n")
        }
        sb.append("<|im_start|>assistant\n<think>\n\n</think>\n\n")
        return sb.toString()
    }

    private fun generateLocally(id: String, args: JSONObject) {
        val helper = llama
        if (!localReady || helper == null) {
            reject(id, "Charge d'abord le cerveau local dans les paramètres.")
            return
        }
        if (localBusy) {
            reject(id, "Le cerveau local est déjà en train de répondre.")
            return
        }
        val prompt = buildQwenPrompt(args)
        localBusy = true
        pool.execute {
            val text = StringBuilder()
            val done = CountDownLatch(1)
            var problem: String? = null
            val collector = localScope.launch {
                localFlow.collect { event ->
                    when (event) {
                        is LlamaHelper.LLMEvent.Ongoing -> {
                            text.append(event.word)
                            if (text.contains("<|im_end|>") || text.length > 1200) {
                                try { helper.abort() } catch (_: Throwable) { }
                                done.countDown()
                            }
                        }
                        is LlamaHelper.LLMEvent.Done -> done.countDown()
                        is LlamaHelper.LLMEvent.Error -> {
                            problem = event.message.toString()
                            done.countDown()
                        }
                        else -> Unit
                    }
                }
            }
            try {
                Thread.sleep(150)
                localScope.launch { helper.predict(prompt) }
                val finished = done.await(240, TimeUnit.SECONDS)
                if (!finished) try { helper.abort() } catch (_: Throwable) { }
                try { helper.stopPrediction() } catch (_: Throwable) { }
                var out = text.toString()
                val end = out.indexOf("<|im_end|>")
                if (end >= 0) out = out.substring(0, end)
                val think = out.lastIndexOf("</think>")
                if (think >= 0) out = out.substring(think + 8)
                out = out.replace("<think>", "").trim()
                val error = problem
                if (out.isBlank()) {
                    reject(id, error ?: "Le cerveau local n'a rien répondu.")
                } else {
                    resolve(id, JSONObject().put("text", out).put("truncated", !finished))
                }
            } catch (error: Throwable) {
                reject(id, error.message ?: "Le cerveau local a échoué.")
            } finally {
                collector.cancel()
                localBusy = false
            }
        }
    }

    // ---------- Dictée (reconnaissance vocale d'Android) ----------

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) = Unit
        override fun onBeginningOfSpeech() = Unit
        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() = Unit
        override fun onEvent(eventType: Int, params: Bundle?) = Unit

        override fun onPartialResults(partialResults: Bundle?) {
            val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull().orEmpty()
            if (dictating && text.isNotBlank()) {
                partial = text
                emit("dictation", JSONObject().put("text", text).put("final", false))
            }
        }

        override fun onResults(results: Bundle?) {
            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull().orEmpty().ifBlank { partial }
            ui.post { endDictation(text) }
        }

        override fun onError(error: Int) {
            when (error) {
                SpeechRecognizer.ERROR_CLIENT -> Unit
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT ->
                    ui.post { endDictation(partial) }
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> ui.post { failDictation("permission") }
                SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT, SpeechRecognizer.ERROR_SERVER ->
                    ui.post { failDictation("La reconnaissance vocale de Google a besoin d'Internet.") }
                else -> ui.post { failDictation("La reconnaissance vocale a échoué (code $error).") }
            }
        }
    }

    private fun beginDictation(id: String, lang: String) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            val needed = ArrayList<String>()
            needed.add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= 31 &&
                checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.BLUETOOTH_CONNECT)
            }
            requestPermissions(needed.toTypedArray(), REQUEST_AUDIO)
            resolve(id)
            emit("dictationError", JSONObject().put("message", "permission"))
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            reject(id, "La reconnaissance vocale d'Android est introuvable. Installe ou active l'application Google.")
            return
        }
        // Écran éteint : le service garde l'app en vie ; il s'arrête après 10 min sans nouvelle écoute.
        ui.removeCallbacks(stopConversation)
        ConversationService.start(this)
        ui.postDelayed(stopConversation, 10 * 60 * 1000L)
        releaseDictation()
        dictating = true
        partial = ""
        val seq = ++dictationSeq
        pool.execute {
            btMic.connect()
            ui.post {
                if (destroyed || !dictating || seq != dictationSeq) {
                    btMic.release()
                    return@post
                }
                resolve(id)
                ui.postDelayed({ launchRecognizer(lang, seq) }, 200)
            }
        }
    }

    private fun launchRecognizer(lang: String, seq: Int) {
        if (!dictating || destroyed || seq != dictationSeq) return
        try {
            val rec = SpeechRecognizer.createSpeechRecognizer(this)
            rec.setRecognitionListener(listener)
            recognizer = rec
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2500L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 2000L)
                putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            }
            rec.startListening(intent)
        } catch (_: Exception) {
            failDictation("Impossible de démarrer la reconnaissance vocale d'Android.")
        }
    }

    private fun stopDictation(id: String) {
        try { recognizer?.stopListening() } catch (_: Exception) { }
        resolve(id)
        val seq = dictationSeq
        ui.postDelayed({ if (dictating && seq == dictationSeq) endDictation(partial) }, 2500)
    }

    /** Rend le micro (et l'écouteur Bluetooth) sans rien dire à la page. */
    private fun releaseDictation() {
        dictating = false
        val rec = recognizer
        recognizer = null
        if (rec != null) {
            try { rec.cancel() } catch (_: Exception) { }
            try { rec.destroy() } catch (_: Exception) { }
        }
        btMic.release()
    }

    private fun endDictation(finalText: String?) {
        if (!dictating) return
        releaseDictation()
        if (!finalText.isNullOrBlank()) {
            emit("dictation", JSONObject().put("text", finalText).put("final", true))
        }
        emit("dictationEnd")
    }

    private fun failDictation(message: String) {
        if (!dictating) return
        releaseDictation()
        emit("dictationError", JSONObject().put("message", message))
    }

    // ---------- Voix de JARVIS ----------

    /** Essaie d'abord la voix de Google (plus naturelle), puis celle du téléphone. */
    private fun createTts(engineName: String?) {
        ttsReady = false
        tts = if (engineName == null) TextToSpeech(this, this) else TextToSpeech(this, this, engineName)
    }

    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS && !ttsTriedDefault) {
            ttsTriedDefault = true
            ui.post {
                if (destroyed) return@post
                try { tts?.shutdown() } catch (_: Exception) { }
                createTts(null)
            }
            return
        }
        val engine = tts
        if (status != TextToSpeech.SUCCESS || engine == null) return
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                emit("speechStart")
            }

            override fun onDone(utteranceId: String?) {
                if (utteranceId == lastUtterance) emit("speechEnd")
            }

            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                if (utteranceId == lastUtterance) emit("speechEnd")
            }

            @Deprecated("Deprecated in Android")
            override fun onError(utteranceId: String?) {
                if (utteranceId == lastUtterance) emit("speechEnd")
            }
        })
        ttsReady = true
    }

    private fun pickBestVoice(engine: TextToSpeech, language: String) {
        try {
            val best = engine.voices
                ?.filter { it.locale.language == language && it.features?.contains("notInstalled") != true }
                ?.maxByOrNull {
                    it.quality + (if (it.locale.country == "FR" || it.locale.country == "US") 10 else 0) -
                        (if (it.isNetworkConnectionRequired) 150 else 0)
                }
            if (best != null) engine.voice = best
        } catch (_: Exception) { }
    }

    private fun speakNow(text: String, lang: String, rate: Float) {
        val engine = tts
        val clean = SpeechText.clean(text)
        if (!ttsReady || engine == null || clean.isEmpty()) {
            emit("speechEnd")
            return
        }
        val language = if (lang.startsWith("en")) "en" else "fr"
        try {
            engine.setLanguage(if (language == "en") Locale.US else Locale.FRANCE)
            pickBestVoice(engine, language)
            engine.setSpeechRate((rate * 0.95f).coerceIn(0.5f, 2f))
            splitForSpeech(clean).forEachIndexed { index, chunk ->
                utteranceCounter++
                val id = "jarvis-$utteranceCounter"
                lastUtterance = id
                engine.speak(chunk, if (index == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, null, id)
            }
        } catch (_: Exception) {
            emit("speechEnd")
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

    // ---------- Cycle de vie ----------

    @Deprecated("Deprecated in Android")
    override fun onBackPressed() {
        web.evaluateJavascript(CLOSE_PANELS_JS) { result -> if (result != "true") finish() }
    }

    override fun onPause() {
        // Si le service tourne, la conversation continue écran éteint ; sinon on rend le micro.
        if (dictating && !ConversationService.running) endDictation(partial)
        super.onPause()
    }

    override fun onDestroy() {
        destroyed = true
        ui.removeCallbacks(stopConversation)
        ConversationService.stop(this)
        releaseDictation()
        try { tts?.stop(); tts?.shutdown() } catch (_: Exception) { }
        try { llama?.abort() } catch (_: Throwable) { }
        try { llama?.release() } catch (_: Throwable) { }
        localScope.cancel()
        pool.shutdown()
        web.destroy()
        super.onDestroy()
    }
}
