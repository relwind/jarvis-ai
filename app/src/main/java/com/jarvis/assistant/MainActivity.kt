package com.jarvis.assistant

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale

class MainActivity : Activity(), TextToSpeech.OnInitListener {
    private val audioRequestCode = 1001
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
            statusText.text = "Aucun service de reconnaissance vocale n'est installé. Active ou installe un service vocal Android."
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), audioRequestCode)
            return
        }
        startRecognition()
    }

    private fun startRecognition() {
        try {
            speechRecognizer?.destroy()
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this)
            val recognizer = speechRecognizer ?: run {
                statusText.text = "Impossible de démarrer le service vocal Android."
                return
            }

            recognizer.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    statusText.text = "J'écoute… Parle maintenant en français."
                    listenButton.isEnabled = false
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
                        SpeechRecognizer.ERROR_AUDIO -> "Erreur du microphone (code 3). Vérifie qu'aucune autre application n'utilise le micro."
                        SpeechRecognizer.ERROR_CLIENT -> "Le service vocal s'est arrêté (code 5). Réessaie."
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "L'autorisation du microphone manque. Autorise le micro dans les paramètres de JARVIS."
                        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Le service vocal ne répond pas sur Internet. Vérifie la connexion et le service Google."
                        SpeechRecognizer.ERROR_NO_MATCH -> "Aucune parole reconnue (code 7). Le service vocal n'a pas compris la phrase."
                        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Le service vocal est déjà occupé. Attends quelques secondes."
                        SpeechRecognizer.ERROR_SERVER -> "Le serveur de reconnaissance vocale a échoué. Vérifie la connexion Internet."
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Aucune voix détectée (code 6). Le service vocal n'a pas reçu ta parole."
                        12 -> "La langue française n'est pas prise en charge par le service vocal installé."
                        13 -> "Le pack de langue française n'est pas disponible. Installe-le dans les paramètres de reconnaissance vocale."
                        else -> "Erreur du service vocal (code $error)."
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

                override fun onPartialResults(partialResults: Bundle?) = Unit
                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "fr-FR")
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "fr-FR")
                putExtra(RecognizerIntent.EXTRA_ONLY_RETURN_LANGUAGE_PREFERENCE, false)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 6000L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 6000L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 10000L)
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false)
            }

            statusText.text = "Démarrage du service vocal…"
            listenButton.isEnabled = false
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
                startRecognition()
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
        speechRecognizer?.destroy()
        textToSpeech?.shutdown()
        super.onDestroy()
    }
}
