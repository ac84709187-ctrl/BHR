package com.brahma.echo.brain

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

/** An OpenAI-compatible AI service Brahma can think with instead of a Google key. */
data class Provider(
    val id: String,
    val label: String,
    val url: String,
    val defaultModel: String,
    val models: List<Pair<String, String>>,
    val keyUrl: String,
    val howTo: String,
    val searchModel: String? = null,
)

/**
 * OpenAI-compatible chat APIs (Mistral, Groq, OpenRouter, Puter).
 * Brahma speaks Gemini's request format internally, so this translates a Gemini
 * generateContent body to an OpenAI chat request and the answer back again.
 */
object Compat {
    val PROVIDERS = listOf(
        Provider(
            "mistral", "Mistral (free plan)", "https://api.mistral.ai/v1/chat/completions", "mistral-small-latest",
            listOf("mistral-small-latest" to "Small (free, fast)", "mistral-medium-latest" to "Medium", "mistral-large-latest" to "Large"),
            "https://console.mistral.ai/api-keys",
            "Sign up at console.mistral.ai, choose the free Experiment plan (verify your phone), then API Keys → Create new key. Free-plan requests may be used to train Mistral's models.",
        ),
        Provider(
            "groq", "Groq (free)", "https://api.groq.com/openai/v1/chat/completions", "openai/gpt-oss-120b",
            listOf("openai/gpt-oss-120b" to "GPT-OSS 120B", "openai/gpt-oss-20b" to "GPT-OSS 20B (faster)", "qwen/qwen3.8-27b" to "Qwen 3.8 27B"),
            "https://console.groq.com/keys",
            "Sign in at console.groq.com → API Keys → Create API Key. Free, but about 8K tokens a minute, so long tasks go slowly.",
        ),
        Provider(
            "openrouter", "OpenRouter (free models)", "https://openrouter.ai/api/v1/chat/completions", "openrouter/free",
            listOf("openrouter/free" to "Auto free model"),
            "https://openrouter.ai/settings/keys",
            "Sign in at openrouter.ai → Keys → Create key. Free models allow 50 requests a day (1,000 a day after a one-time 10 dollar top-up).",
        ),
        Provider(
            "puter", "Puter", "https://api.puter.com/puterai/openai/v1/chat/completions", "google/gemini-4-neon",
            listOf("google/gemini-4-neon" to "Gemini 4 Neon", "google/gemini-3.5-flash" to "Gemini 3.5 Flash (cheaper)", "google/gemini-2.5-flash-lite" to "Gemini 2.5 Flash-Lite (cheapest)"),
            "https://puter.com/dashboard#account",
            "Sign in at puter.com → Dashboard → Account → API token → Create token. Uses your Puter account's monthly AI allowance (see Dashboard → Usage).",
            searchModel = "perplexity/sonar",
        ),
    )

    fun provider(id: String): Provider? = PROVIDERS.find { it.id == id }

    private val JSON_TYPE = "application/json; charset=utf-8".toMediaType()

    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    suspend fun generate(providerId: String, key: String, model: String, geminiBody: JSONObject): JSONObject {
        val p = provider(providerId) ?: throw GeminiException(0, "Unknown AI provider. Pick one in Setup → Brain.")
        if (key.isBlank()) throw GeminiException(401, "No ${p.label} key. Add one in Setup → Brain.")
        val m = model.ifBlank { p.defaultModel }
        if (hasGoogleSearch(geminiBody)) {
            // Live web answers come from the provider's search model if it has one; otherwise answer from knowledge.
            if (p.searchModel != null) {
                try {
                    return withRetry { post(p, key, toOpenAi(geminiBody, p.searchModel, withTools = false)) }
                } catch (e: GeminiException) {
                    if (e.code == 401 || e.code == 402) throw e
                }
            }
            val noted = JSONObject(geminiBody.toString())
            return withRetry { post(p, key, toOpenAi(noted, m, withTools = false)) }.also { addNote(it) }
        }
        return withRetry { post(p, key, toOpenAi(geminiBody, m, withTools = true)) }
    }

    /** Marks answers that came without live web search so Brahma doesn't present them as current. */
    private fun addNote(resp: JSONObject) {
        runCatching {
            val parts = resp.getJSONArray("candidates").getJSONObject(0).getJSONObject("content").getJSONArray("parts")
            val p0 = parts.getJSONObject(0)
            p0.put("text", "(No live web search with this AI provider; answer from the model's own knowledge, may be out of date.)\n" + p0.optString("text"))
        }
    }

    private suspend fun withRetry(block: suspend () -> JSONObject): JSONObject {
        var last: GeminiException? = null
        for (attempt in 0..2) {
            try { return block() } catch (e: GeminiException) {
                last = e
                val transient = e.code == 429 || e.code == 500 || e.code == 502 || e.code == 503 || e.code == 504 || e.code == -1
                if (!transient || attempt == 2) throw e
                // Per-minute token limits (Groq, Mistral) reset within a minute.
                delay(if (e.code == 429) 20_000L * (attempt + 1) else 1500L * (attempt + 1))
            }
        }
        throw last ?: GeminiException(-1, "Puter did not answer")
    }

    private fun hasGoogleSearch(body: JSONObject): Boolean {
        val tools = body.optJSONArray("tools") ?: return false
        for (i in 0 until tools.length()) if (tools.optJSONObject(i)?.has("google_search") == true) return true
        return false
    }

    // ---------- Gemini → OpenAI ----------

    fun toOpenAi(g: JSONObject, model: String, withTools: Boolean): JSONObject {
        val messages = JSONArray()
        g.optJSONObject("systemInstruction")?.optJSONArray("parts")?.let { parts ->
            val sys = textOfParts(parts)
            if (sys.isNotBlank()) messages.put(JSONObject().put("role", "system").put("content", sys))
        }
        val pendingIds = ArrayDeque<String>()
        var counter = 0
        val contents = g.optJSONArray("contents") ?: JSONArray()
        for (i in 0 until contents.length()) {
            val c = contents.optJSONObject(i) ?: continue
            val parts = c.optJSONArray("parts") ?: JSONArray()
            if (c.optString("role") == "model") {
                val calls = JSONArray()
                val ids = ArrayList<String>()
                for (j in 0 until parts.length()) {
                    val fc = parts.optJSONObject(j)?.optJSONObject("functionCall") ?: continue
                    val id = fc.optString("id").ifBlank { "call_${i}_${counter++}" }
                    ids.add(id)
                    calls.put(
                        JSONObject().put("id", id).put("type", "function").put(
                            "function", JSONObject().put("name", fc.optString("name"))
                                .put("arguments", (fc.optJSONObject("args") ?: JSONObject()).toString())
                        )
                    )
                }
                val msg = JSONObject().put("role", "assistant").put("content", textOfParts(parts))
                if (calls.length() > 0) msg.put("tool_calls", calls)
                messages.put(msg)
                pendingIds.clear(); pendingIds.addAll(ids)
            } else {
                // user turn: tool results and/or text and images
                val rich = JSONArray()
                var hasImage = false
                for (j in 0 until parts.length()) {
                    val p = parts.optJSONObject(j) ?: continue
                    val fr = p.optJSONObject("functionResponse")
                    val img = p.optJSONObject("inline_data") ?: p.optJSONObject("inlineData")
                    when {
                        fr != null -> messages.put(
                            JSONObject().put("role", "tool")
                                .put("tool_call_id", pendingIds.removeFirstOrNull() ?: "call_x${counter++}")
                                .put("content", (fr.optJSONObject("response") ?: JSONObject()).toString())
                        )
                        img != null -> {
                            hasImage = true
                            val mime = img.optString("mime_type", img.optString("mimeType", "image/jpeg"))
                            rich.put(JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", "data:$mime;base64," + img.optString("data"))))
                        }
                        p.has("text") -> rich.put(JSONObject().put("type", "text").put("text", p.optString("text")))
                    }
                }
                if (rich.length() > 0) {
                    val content: Any = if (hasImage) rich else (0 until rich.length()).joinToString("\n") { rich.getJSONObject(it).optString("text") }
                    messages.put(JSONObject().put("role", "user").put("content", content))
                }
            }
        }
        val out = JSONObject().put("model", model).put("messages", messages)
        g.optJSONObject("generationConfig")?.let { if (it.has("temperature")) out.put("temperature", it.optDouble("temperature")) }
        if (withTools) {
            val tools = JSONArray()
            val gt = g.optJSONArray("tools") ?: JSONArray()
            for (i in 0 until gt.length()) {
                val decls = gt.optJSONObject(i)?.optJSONArray("functionDeclarations") ?: continue
                for (j in 0 until decls.length()) {
                    val d = decls.getJSONObject(j)
                    val params = d.optJSONObject("parameters")?.let { lowerTypes(it) }
                        ?: JSONObject().put("type", "object").put("properties", JSONObject())
                    tools.put(
                        JSONObject().put("type", "function").put(
                            "function", JSONObject().put("name", d.getString("name")).put("description", d.optString("description")).put("parameters", params)
                        )
                    )
                }
            }
            if (tools.length() > 0) out.put("tools", tools)
        }
        return out
    }

    private fun textOfParts(parts: JSONArray): String {
        val sb = StringBuilder()
        for (i in 0 until parts.length()) {
            val p = parts.optJSONObject(i) ?: continue
            if (p.optBoolean("thought")) continue
            val t = p.optString("text")
            if (t.isNotEmpty()) { if (sb.isNotEmpty()) sb.append('\n'); sb.append(t) }
        }
        return sb.toString()
    }

    /** Gemini schemas use OBJECT/STRING; JSON Schema wants object/string. */
    private fun lowerTypes(o: JSONObject): JSONObject {
        val r = JSONObject()
        for (k in o.keys()) {
            val v = o.get(k)
            r.put(
                k, when {
                    k == "type" && v is String -> v.lowercase()
                    v is JSONObject -> lowerTypes(v)
                    v is JSONArray -> JSONArray().also { a -> for (i in 0 until v.length()) a.put(v.get(i).let { x -> if (x is JSONObject) lowerTypes(x) else x }) }
                    else -> v
                }
            )
        }
        return r
    }

    // ---------- OpenAI → Gemini ----------

    fun toGemini(resp: JSONObject): JSONObject {
        val choice = resp.optJSONArray("choices")?.optJSONObject(0)
            ?: throw GeminiException(0, "Puter returned no answer.")
        val msg = choice.optJSONObject("message") ?: JSONObject()
        val parts = JSONArray()
        val content = msg.opt("content")
        val text = when (content) {
            is String -> content
            is JSONArray -> (0 until content.length()).joinToString("") { content.optJSONObject(it)?.optString("text").orEmpty() }
            else -> ""
        }
        if (text.isNotBlank()) parts.put(JSONObject().put("text", text))
        val calls = msg.optJSONArray("tool_calls")
        if (calls != null) for (i in 0 until calls.length()) {
            val c = calls.optJSONObject(i) ?: continue
            val f = c.optJSONObject("function") ?: continue
            val args = runCatching { JSONObject(f.optString("arguments").ifBlank { "{}" }) }.getOrDefault(JSONObject())
            parts.put(JSONObject().put("functionCall", JSONObject().put("name", f.optString("name")).put("args", args).put("id", c.optString("id"))))
        }
        if (parts.length() == 0) parts.put(JSONObject().put("text", ""))
        return JSONObject().put("candidates", JSONArray().put(JSONObject().put("content", JSONObject().put("role", "model").put("parts", parts))))
    }

    // ---------- HTTP ----------

    private suspend fun post(p: Provider, token: String, body: JSONObject): JSONObject = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url(p.url)
            .header("Authorization", "Bearer $token")
            .header("HTTP-Referer", "https://github.com/ac84709187-ctrl/BHR")
            .header("X-Title", "Brahma Echo")
            .post(body.toString().toRequestBody(JSON_TYPE))
            .build()
        val resp = try { http.newCall(req).await() } catch (e: IOException) {
            throw GeminiException(-1, "No internet connection or ${p.label} unreachable")
        }
        resp.use { r ->
            val text = r.body?.string().orEmpty()
            if (!r.isSuccessful) throw GeminiException(r.code, friendlyError(p, r.code, text))
            val json = runCatching { JSONObject(text) }.getOrElse { throw GeminiException(0, "${p.label} sent an unreadable answer.") }
            if (json.opt("error") != null) throw GeminiException(0, friendlyError(p, 0, text))
            toGemini(json)
        }
    }

    private fun friendlyError(p: Provider, code: Int, body: String): String {
        val msg = runCatching {
            val o = JSONObject(body)
            val e = o.opt("error")
            when (e) {
                is JSONObject -> e.optString("message")
                is String -> e
                else -> null
            }?.takeIf { it.isNotBlank() } ?: o.optString("message").ifBlank { o.optString("detail").ifBlank { body.take(200) } }
        }.getOrDefault(body.take(200)).take(220)
        val low = msg.lowercase()
        val what = when {
            code == 401 || code == 403 -> "${p.label} refused your key. Make a new one and paste it in Setup → Brain."
            code == 402 || low.contains("insufficient") || low.contains("funds") || low.contains("allowance") ->
                "${p.label}: your free allowance is used up. Switch to another free AI in Setup → Brain."
            code == 429 -> "${p.label} limit reached (too many requests or tokens). Wait a bit, or switch AI in Setup → Brain."
            code == 404 -> "${p.label} doesn't recognise that model name. Check it in Setup → Brain."
            else -> "${p.label} error${if (code > 0) " $code" else ""}."
        }
        // Always include the provider's own words so the real cause is visible.
        return if (msg.isNotBlank()) "$what (They said: $msg)" else what
    }

    private suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { if (cont.isActive) cont.resumeWithException(e) }
            override fun onResponse(call: Call, response: Response) { cont.resume(response) }
        })
        cont.invokeOnCancellation { runCatching { cancel() } }
    }
}
