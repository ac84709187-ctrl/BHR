package com.brahma.echo.studio

import android.content.Context
import com.brahma.echo.data.Store
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Uploads to the user's channel with the official YouTube Data API, in the background.
 * Sign-in is a one-time "Connect YouTube" in Setup; after that tokens come silently.
 */
object YouTube {
    const val SCOPE = "https://www.googleapis.com/auth/youtube.upload"

    private val http = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(300, TimeUnit.SECONDS)
        .writeTimeout(600, TimeUnit.SECONDS)
        .build()

    /** Text shown in Setup while connecting ("Go to google.com/device and type XXXX-XXXX"). */
    val connectMsg = kotlinx.coroutines.flow.MutableStateFlow("")

    private fun post(url: String, form: Map<String, String>): Pair<Int, JSONObject> {
        val body = okhttp3.FormBody.Builder().also { b -> form.forEach { (k, v) -> b.add(k, v) } }.build()
        http.newCall(Request.Builder().url(url).post(body).build()).execute().use { r ->
            val t = r.body?.string().orEmpty()
            return r.code to (runCatching { JSONObject(t) }.getOrDefault(JSONObject().put("error", t.take(150))))
        }
    }

    /** One-time sign-in with a code typed at google.com/device. Saves a refresh token for background use. */
    suspend fun connect(openBrowser: (String) -> Unit): Boolean = withContext(Dispatchers.IO) {
        val st = Store.settings.value
        if (st.ytClientId.isBlank() || st.ytClientSecret.isBlank()) { connectMsg.value = "Paste the Client ID and Client secret first."; return@withContext false }
        try {
            val (code, j) = post("https://oauth2.googleapis.com/device/code", mapOf("client_id" to st.ytClientId.trim(), "scope" to SCOPE))
            if (code != 200) {
                connectMsg.value = "Google said: ${j.optString("error")} ${j.optString("error_description")}. Check the Client ID, and that the client type is \"TVs and Limited Input devices\"."
                return@withContext false
            }
            val user = j.getString("user_code"); val dev = j.getString("device_code")
            val url = j.optString("verification_url", "https://www.google.com/device")
            var wait = j.optInt("interval", 5) * 1000L
            val until = System.currentTimeMillis() + j.optInt("expires_in", 1800) * 1000L
            connectMsg.value = "Open $url and type this code: $user"
            withContext(Dispatchers.Main) { openBrowser(url) }
            while (System.currentTimeMillis() < until) {
                kotlinx.coroutines.delay(wait)
                val (c, t) = post("https://oauth2.googleapis.com/token", mapOf(
                    "client_id" to st.ytClientId.trim(), "client_secret" to st.ytClientSecret.trim(),
                    "device_code" to dev, "grant_type" to "urn:ietf:params:oauth:grant-type:device_code"))
                if (c == 200 && t.optString("refresh_token").isNotBlank()) {
                    Store.updateSettings { it.copy(ytRefresh = t.getString("refresh_token"), youtubeLinked = true) }
                    connectMsg.value = "YouTube connected ✓"
                    return@withContext true
                }
                when (t.optString("error")) {
                    "authorization_pending" -> {}
                    "slow_down" -> wait += 5000
                    "access_denied" -> { connectMsg.value = "You tapped Deny. Try again and tap Allow."; return@withContext false }
                    "" -> {}
                    else -> { connectMsg.value = "Google said: ${t.optString("error")} ${t.optString("error_description")}"; return@withContext false }
                }
            }
            connectMsg.value = "The code expired. Tap Connect YouTube to get a new one."
            false
        } catch (e: Exception) {
            connectMsg.value = "No internet, or Google didn't answer (${e.message})."
            false
        }
    }

    /** A fresh access token from the saved refresh token: no screen needed. */
    private suspend fun token(context: Context): String = withContext(Dispatchers.IO) {
        val st = Store.settings.value
        if (st.ytRefresh.isBlank()) throw StudioException("YouTube isn't connected. Open Brahma Setup and tap Connect YouTube")
        val (c, t) = try {
            post("https://oauth2.googleapis.com/token", mapOf(
                "client_id" to st.ytClientId.trim(), "client_secret" to st.ytClientSecret.trim(),
                "refresh_token" to st.ytRefresh, "grant_type" to "refresh_token"))
        } catch (e: Exception) { throw StudioException("couldn't reach Google (no internet?)") }
        if (c != 200) {
            if (t.optString("error") == "invalid_grant") {
                Store.updateSettings { it.copy(youtubeLinked = false, ytRefresh = "") }
                throw StudioException("YouTube access expired. Open Brahma Setup and tap Connect YouTube again (publish your Google app so this stops happening)")
            }
            throw StudioException("Google refused the YouTube login: ${t.optString("error")} ${t.optString("error_description")}")
        }
        t.optString("access_token").ifBlank { throw StudioException("Google gave no YouTube token") }
    }

    /** Uploads [file] as PRIVATE (YouTube requires this for personal API projects). Returns the video id. */
    suspend fun upload(context: Context, file: File, title: String, description: String, tags: List<String>): String {
        val token = token(context)
        return withContext(Dispatchers.IO) {
            val meta = JSONObject()
                .put("snippet", JSONObject().put("title", title.take(100).ifBlank { "New Short" }).put("description", description.take(4900))
                    .put("tags", JSONArray(tags.take(15))).put("categoryId", "24"))
                .put("status", JSONObject().put("privacyStatus", "private").put("selfDeclaredMadeForKids", false))
            val init = Request.Builder()
                .url("https://www.googleapis.com/upload/youtube/v3/videos?uploadType=resumable&part=snippet,status")
                .header("Authorization", "Bearer $token")
                .header("X-Upload-Content-Type", "video/mp4")
                .header("X-Upload-Content-Length", file.length().toString())
                .post(meta.toString().toRequestBody("application/json; charset=UTF-8".toMediaType()))
                .build()
            val location = try {
                http.newCall(init).execute().use { r ->
                    if (!r.isSuccessful) throw StudioException(apiError("starting the upload", r.code, r.body?.string().orEmpty()))
                    r.header("Location") ?: throw StudioException("YouTube didn't give an upload address")
                }
            } catch (e: StudioException) { throw e } catch (e: Exception) { throw StudioException("couldn't reach YouTube (no internet?)") }

            val put = Request.Builder()
                .url(location)
                .header("Authorization", "Bearer $token")
                .put(file.asRequestBody("video/mp4".toMediaType()))
                .build()
            try {
                http.newCall(put).execute().use { r ->
                    val body = r.body?.string().orEmpty()
                    if (!r.isSuccessful) throw StudioException(apiError("uploading", r.code, body))
                    JSONObject(body).optString("id").ifBlank { throw StudioException("YouTube accepted the file but gave no video id") }
                }
            } catch (e: StudioException) { throw e } catch (e: Exception) { throw StudioException("the upload was cut off (${e.message})") }
        }
    }

    private fun apiError(step: String, code: Int, body: String): String {
        val reason = runCatching {
            val e = JSONObject(body).getJSONObject("error")
            val r = e.optJSONArray("errors")?.optJSONObject(0)?.optString("reason").orEmpty()
            "$r ${e.optString("message")}".trim()
        }.getOrDefault(body.take(150))
        return when {
            reason.contains("quotaExceeded") -> "YouTube's daily upload quota is used up; it resets at midnight Pacific time"
            reason.contains("uploadLimitExceeded") -> "your channel hit YouTube's upload limit for today"
            reason.contains("youtubeSignupRequired") -> "this Google account has no YouTube channel yet; create one in the YouTube app"
            reason.contains("accessNotConfigured") || reason.contains("SERVICE_DISABLED") -> "the YouTube Data API isn't turned on in your Google Cloud project"
            code == 401 || code == 403 -> "YouTube refused permission while $step ($reason). Tap Connect YouTube in Setup"
            else -> "YouTube error $code while $step: $reason"
        }
    }

    fun watchUrl(id: String) = "https://youtu.be/$id"
    fun studioUrl(id: String) = "https://studio.youtube.com/video/$id/edit"
}
