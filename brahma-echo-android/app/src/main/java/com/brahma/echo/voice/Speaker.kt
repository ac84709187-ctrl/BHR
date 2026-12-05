package com.brahma.echo.voice

import android.content.Context
import android.media.AudioAttributes
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.Locale

/** Brahma's voice: one shared TextToSpeech engine for the whole app. */
object Speaker {
    private var tts: TextToSpeech? = null
    private var ready = false
    private val pending = ArrayList<Pair<String, (() -> Unit)?>>()
    private val callbacks = HashMap<String, () -> Unit>()
    private var counter = 0

    /** True while Brahma is talking; drives the orb. */
    val speaking = MutableStateFlow(false)

    fun init(context: Context) {
        if (tts != null) return
        tts = TextToSpeech(context.applicationContext) { status ->
            ready = status == TextToSpeech.SUCCESS
            if (ready) {
                tts?.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) { speaking.value = true }
                    override fun onDone(utteranceId: String?) { finish(utteranceId) }
                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) { finish(utteranceId) }
                    override fun onError(utteranceId: String?, errorCode: Int) { finish(utteranceId) }
                    override fun onStop(utteranceId: String?, interrupted: Boolean) { finish(utteranceId) }
                })
                synchronized(pending) {
                    pending.forEach { speakNow(it.first, it.second) }
                    pending.clear()
                }
            } else {
                synchronized(pending) {
                    pending.forEach { it.second?.invoke() }
                    pending.clear()
                }
            }
        }
    }

    private fun finish(id: String?) {
        speaking.value = tts?.isSpeaking == true
        val cb = synchronized(callbacks) { id?.let { callbacks.remove(it) } }
        cb?.invoke()
    }

    /** Speaks [text]. [onDone] is called when finished (or immediately if speech is unavailable). */
    fun speak(text: String, onDone: (() -> Unit)? = null) {
        val clean = clean(text)
        if (clean.isBlank()) { onDone?.invoke(); return }
        if (!ready) {
            synchronized(pending) { pending.add(clean to onDone) }
            return
        }
        speakNow(clean, onDone)
    }

    private fun speakNow(text: String, onDone: (() -> Unit)?) {
        val engine = tts ?: run { onDone?.invoke(); return }
        speaking.value = true // set now (not on onStart) so nobody starts listening in the gap before audio begins
        val hindi = text.any { it in 'ऀ'..'ॿ' }
        val locale = if (hindi) Locale("hi", "IN") else Locale("en", "IN")
        val res = engine.setLanguage(locale)
        if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) engine.setLanguage(Locale.getDefault())
        val id = "u" + (counter++)
        if (onDone != null) synchronized(callbacks) { callbacks[id] = onDone }
        // TTS has an input limit (~4000 chars); split long text into sentences.
        val chunks = text.chunkedBySentence(3500)
        chunks.forEachIndexed { i, c ->
            val uid = if (i == chunks.lastIndex) id else "$id-$i"
            val r = engine.speak(c, if (i == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, null, uid)
            if (r == TextToSpeech.ERROR && i == chunks.lastIndex) finish(id)
        }
    }

    fun stop() {
        tts?.stop()
        speaking.value = false
        val cbs = synchronized(callbacks) { val c = callbacks.values.toList(); callbacks.clear(); c }
        cbs.forEach { it.invoke() }
    }

    private fun clean(s: String): String = s
        .replace(Regex("```[\\s\\S]*?```"), " ")
        .replace(Regex("[*_`#>]"), "")
        .replace(Regex("https?://\\S+"), "link")
        .replace(Regex("\\s+"), " ")
        .trim()

    private fun String.chunkedBySentence(max: Int): List<String> {
        if (length <= max) return listOf(this)
        val out = ArrayList<String>()
        var rest = this
        while (rest.length > max) {
            var cut = rest.lastIndexOf(". ", max)
            if (cut < max / 2) cut = max
            out.add(rest.substring(0, cut + 1))
            rest = rest.substring(cut + 1)
        }
        if (rest.isNotBlank()) out.add(rest)
        return out
    }
}
