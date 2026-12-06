package com.brahma.echo.studio

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.effect.MatrixTransformation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import com.brahma.echo.brain.Gemini
import com.brahma.echo.brain.GeminiException
import com.brahma.echo.data.Store
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** A step of the pipeline failed; [message] is said to the user on the problem call. */
class StudioException(message: String) : Exception(message)

/**
 * Makes today's Short entirely in the background (nothing on screen):
 * AI plan + script → ElevenLabs voice → AI pictures → captioned 1080x1920 MP4.
 */
object Studio {
    private const val W = 1080
    private const val H = 1920
    private val http = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(150, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    data class Scene(val narration: String, val image: String)
    data class Plan(val topic: String, val title: String, val description: String, val tags: List<String>, val scenes: List<Scene>)

    /** Runs the whole pipeline; [progress] gets short status lines. Returns the MP4 file. */
    suspend fun make(context: Context, notes: String, progress: (String) -> Unit): File {
        val dir = File(context.filesDir, "studio").apply { mkdirs() }
        val work = File(context.cacheDir, "studio").apply { deleteRecursively(); mkdirs() }

        progress("Picking today's topic and writing the script")
        val plan = plan(notes)
        Store.updateVideo {
            it.copy(
                topic = plan.topic, title = plan.title, description = plan.description,
                tags = plan.tags.joinToString(", "), script = plan.scenes.joinToString(" ") { s -> s.narration },
            )
        }

        progress("Recording the voice with ElevenLabs")
        val voice = File(work, "voice.mp3")
        voiceOver(plan.scenes.joinToString(" ") { it.narration }, voice)
        val audioMs = durationMs(voice)
        if (audioMs < 3000) throw StudioException("the voice file from ElevenLabs came back empty")

        val pictures = ArrayList<Bitmap?>()
        plan.scenes.forEachIndexed { i, sc ->
            progress("Making picture ${i + 1} of ${plan.scenes.size}")
            pictures.add(picture(sc.image, i, isFirst = i == 0))
        }
        if (pictures.all { it == null }) throw StudioException("the free picture service didn't send any pictures")
        // A missing picture reuses the previous (or next) one.
        for (i in pictures.indices) if (pictures[i] == null) pictures[i] = pictures.take(i).lastOrNull { it != null } ?: pictures.firstOrNull { it != null }

        progress("Adding captions")
        val items = frames(plan.scenes, pictures.map { it!! }, audioMs, work)

        progress("Putting the video together")
        val out = File(dir, "short_${Store.todayVideo().date}.mp4")
        out.delete()
        render(context, items, voice, out)
        if (!out.exists() || out.length() < 50_000) throw StudioException("the finished video file is empty")
        pictures.forEach { it?.recycle() }
        return out
    }

    // ---------- 1. plan + script ----------

    private suspend fun plan(notes: String): Plan {
        val s = Store.settings.value
        val v = Store.todayVideo()
        val niche = s.channelNiche.ifBlank { "curiosity-driven facts and stories" }
        val trends = if (v.topic.isNotBlank() && notes.isNotBlank()) "" else try {
            Gemini.searchAnswer(
                s.apiKey, s.model,
                "What topics are trending or getting lots of attention right now (today) that would make a viral YouTube Short in this niche: $niche? List 6 specific ideas with a one-line why for each."
            )
        } catch (e: GeminiException) { "" }

        val prompt = buildString {
            append("You write viral YouTube Shorts. Plan ONE Short for a faceless channel.\n")
            append("Niche: $niche\n")
            if (s.videoNotes.isNotBlank()) append("Channel style rules from the owner (follow them exactly, incl. language):\n${s.videoNotes}\n")
            if (trends.isNotBlank()) append("Trending ideas right now:\n$trends\n")
            if (notes.isNotBlank()) {
                append("This is a REVISION of today's video. Previous topic: ${v.topic}. Previous script: ${v.script}\n")
                append("The owner asked for these changes (apply all of them): $notes\n")
            }
            append(
                """
Rules:
- Pick the single best topic: strong hook, curiosity, high search demand. Original and accurate; no copyrighted characters or real-person impersonation.
- Narration: 90-130 words total (about 35-50 seconds spoken), first sentence is a scroll-stopping hook, short punchy sentences, end with a twist or question. No emojis, no stage directions.
- Split the narration into 5-7 scenes. For each scene write an image prompt: vivid, cinematic, vertical 9:16 composition, NO text or letters in the image.
- Title: max 70 characters, hook first. Description: 2-4 lines plus 3-5 hashtags including #shorts. Tags: 10-15 short tags.
Reply with ONLY this JSON, nothing else:
{"topic":"...","title":"...","description":"...","tags":["..."],"scenes":[{"narration":"...","image":"..."}]}
""".trimIndent()
            )
        }
        var last: Exception? = null
        repeat(2) {
            try {
                val body = JSONObject()
                    .put("contents", JSONArray().put(Gemini.userContent(prompt)))
                    .put("generationConfig", JSONObject().put("temperature", 0.9))
                val text = Gemini.textOf(Gemini.firstContent(Gemini.generate(s.apiKey, s.model, body)))
                return parsePlan(text)
            } catch (e: GeminiException) {
                throw StudioException("the AI couldn't write the script: ${e.message}")
            } catch (e: Exception) {
                last = e
            }
        }
        throw StudioException("the AI's script came back in the wrong format (${last?.message})")
    }

    private fun parsePlan(text: String): Plan {
        val a = text.indexOf('{'); val b = text.lastIndexOf('}')
        require(a >= 0 && b > a) { "no JSON" }
        val o = JSONObject(text.substring(a, b + 1))
        val sc = o.getJSONArray("scenes")
        val scenes = (0 until sc.length()).map { sc.getJSONObject(it) }
            .map { Scene(it.optString("narration").trim(), it.optString("image").trim()) }
            .filter { it.narration.isNotBlank() }
        require(scenes.size >= 2) { "too few scenes" }
        val tags = o.optJSONArray("tags")?.let { t -> (0 until t.length()).map { t.optString(it) }.filter { it.isNotBlank() } } ?: emptyList()
        return Plan(
            o.optString("topic").ifBlank { o.optString("title") }, o.optString("title").take(100),
            o.optString("description"), tags, scenes.map { if (it.image.isBlank()) it.copy(image = it.narration) else it },
        )
    }

    // ---------- 2. ElevenLabs voice ----------

    private suspend fun voiceOver(text: String, out: File) = withContext(Dispatchers.IO) {
        val s = Store.settings.value
        if (s.elevenKey.isBlank()) throw StudioException("there's no ElevenLabs key in Setup")
        val body = JSONObject().put("text", text).put("model_id", "eleven_multilingual_v2")
            .put("voice_settings", JSONObject().put("stability", 0.45).put("similarity_boost", 0.8))
        val req = Request.Builder()
            .url("https://api.elevenlabs.io/v1/text-to-speech/${s.voiceId.trim()}?output_format=mp3_44100_128")
            .header("xi-api-key", s.elevenKey.trim())
            .header("Accept", "audio/mpeg")
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        val resp = try { http.newCall(req).execute() } catch (e: Exception) { throw StudioException("couldn't reach ElevenLabs (no internet?)") }
        resp.use { r ->
            if (!r.isSuccessful) {
                val err = r.body?.string().orEmpty()
                val msg = runCatching { JSONObject(err).optJSONObject("detail")?.optString("message") }.getOrNull()?.ifBlank { null } ?: err.take(160)
                throw StudioException(
                    when {
                        r.code == 401 -> "ElevenLabs refused the key ($msg)"
                        msg.contains("free", true) && msg.contains("voice", true) -> "ElevenLabs says the James voice needs a paid plan ($msg)"
                        msg.contains("quota", true) || msg.contains("credits", true) -> "ElevenLabs credits are used up for this month ($msg)"
                        else -> "ElevenLabs error ${r.code}: $msg"
                    }
                )
            }
            r.body?.byteStream()?.use { input -> FileOutputStream(out).use { input.copyTo(it) } }
                ?: throw StudioException("ElevenLabs sent no audio")
        }
    }

    private fun durationMs(f: File): Long {
        val m = MediaMetadataRetriever()
        return try {
            m.setDataSource(f.absolutePath)
            m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } catch (e: Exception) { 0L } finally { runCatching { m.release() } }
    }

    // ---------- 3. pictures (Pollinations, free, one every ~45 s) ----------

    private var lastPictureAt = 0L

    private suspend fun picture(prompt: String, seed: Int, isFirst: Boolean): Bitmap? {
        val full = "$prompt, cinematic lighting, highly detailed, vertical composition, no text, no watermark"
        val url = "https://image.pollinations.ai/prompt/" + URLEncoder.encode(full.take(900), "UTF-8").replace("+", "%20") +
            "?width=576&height=1024&seed=${(System.currentTimeMillis() / 86_400_000L).toInt() * 10 + seed}"
        repeat(4) { attempt ->
            val wait = 46_000L - (System.currentTimeMillis() - lastPictureAt)
            if (!isFirst || attempt > 0) if (wait > 0) delay(wait)
            lastPictureAt = System.currentTimeMillis()
            val result = withContext(Dispatchers.IO) {
                try {
                    http.newCall(Request.Builder().url(url).build()).execute().use { r ->
                        when {
                            r.isSuccessful -> r.body?.bytes()?.let { BitmapFactory.decodeByteArray(it, 0, it.size) } to 0L
                            r.code == 402 || r.code == 429 -> null to ((r.header("Retry-After")?.toLongOrNull() ?: 50L) * 1000L)
                            else -> null to 5_000L
                        }
                    }
                } catch (e: Exception) { null to 5_000L }
            }
            result.first?.let { return it }
            delay(result.second)
        }
        return null
    }

    // ---------- 4. caption frames ----------

    data class Item(val file: File, val durationMs: Long, val zoomFrom: Float, val zoomTo: Float)

    private fun frames(scenes: List<Scene>, pictures: List<Bitmap>, audioMs: Long, work: File): List<Item> {
        // Captions in chunks of ~4 words, timed by their share of the narration's length.
        data class Chunk(val scene: Int, val text: String)
        val chunks = ArrayList<Chunk>()
        scenes.forEachIndexed { i, sc ->
            sc.narration.split(Regex("\\s+")).filter { it.isNotBlank() }.chunked(4).forEach { chunks.add(Chunk(i, it.joinToString(" "))) }
        }
        val weights = chunks.map { it.text.length + 3 }
        val total = weights.sum().toDouble()
        val lead = 150L // tiny tail so the last word isn't cut
        val items = ArrayList<Item>()
        val perScene = chunks.groupBy { it.scene }
        var idx = 0
        for ((sceneIdx, list) in perScene) {
            val base = cropTo916(pictures[sceneIdx])
            list.forEachIndexed { k, ch ->
                val ms = ((weights[idx] / total) * (audioMs + lead)).toLong().coerceAtLeast(250)
                val f = File(work, "f_${"%03d".format(idx)}.jpg")
                val frame = base.copy(Bitmap.Config.ARGB_8888, true)
                drawCaption(Canvas(frame), ch.text)
                FileOutputStream(f).use { frame.compress(Bitmap.CompressFormat.JPEG, 90, it) }
                frame.recycle()
                val z0 = 1.0f + 0.10f * k / list.size
                val z1 = 1.0f + 0.10f * (k + 1) / list.size
                items.add(Item(f, ms, z0, z1))
                idx++
            }
            base.recycle()
        }
        return items
    }

    private fun cropTo916(src: Bitmap): Bitmap {
        val out = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        val scale = maxOf(W / src.width.toFloat(), H / src.height.toFloat())
        val sw = (W / scale).toInt(); val sh = (H / scale).toInt()
        val sx = (src.width - sw) / 2; val sy = (src.height - sh) / 2
        Canvas(out).drawBitmap(src, Rect(sx, sy, sx + sw, sy + sh), Rect(0, 0, W, H), Paint(Paint.FILTER_BITMAP_FLAG))
        return out
    }

    private fun drawCaption(c: Canvas, text: String) {
        val t = text.uppercase()
        val fill = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; textSize = 86f; typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val stroke = TextPaint(fill).apply { style = Paint.Style.STROKE; strokeWidth = 14f; color = Color.BLACK; strokeJoin = Paint.Join.ROUND }
        val width = W - 140
        fun layout(p: TextPaint) = StaticLayout.Builder.obtain(t, 0, t.length, p, width).setAlignment(Layout.Alignment.ALIGN_CENTER).build()
        val sl = layout(stroke); val fl = layout(fill)
        c.save()
        c.translate(70f, H * 0.68f - sl.height / 2f)
        sl.draw(c); fl.draw(c)
        c.restore()
    }

    // ---------- 5. render MP4 with Media3 Transformer ----------

    private suspend fun render(context: Context, items: List<Item>, voice: File, out: File) = withContext(Dispatchers.Main) {
        val video = items.map { item ->
            var t0 = -1L
            val zoom = MatrixTransformation { t ->
                if (t0 < 0) t0 = t
                val f = ((t - t0) / (item.durationMs * 1000f)).coerceIn(0f, 1f)
                val z = item.zoomFrom + (item.zoomTo - item.zoomFrom) * f
                Matrix().apply { postScale(z, z) }
            }
            EditedMediaItem.Builder(
                MediaItem.Builder().setUri(Uri.fromFile(item.file)).setMimeType(MimeTypes.IMAGE_JPEG).setImageDurationMs(item.durationMs).build()
            ).setFrameRate(30).setEffects(Effects(emptyList<androidx.media3.common.audio.AudioProcessor>(), listOf<androidx.media3.common.Effect>(zoom))).build()
        }
        val audio = EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(voice))).build()
        val composition = Composition.Builder(EditedMediaItemSequence(video), EditedMediaItemSequence(listOf(audio)))
            .experimentalSetForceAudioTrack(true)
            .build()
        suspendCancellableCoroutine<Unit> { cont ->
            val transformer = Transformer.Builder(context)
                .setVideoMimeType(MimeTypes.VIDEO_H264)
                .setAudioMimeType(MimeTypes.AUDIO_AAC)
                .setLooper(Looper.getMainLooper())
                .addListener(object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                        if (cont.isActive) cont.resume(Unit)
                    }
                    override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                        if (cont.isActive) cont.resumeWithException(StudioException("making the MP4 failed: ${exportException.getErrorCodeName()}"))
                    }
                })
                .build()
            transformer.start(composition, out.absolutePath)
            cont.invokeOnCancellation { Handler(Looper.getMainLooper()).post { runCatching { transformer.cancel() } } }
        }
    }
}
