package com.brahma.echo.studio

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.brahma.echo.BrahmaApp
import com.brahma.echo.R
import com.brahma.echo.call.CallRinger
import com.brahma.echo.call.CallSession
import com.brahma.echo.call.ProblemCall
import com.brahma.echo.data.Store
import com.brahma.echo.schedule.BriefingService
import com.brahma.echo.schedule.Scheduler
import com.brahma.echo.voice.Speaker
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean

/** Runs the background video jobs (make / upload) inside BriefingService and tells the user how it went. */
object StudioRunner {
    const val KIND_PREP = "com.brahma.echo.VIDEO_PREP"     // daily alarm before the morning call
    const val KIND_MAKE = "com.brahma.echo.VIDEO_MAKE"     // remake now (revision / manual)
    const val KIND_UPLOAD = "com.brahma.echo.VIDEO_UPLOAD" // approved video's upload time
    private const val PROGRESS_ID = 1002 // BriefingService's own notification

    private val busy = AtomicBoolean(false)
    val isBusy: Boolean get() = busy.get()

    /** Start a background job (call from a foreground context: activity, call screen, or alarm). */
    fun start(context: Context, kind: String, notes: String = "") {
        ContextCompat.startForegroundService(
            context, Intent(context, BriefingService::class.java).putExtra("kind", kind).putExtra("id", notes)
        )
    }

    fun authority(context: Context) = context.packageName + ".files"

    fun videoUri(context: Context, path: String): Uri = FileProvider.getUriForFile(context, authority(context), File(path))

    suspend fun handle(context: Context, kind: String, notes: String) {
        when (kind) {
            KIND_PREP -> {
                val v = Store.todayVideo()
                if (Store.settings.value.dailyVideo && v.status in setOf("planning", "failed")) make(context, "", fromPrep = true)
            }
            KIND_MAKE -> make(context, notes, fromPrep = false)
            KIND_UPLOAD -> upload(context)
        }
    }

    private suspend fun make(context: Context, notes: String, fromPrep: Boolean) {
        if (!busy.compareAndSet(false, true)) return
        try {
            Store.updateVideo { it.copy(status = "making", error = "", notes = notes.ifBlank { it.notes }) }
            val file = Studio.make(context, notes) { line -> progress(context, line) }
            val wasRevision = notes.isNotBlank()
            Store.updateVideo {
                it.copy(
                    status = "ready", filePath = file.absolutePath, uri = videoUri(context, file.absolutePath).toString(),
                    fileName = file.name, approvedAt = 0, uploadAt = 0, revisions = if (wasRevision) it.revisions + 1 else it.revisions,
                )
            }
            Store.addChat("brahma", "Today's video is ready: ${Store.todayVideo().title}")
            // Before the morning call, the call itself will pitch it. Otherwise ring the user now.
            val beforeMorningCall = fromPrep && System.currentTimeMillis() < todayAt(Store.settings.value.morningMinutes)
            if (!beforeMorningCall) readyCall(context)
        } catch (e: StudioException) {
            fail(context, e.message ?: "something failed")
        } catch (e: kotlinx.coroutines.CancellationException) {
            Store.updateVideo { it.copy(status = "failed", error = "stopped") }
            throw e
        } catch (e: Exception) {
            fail(context, "an unexpected error: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            busy.set(false)
        }
    }

    private suspend fun fail(context: Context, reason: String) {
        Store.updateVideo { it.copy(status = "failed", error = reason) }
        Store.addChat("error", "Today's video failed: $reason")
        ProblemCall.ring(context, "today's video failed: $reason")
    }

    private suspend fun readyCall(context: Context) {
        if (CallSession.active.value) {
            Speaker.speak("Your video is ready: ${Store.todayVideo().title}. Approve it, change something, or should I show you?")
            return
        }
        CallSession.purpose = "ready" // also used if they miss it and call back
        CallRinger.ring(context, reason = null, title = "Today's video is ready")
    }

    private suspend fun upload(context: Context) {
        val v = Store.todayVideo()
        if (v.status != "approved") return
        if (!busy.compareAndSet(false, true)) return
        try {
            progress(context, "Uploading today's video to YouTube")
            Store.updateVideo { it.copy(status = "uploading") }
            val tags = v.tags.split(',').map { it.trim() }.filter { it.isNotBlank() }
            val id = YouTube.upload(context, File(v.filePath), v.title, v.description, tags)
            Store.updateVideo { it.copy(status = "uploaded", youtubeId = id) }
            Store.addChat("brahma", "Uploaded \"${v.title}\" as private. Tap the notification to make it Public: ${YouTube.studioUrl(id)}")
            notifyUploaded(context, id, v.title)
        } catch (e: StudioException) {
            Store.updateVideo { it.copy(status = "approved", uploadAt = 0, error = e.message.orEmpty()) }
            Store.addChat("error", "Upload failed: ${e.message}")
            ProblemCall.ring(context, "the YouTube upload failed: ${e.message}")
        } catch (e: Exception) {
            Store.updateVideo { it.copy(status = "approved", uploadAt = 0, error = e.message.orEmpty()) }
            ProblemCall.ring(context, "the YouTube upload failed: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            busy.set(false)
        }
    }

    /** Approve today's video: it uploads at the set time (or right away if that time has passed / [now]). */
    fun approve(context: Context, now: Boolean): Long {
        val at = if (now) System.currentTimeMillis() + 5_000 else maxOf(todayAt(Store.settings.value.uploadMinutes), System.currentTimeMillis() + 5_000)
        Store.updateVideo { it.copy(status = "approved", approvedAt = System.currentTimeMillis(), uploadAt = at, error = "") }
        Scheduler.rescheduleAll(context)
        return at
    }

    fun todayAt(minutes: Int): Long =
        LocalDate.now().atStartOfDay(ZoneId.systemDefault()).plusMinutes(minutes.toLong()).toInstant().toEpochMilli()

    private fun progress(context: Context, line: String) {
        val n = NotificationCompat.Builder(context, BrahmaApp.CH_AGENT)
            .setSmallIcon(R.drawable.ic_stat_brahma)
            .setContentTitle("Making today's video")
            .setContentText(line)
            .setOngoing(true)
            .setSilent(true)
            .build()
        try { context.getSystemService(NotificationManager::class.java).notify(PROGRESS_ID, n) } catch (_: SecurityException) {}
    }

    private fun notifyUploaded(context: Context, id: String, title: String) {
        val open = PendingIntent.getActivity(
            context, 47, Intent(Intent.ACTION_VIEW, Uri.parse(YouTube.studioUrl(id))).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val n = NotificationCompat.Builder(context, BrahmaApp.CH_REMINDER)
            .setSmallIcon(R.drawable.ic_stat_brahma)
            .setContentTitle("Uploaded (private): tap to make it Public")
            .setContentText(title)
            .setStyle(NotificationCompat.BigTextStyle().bigText("\"$title\" is on your channel as Private. Tap, then set Visibility → Public."))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(open)
            .setAutoCancel(true)
            .setColor(0xFFFFBE1A.toInt())
            .build()
        try { context.getSystemService(NotificationManager::class.java).notify(4004, n) } catch (_: SecurityException) {}
    }
}
