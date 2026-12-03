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
            statusText.text = "La reconnaissance vocale n'est pas disponible sur ce téléphone."
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), audioRequestCode)
            return
        }
        startRecognition()
    }

    private fun startRecognition() {
        speechRecognizer?.destroy()
        speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).also { recognizer ->
            recognizer.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    statusText.text = "J'écoute… Parle maintenant."
                    listenButton.isEnabled = false
                }
                override fun onBeginningOfSpeech() {
                    statusText.text = "Je t'entends."
                }
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() {
                    statusText.text = "Je traite ta phrase…"
                }
                override fun onError(error: Int) {
                    statusText.text = "Je n'ai pas compris. Réessaie en appuyant sur le bouton."
                    listenButton.isEnabled = true
                }
                override fun onResults(results: Bundle?) {
                    val phrase = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull().orEmpty()
                    resultText.text = if (phrase.isBlank()) "Aucune phrase reconnue." else phrase
                    statusText.text = if (phrase.isBlank()) "Réessaie." else "Message reçu."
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
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
            }
            statusText.text = "Préparation du microphone…"
            recognizer.startListening(intent)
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
