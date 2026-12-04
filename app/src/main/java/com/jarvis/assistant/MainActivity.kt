package com.jarvis.assistant

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : Activity(), TextToSpeech.OnInitListener {
    private val audioRequestCode = 1001
    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioExecutor = Executors.newSingleThreadExecutor()
    @Volatile private var activityDestroyed = false
    private var speechRecognizer: SpeechRecognizer? = null
    private var textToSpeech: TextToSpeech? = null
    private lateinit var statusText: TextView
    private lateinit var resultText: TextView
    private lateinit var listenButton: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        textToSpeech = TextToSpeech(this, this)
        statusText = TextView(this).apply {
            text = "JARVIS est prêt."
            textSize = 18f
            gravity = Gravity.CENTER
        }
        resultText = TextView(this).apply {
            text = "Ton message apparaîtra ici."
            textSize = 20f
            gravity = Gravity.CENTER
        }
        listenButton = Button(this).apply {
            text = "PARLER À JARVIS"
            setOnClickListener { beginVoiceTest() }
        }

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(28, 28, 28, 28)
            addView(statusText)
            addView(resultText)
            addView(listenButton)
        }
        setContentView(layout)
    }

    private fun beginVoiceTest() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            statusText.text = "Aucun service de reconnaissance vocale Android n'est disponible."
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), audioRequestCode)
            return
        }
        listenButton.isEnabled = false
        statusText.text = "Vérification du microphone…"
        audioExecutor.execute {
            val microphoneResult = testMicrophone()
            mainHandler.post {
                if (activityDestroyed) return@post
                if (microphoneResult != null) {
                    listenButton.isEnabled = true
                    statusText.text = microphoneResult
                } else {
                    startRecognition()
                }
            }
        }
    }

    // Opens the real microphone briefly, records a small buffer, then releases it
    // before SpeechRecognizer starts. This catches many device/permission/audio failures.
    private fun testMicrophone(): String? {
        val sampleRates = intArrayOf(16000, 44100, 48000)
        for (sampleRate in sampleRates) {
            val minBuffer = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuffer <= 0) continue

            var recorder: AudioRecord? = null
            try {
                recorder = AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuffer, sampleRate / 2)
                )
                if (recorder.state != AudioRecord.STATE_INITIALIZED) continue

                recorder.startRecording()
                if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) continue

                val audioBuffer = ShortArray(maxOf(1024, sampleRate / 8))
                val readCount = recorder.read(audioBuffer, 0, audioBuffer.size)
                if (readCount > 0) return null
            } catch (_: SecurityException) {
                return "Android refuse l'accès au microphone. Vérifie l'autorisation de JARVIS."
            } catch (_: Exception) {
                // Try the next common input sample rate.
            } finally {
                try {
                    if (recorder?.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                        recorder.stop()
                    }
                } catch (_: Exception) {
                }
                try {
                    recorder?.release()
                } catch (_: Exception) {
                }
            }
        }
        return "Le microphone ne fournit aucun son à Android. Vérifie le micro, l'accès micro du téléphone et ferme les applications d'appel ou d'enregistrement."
    }

    private fun startRecognition() {
        if (activityDestroyed) return
        try {
            speechRecognizer?.cancel()
            speechRecognizer?.destroy()
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this)
            val recognizer = speechRecognizer ?: run {
                listenButton.isEnabled = true
                statusText.text = "Impossible de créer le service vocal Android."
                return
            }

            recognizer.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    statusText.text = "J'écoute… Prends ton temps, je laisse une pause avant de terminer."
                }

                override fun onBeginningOfSpeech() {
                    statusText.text = "Je t'entends… continue."
                }

                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit

                override fun onEndOfSpeech() {
                    statusText.text = "J'ai reçu ta voix. Je cherche les mots…"
                }

                override fun onError(error: Int) {
                    listenButton.isEnabled = true
                    statusText.text = when (error) {
                        SpeechRecognizer.ERROR_AUDIO -> "Le test micro a réussi, mais le service vocal Android n'a pas pu traiter l'audio (code 3)."
                        SpeechRecognizer.ERROR_CLIENT -> "Le service vocal Android s'est arrêté (code 5)."
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Android a refusé l'accès au microphone. Vérifie l'autorisation de JARVIS."
                        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Le service vocal ne répond pas sur Internet. Vérifie ta connexion."
                        SpeechRecognizer.ERROR_NO_MATCH -> "Je n'ai pas reconnu de mots. Parle clairement et près du micro."
                        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Le service vocal est déjà occupé. Attends quelques secondes."
                        SpeechRecognizer.ERROR_SERVER -> "Le serveur de reconnaissance vocale a échoué. Réessaie avec une connexion stable."
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Je n'ai détecté aucune parole. Appuie sur le bouton puis parle."
                        12 -> "La langue française n'est pas prise en charge par le service vocal installé."
                        13 -> "Le pack de langue française n'est pas disponible dans le service vocal."
                        else -> "Le service vocal Android a renvoyé l'erreur $error."
                    }
                }

                override fun onResults(results: Bundle?) {
                    val phrase = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull().orEmpty()
                    resultText.text = if (phrase.isBlank()) "Aucune phrase reconnue." else phrase
                    statusText.text = if (phrase.isBlank()) "Le service vocal n'a renvoyé aucun texte." else "Message reçu."
                    listenButton.isEnabled = true
                    if (phrase.isNotBlank()) {
                        textToSpeech?.speak("J'ai compris : $phrase", TextToSpeech.QUEUE_FLUSH, null, "jarvis-confirm")
                    }
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    val partial = partialResults
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                    if (!partial.isNullOrBlank()) resultText.text = partial
                }

                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "fr-FR")
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "fr-FR")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                // Demande au service vocal de laisser une fenêtre d'écoute plus longue.
                // Ces valeurs restent des indications : certains services Android les ignorent.
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 30000L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 5000L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 8000L)
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false)
            }

            statusText.text = "Connexion au service vocal…"
            recognizer.startListening(intent)
        } catch (exception: Exception) {
            listenButton.isEnabled = true
            statusText.text = "Impossible de lancer l'écoute : ${exception.javaClass.simpleName}."
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == audioRequestCode) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                beginVoiceTest()
            } else {
                statusText.text = "Autorisation du microphone refusée."
            }
        }
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            textToSpeech?.language = Locale.FRENCH
        }
    }

    override fun onDestroy() {
        activityDestroyed = true
        audioExecutor.shutdownNow()
        speechRecognizer?.cancel()
        speechRecognizer?.destroy()
        speechRecognizer = null
        textToSpeech?.shutdown()
        super.onDestroy()
    }
}
