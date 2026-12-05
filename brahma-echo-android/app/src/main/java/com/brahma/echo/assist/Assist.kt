package com.brahma.echo.assist

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import com.brahma.echo.ui.MainActivity

/**
 * Lets Brahma be chosen as the phone's "Default digital assistant app".
 * Long-pressing home/power then opens Brahma already listening.
 */
class BrahmaVoiceInteractionService : VoiceInteractionService()

class BrahmaSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession = BrahmaSession(this)
}

class BrahmaSession(context: Context) : VoiceInteractionSession(context) {
    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        val intent = Intent(context, MainActivity::class.java)
            .putExtra(MainActivity.EXTRA_LISTEN, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        try {
            startAssistantActivity(intent)
        } catch (e: Exception) {
            try { context.startActivity(intent) } catch (_: Exception) {}
        }
        hide()
    }
}

/**
 * Required by Android for an assistant app. Choosing Brahma as the assistant can also make this the phone's
 * default speech recognizer, so it forwards everything to the real recognizer (Google's) and other apps'
 * voice input keeps working.
 */
class BrahmaRecognitionService : RecognitionService() {
    private var inner: SpeechRecognizer? = null

    override fun onStartListening(recognizerIntent: Intent?, listener: Callback?) {
        val cb = listener ?: return
        inner?.destroy()
        val comp = Recognizers.external(this)
        if (comp == null) { safe { cb.error(SpeechRecognizer.ERROR_CLIENT) }; return }
        val r = SpeechRecognizer.createSpeechRecognizer(this, comp)
        inner = r
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) = safe { cb.readyForSpeech(params ?: Bundle()) }
            override fun onBeginningOfSpeech() = safe { cb.beginningOfSpeech() }
            override fun onRmsChanged(rmsdB: Float) = safe { cb.rmsChanged(rmsdB) }
            override fun onBufferReceived(buffer: ByteArray?) = safe { if (buffer != null) cb.bufferReceived(buffer) }
            override fun onEndOfSpeech() = safe { cb.endOfSpeech() }
            override fun onError(error: Int) = safe { cb.error(error) }
            override fun onResults(results: Bundle?) = safe { cb.results(results ?: Bundle()) }
            override fun onPartialResults(partialResults: Bundle?) = safe { cb.partialResults(partialResults ?: Bundle()) }
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        r.startListening(recognizerIntent ?: Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH))
    }

    override fun onCancel(listener: Callback?) { inner?.cancel() }
    override fun onStopListening(listener: Callback?) { inner?.stopListening() }

    override fun onDestroy() {
        inner?.destroy(); inner = null
        super.onDestroy()
    }

    private inline fun safe(block: () -> Unit) { try { block() } catch (_: Exception) {} }
}

object Recognizers {
    /** The best speech recognizer on the phone that isn't Brahma itself (Google's if present). */
    fun external(context: Context): ComponentName? {
        val pm = context.packageManager
        val list = pm.queryIntentServices(Intent(RecognitionService.SERVICE_INTERFACE), 0)
            .map { ComponentName(it.serviceInfo.packageName, it.serviceInfo.name) }
            .filter { it.packageName != context.packageName }
        return list.firstOrNull { it.packageName == "com.google.android.googlequicksearchbox" }
            ?: list.firstOrNull { it.packageName == "com.google.android.tts" }
            ?: list.firstOrNull { it.packageName.startsWith("com.google") }
            ?: list.firstOrNull()
    }
}
