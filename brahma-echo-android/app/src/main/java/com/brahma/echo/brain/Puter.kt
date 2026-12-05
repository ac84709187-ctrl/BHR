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

/**
 * Puter's OpenAI-compatible AI API (api.puter.com), used instead of a Google key.
 * Brahma speaks Gemini's request format internally, so this translates a Gemini
 * generateContent body to an OpenAI chat request and the answer back again.
 */
object Puter {
    private const val URL = "https://api.puter.com/puterai/openai/v1/chat/completions"
    const val DEFAULT_MODEL = "google/gemini-4-neon"
    const val SEARCH_MODEL = "perplexity/sonar"
    private val JSON_TYPE = "application/json; charset=utf-8".toMediaType()

    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    suspend fun generate(token: String, model: String, geminiBody: JSONObject): JSONObject {
        if (token.isBlank()) throw GeminiException(401, "No Puter token. Add one in Setup → Brain.")
        val wantsSearch = hasGoogleSearch(geminiBody)
        val m = model.ifBlank { DEFAULT_MODEL }
        if (wantsSearch) {
            // Live web answers come from a search model; if it fails, answer without live search.
            try {
                return withRetry { post(token, toOpenAi(geminiBody, SEARCH_MODEL, withTools = false)) }
            } catch (e: GeminiException) {
                if (e.code == 401 || e.code == 402) throw e
            }
            return withRetry { post(token, toOpenAi(geminiBody, m, withTools = false)) }
        }
        return withRetry { post(token, toOpenAi(geminiBody, m, withTools = true)) }
    }

    private suspend fun withRetry(block: suspend () -> JSONObject): JSONObject {
        var last: GeminiException? = null
        for (attempt in 0..2) {
            try { return block() } catch (e: GeminiException) {
                last = e
                val transient = e.code == 429 || e.code == 500 || e.code == 502 || e.code == 503 || e.code == 504 || e.code == -1
                if (!transient) throw e
                delay(1500L * (attempt + 1))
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

    private suspend fun post(token: String, body: JSONObject): JSONObject = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url(URL)
            .header("Authorization", "Bearer $token")
            .post(body.toString().toRequestBody(JSON_TYPE))
            .build()
        val resp = try { http.newCall(req).await() } catch (e: IOException) {
            throw GeminiException(-1, "No internet connection or Puter unreachable")
        }
        resp.use { r ->
            val text = r.body?.string().orEmpty()
            if (!r.isSuccessful) throw GeminiException(r.code, friendlyError(r.code, text))
            val json = runCatching { JSONObject(text) }.getOrElse { throw GeminiException(0, "Puter sent an unreadable answer.") }
            json.optJSONObject("error")?.let { throw GeminiException(0, friendlyError(0, text)) }
            toGemini(json)
        }
    }

    private fun friendlyError(code: Int, body: String): String {
        val msg = runCatching {
            val o = JSONObject(body)
            o.optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() } ?: o.optString("message").ifBlank { body.take(200) }
        }.getOrDefault(body.take(200))
        val low = msg.lowercase()
        return when {
            code == 401 || code == 403 || low.contains("token") && low.contains("invalid") -> "Your Puter token was refused. Make a new one at puter.com/dashboard and paste it in Setup."
            code == 402 || low.contains("insufficient") || low.contains("funds") || low.contains("allowance") || low.contains("credit") ->
                "Your Puter AI allowance is used up. Top up your Puter account or pick a cheaper model in Setup."
            code == 429 -> "Puter is rate-limiting right now. Try again in a minute."
            code == 404 || low.contains("model") && low.contains("not") -> "Puter doesn't recognise that model name. Check it in Setup → Brain."
            else -> "Puter error ${if (code > 0) "$code: " else ""}$msg"
        }
    }

    private suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { if (cont.isActive) cont.resumeWithException(e) }
            override fun onResponse(call: Call, response: Response) { cont.resume(response) }
        })
        cont.invokeOnCancellation { runCatching { cancel() } }
    }
}
