package com.brahma.echo.brain

import com.brahma.echo.data.keyFor
import com.brahma.echo.data.modelFor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class GeminiException(val code: Int, override val message: String) : Exception(message)

/** Minimal Gemini REST client (generateContent) with retry and model fallback, like the desktop app. */
object Gemini {
    private const val BASE = "https://generativelanguage.googleapis.com/v1beta/models/"
    const val FALLBACK_MODEL = "gemini-3.5-flash-lite"
    private val CHAIN = listOf("gemini-3.5-flash-lite", "gemini-3.5-flash", "gemini-2.5-flash", "gemini-2.5-flash-lite")
    @Volatile private var working: String? = null
    private val JSON_TYPE = "application/json; charset=utf-8".toMediaType()

    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    /** Sends [body] to [model]; on overload/rate limit retries once, then falls back to the lite model. */
    suspend fun generate(apiKey: String, model: String, body: JSONObject): JSONObject {
        val st = com.brahma.echo.data.Store.settings.value
        if (st.provider != "gemini") return Compat.generate(st.provider, st.keyFor(st.provider), st.modelFor(st.provider), body)
        if (apiKey.isBlank()) throw GeminiException(401, "No Gemini API key. Add one in Settings.")
        // Chosen model first, then the last one that worked, then the rest. Retired models (404) are skipped.
        val models = (listOf(model, working) + CHAIN).filterNotNull().filter { it.isNotBlank() }.distinct()
        var last: GeminiException? = null
        for (m in models) {
            for (attempt in 0..1) {
                try {
                    return post(apiKey, m, body).also { working = m }
                } catch (e: GeminiException) {
                    last = e
                    if (e.code == 404 || e.message.contains("no longer available", true)) break // try the next model
                    val transient = e.code == 429 || e.code == 500 || e.code == 503 || e.code == 504 || e.code == -1
                    if (!transient) throw e
                    delay(if (attempt == 0) 1500L else 3000L)
                }
            }
        }
        throw last ?: GeminiException(-1, "Gemini did not answer")
    }

    private suspend fun post(apiKey: String, model: String, body: JSONObject): JSONObject = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url(BASE + model + ":generateContent")
            .header("x-goog-api-key", apiKey)
            .post(body.toString().toRequestBody(JSON_TYPE))
            .build()
        val call = http.newCall(req)
        val resp = try { call.await() } catch (e: IOException) {
            throw GeminiException(-1, "No internet connection or Gemini unreachable")
        }
        resp.use { r ->
            val text = r.body?.string().orEmpty()
            if (!r.isSuccessful) throw GeminiException(r.code, friendlyError(r.code, text))
            JSONObject(text)
        }
    }

    private suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { if (cont.isActive) cont.resumeWithException(e) }
            override fun onResponse(call: Call, response: Response) { cont.resume(response) }
        })
        cont.invokeOnCancellation { runCatching { cancel() } }
    }

    private fun friendlyError(code: Int, body: String): String {
        val msg = runCatching { JSONObject(body).getJSONObject("error").getString("message") }.getOrDefault(body.take(200))
        val short = msg.take(200)
        return when (code) {
            400 -> if (msg.contains("API key", true)) "Your Gemini API key is not valid. Check it in Setup. (Google said: $short)" else "Gemini rejected the request: $short"
            401, 403 -> "Your Gemini API key was refused. Check it in Setup. (Google said: $short)"
            429 -> "Gemini's free limit is used up for now. Wait a minute, try Flash-Lite, or switch AI in Setup → Brain. (Google said: $short)"
            else -> "Gemini error $code: $short"
        }
    }

    // ---------- helpers ----------

    fun textPart(text: String): JSONObject = JSONObject().put("text", text)

    fun userContent(text: String): JSONObject =
        JSONObject().put("role", "user").put("parts", JSONArray().put(textPart(text)))

    fun modelContent(text: String): JSONObject =
        JSONObject().put("role", "model").put("parts", JSONArray().put(textPart(text)))

    /** First candidate's content, or throws a readable error (safety block, empty answer). */
    fun firstContent(resp: JSONObject): JSONObject {
        val cands = resp.optJSONArray("candidates")
        if (cands == null || cands.length() == 0) {
            val reason = resp.optJSONObject("promptFeedback")?.optString("blockReason").orEmpty()
            throw GeminiException(0, if (reason.isNotEmpty()) "Gemini blocked that request ($reason)." else "Gemini returned no answer.")
        }
        val c = cands.getJSONObject(0)
        val content = c.optJSONObject("content")
        if (content == null || content.optJSONArray("parts") == null) {
            val fr = c.optString("finishReason")
            throw GeminiException(0, if (fr == "SAFETY") "Gemini declined to answer that." else "Gemini returned an empty answer ($fr).")
        }
        if (!content.has("role")) content.put("role", "model")
        return content
    }

    /** Visible text of a content object (skips internal "thought" parts). */
    fun textOf(content: JSONObject): String {
        val parts = content.optJSONArray("parts") ?: return ""
        val sb = StringBuilder()
        for (i in 0 until parts.length()) {
            val p = parts.optJSONObject(i) ?: continue
            if (p.optBoolean("thought")) continue
            val t = p.optString("text")
            if (t.isNotEmpty()) sb.append(t)
        }
        return sb.toString().trim()
    }

    /** One-shot question answered with live Google Search grounding. */
    suspend fun searchAnswer(apiKey: String, model: String, question: String): String {
        val body = JSONObject()
            .put("contents", JSONArray().put(userContent(question)))
            .put("tools", JSONArray().put(JSONObject().put("google_search", JSONObject())))
        val content = firstContent(generate(apiKey, model, body))
        return textOf(content).ifBlank { "No results found." }
    }

    /** Asks Gemini about an image (JPEG, base64). */
    suspend fun vision(apiKey: String, model: String, prompt: String, jpegBase64: String): String {
        val parts = JSONArray()
            .put(JSONObject().put("inline_data", JSONObject().put("mime_type", "image/jpeg").put("data", jpegBase64)))
            .put(textPart(prompt))
        val body = JSONObject().put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
        return textOf(firstContent(generate(apiKey, model, body))).ifBlank { "I couldn't make out the screen." }
    }
}
