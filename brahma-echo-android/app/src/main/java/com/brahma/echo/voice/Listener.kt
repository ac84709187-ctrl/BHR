package com.brahma.echo.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import com.brahma.echo.assist.Recognizers
import kotlinx.coroutines.flow.MutableStateFlow

/** Speech-to-text for the main screen, using the phone's real recognizer (not Brahma's forwarding stub). */
class Listener(private val context: Context) {
    val listening = MutableStateFlow(false)
    val partial = MutableStateFlow("")
    val level = MutableStateFlow(0f)

    private var sr: SpeechRecognizer? = null

    fun start(lang: String, onResult: (String) -> Unit, onError: (String) -> Unit) {
        stop()
        val comp = Recognizers.external(context)
        val r = when {
            comp != null -> SpeechRecognizer.createSpeechRecognizer(context, comp)
            SpeechRecognizer.isRecognitionAvailable(context) -> SpeechRecognizer.createSpeechRecognizer(context)
            else -> null
        }
        if (r == null) { onError("No speech recognizer on this phone. Install or update the Google app."); return }
        sr = r
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) { listening.value = true }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) { level.value = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f) }
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() { level.value = 0f }
            override fun onError(error: Int) {
                listening.value = false; level.value = 0f
                val heard = partial.value
                partial.value = ""
                if ((error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) && heard.isNotBlank()) {
                    onResult(heard); return
                }
                onError(
                    when (error) {
                        SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "I didn't catch that. Tap the mic and try again."
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission is off. Allow it in Setup."
                        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Voice needs internet. Check your connection."
                        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "The microphone is busy. Try again in a moment."
                        else -> "Voice input stopped (code $error). Try again or type."
                    }
                )
            }
            override fun onResults(results: Bundle?) {
                listening.value = false; level.value = 0f
                val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                partial.value = ""
                if (text.isNotBlank()) onResult(text) else onError("I didn't catch that. Tap the mic and try again.")
            }
            override fun onPartialResults(partialResults: Bundle?) {
                partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.let { partial.value = it }
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
        listening.value = true
        try { r.startListening(intent) } catch (e: Exception) {
            listening.value = false
            onError("Couldn't start the microphone.")
        }
    }

    fun stopAndSubmit() { sr?.stopListening() }

    fun stop() {
        sr?.destroy()
        sr = null
        listening.value = false
        level.value = 0f
        partial.value = ""
    }
}
