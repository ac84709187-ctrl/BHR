package com.brahma.echo.video

import android.Manifest
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.brahma.echo.BrahmaApp
import com.brahma.echo.R
import com.brahma.echo.call.CallActivity
import com.brahma.echo.call.CallSession
import com.brahma.echo.data.Store
import com.brahma.echo.data.VideoJob

/** The daily-video helpers: finding the file Gemini downloaded, approval, and handing it to YouTube. */
object VideoTools {
    const val YOUTUBE = "com.google.android.youtube"
    private const val APPROVAL_WINDOW_MS = 60 * 60_000L

    private val APPROVE = Regex(
        "\\b(approve|approved|approval|post it|post kar|publish|upload it|upload kar|go ahead|looks good|perfect|ship it|yes|yeah|haan|ok|okay|theek hai|done)\\b",
        RegexOption.IGNORE_CASE
    )
    private val NEGATE = Regex("\\b(don'?t|do not|not yet|wait|no|nahi|mat|later|cancel|change|revise|instead)\\b", RegexOption.IGNORE_CASE)

    /** Labels on YouTube's screens that would publish something. */
    val PUBLISH_LABEL = Regex("\\b(upload|post|publish|go live)\\b", RegexOption.IGNORE_CASE)

    fun canReadVideos(context: Context): Boolean = granted(context, readPermission())

    fun readPermission(): String =
        if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_VIDEO else Manifest.permission.READ_EXTERNAL_STORAGE

    private fun granted(context: Context, p: String) =
        ContextCompat.checkSelfPermission(context, p) == PackageManager.PERMISSION_GRANTED

    /** True when today's video was approved by the user recently enough to publish it now. */
    fun isApproved(v: VideoJob = Store.todayVideo()): Boolean =
        v.status == "approved" && System.currentTimeMillis() - v.approvedAt < APPROVAL_WINDOW_MS

    /** Approval only counts if the user's own latest words say so — the model can't approve on its own. */
    fun approve(lastUserText: String): String? {
        val t = lastUserText.trim()
        if (t.isEmpty() || !APPROVE.containsMatchIn(t) || NEGATE.containsMatchIn(t)) {
            return "The user's latest message (\"${t.take(80)}\") is not a clear approval. Ask them: approve, revise, or show me?"
        }
        Store.updateVideo { it.copy(status = "approved", approvedAt = System.currentTimeMillis()) }
        return null
    }

    fun savePlan(topic: String, title: String, description: String, tags: String): VideoJob =
        Store.updateVideo { v ->
            v.copy(
                topic = topic.ifBlank { v.topic }, title = title.ifBlank { v.title },
                description = description.ifBlank { v.description }, tags = tags.ifBlank { v.tags },
                status = if (v.status == "planning") "making" else v.status,
            )
        }

    /** Finds the newest video saved on the phone in the last [minutes] minutes and makes it today's video. */
    fun findNewVideo(context: Context, minutes: Int): String {
        val cutoffSec = System.currentTimeMillis() / 1000 - minutes.coerceIn(1, 24 * 60) * 60L
        val projection = arrayOf(
            MediaStore.Video.Media._ID, MediaStore.Video.Media.DISPLAY_NAME, MediaStore.Video.Media.DATE_ADDED,
            MediaStore.Video.Media.DURATION, MediaStore.Video.Media.SIZE, MediaStore.Video.Media.WIDTH, MediaStore.Video.Media.HEIGHT,
        )
        context.contentResolver.query(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI, projection,
            "${MediaStore.Video.Media.DATE_ADDED} >= ?", arrayOf(cutoffSec.toString()),
            "${MediaStore.Video.Media.DATE_ADDED} DESC"
        )?.use { c ->
            if (!c.moveToFirst()) return ""
            val id = c.getLong(0)
            val name = c.getString(1).orEmpty()
            val durSec = c.getLong(3) / 1000
            val sizeMb = c.getLong(4) / 1_048_576.0
            val w = c.getInt(5); val h = c.getInt(6)
            val uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id)
            Store.updateVideo { v ->
                val changed = v.uri != uri.toString()
                v.copy(
                    uri = uri.toString(), fileName = name,
                    status = if (changed) "ready" else v.status,
                    approvedAt = if (changed) 0 else v.approvedAt,
                    revisions = if (changed && v.uri.isNotBlank()) v.revisions + 1 else v.revisions,
                )
            }
            val shape = when { w <= 0 || h <= 0 -> "unknown shape"; h > w -> "vertical (good for Shorts)"; h == w -> "square"; else -> "horizontal" }
            return "Found \"$name\": ${durSec}s, ${"%.1f".format(sizeMb)} MB, ${w}x$h $shape. Saved as today's video."
        }
        return ""
    }

    fun viewIntent(uri: String): Intent =
        Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(uri), "video/*")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)

    fun shareToYouTubeIntent(v: VideoJob): Intent {
        val uri = Uri.parse(v.uri)
        val text = listOf(v.title, v.description).filter { it.isNotBlank() }.joinToString("\n\n")
        return Intent(Intent.ACTION_SEND)
            .setType("video/*")
            .setPackage(YOUTUBE)
            .putExtra(Intent.EXTRA_STREAM, uri)
            .putExtra(Intent.EXTRA_TITLE, v.title)
            .putExtra(Intent.EXTRA_SUBJECT, v.title)
            .putExtra(Intent.EXTRA_TEXT, text)
            .also { it.clipData = ClipData.newRawUri(v.title, uri) }
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    /** When no call is open, a notification that rings Brahma back to review the finished video. */
    fun notifyReady(context: Context) {
        val v = Store.todayVideo()
        val pi = PendingIntent.getActivity(
            context, 46,
            Intent(context, CallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra(CallActivity.EXTRA_ANSWER, true),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val n = NotificationCompat.Builder(context, BrahmaApp.CH_REMINDER)
            .setSmallIcon(R.drawable.ic_stat_brahma)
            .setContentTitle("Today's video is ready")
            .setContentText(v.title.ifBlank { v.topic }.ifBlank { "Tap to review and approve" })
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .setColor(0xFFFFBE1A.toInt())
            .build()
        try { context.getSystemService(NotificationManager::class.java).notify(4003, n) } catch (_: SecurityException) {}
    }

    fun callIsOpen(): Boolean = CallSession.active.value
}
