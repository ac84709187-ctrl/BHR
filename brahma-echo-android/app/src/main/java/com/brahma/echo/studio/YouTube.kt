package com.brahma.echo.studio

import android.content.Context
import com.brahma.echo.data.Store
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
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

    fun request(): AuthorizationRequest =
        AuthorizationRequest.builder().setRequestedScopes(listOf(Scope(SCOPE))).build()

    /** Asks Google for upload permission. The result may need the user to tap through a consent screen. */
    suspend fun authorize(context: Context): AuthorizationResult =
        Identity.getAuthorizationClient(context).authorize(request()).await()

    /** A fresh access token without any screen, or an error telling the user to reconnect. */
    private suspend fun token(context: Context): String {
        val r = try { authorize(context) } catch (e: Exception) {
            throw StudioException("Google sign-in for YouTube failed (${e.message}). Open Brahma Setup and tap Connect YouTube")
        }
        if (r.hasResolution()) {
            Store.updateSettings { it.copy(youtubeLinked = false) }
            throw StudioException("YouTube needs you to connect again. Open Brahma Setup and tap Connect YouTube")
        }
        return r.accessToken ?: throw StudioException("Google gave no YouTube token. Tap Connect YouTube in Setup")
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
