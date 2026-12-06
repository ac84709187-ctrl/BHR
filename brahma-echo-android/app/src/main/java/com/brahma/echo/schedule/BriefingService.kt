package com.brahma.echo.schedule

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.brahma.echo.BrahmaApp
import com.brahma.echo.R
import com.brahma.echo.call.CallRinger
import com.brahma.echo.call.CallSession
import com.brahma.echo.studio.StudioRunner
import com.brahma.echo.data.Store
import com.brahma.echo.data.brainReady
import com.brahma.echo.voice.Speaker
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger

/** Short-lived service that runs when an alarm fires: speaks and shows the briefing or reminder. */
class BriefingService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val running = AtomicInteger(0)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val n = NotificationCompat.Builder(this, BrahmaApp.CH_AGENT)
            .setSmallIcon(R.drawable.ic_stat_brahma)
            .setContentTitle(Store.settings.value.assistantName)
            .setContentText("Preparing your update…")
            .setOngoing(true)
            .build()
        try {
            ServiceCompat.startForeground(this, 1002, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } catch (e: Exception) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val kind = intent?.getStringExtra("kind").orEmpty()
        val id = intent?.getStringExtra("id").orEmpty()
        running.incrementAndGet()
        scope.launch {
            try {
                handle(kind, id)
            } finally {
                Scheduler.rescheduleAll(this@BriefingService)
                if (running.decrementAndGet() == 0) {
                    ServiceCompat.stopForeground(this@BriefingService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun handle(kind: String, id: String) {
        val s = Store.settings.value
        val who = if (s.ownerName.isNotBlank()) s.ownerName + ", " else ""
        when (kind) {
            StudioRunner.KIND_PREP, StudioRunner.KIND_MAKE, StudioRunner.KIND_UPLOAD -> StudioRunner.handle(this@BriefingService, kind, id)
            Scheduler.ACTION_MORNING, ACTION_CALL_NOW -> if (kind == ACTION_CALL_NOW || (s.morningCall && s.brainReady)) {
                // Brahma calls: ring until answered; the call screen takes over the conversation.
                if (!CallSession.active.value) CallRinger.ring(this@BriefingService)
            } else {
                val text = withTimeoutOrNull(60_000) { Briefing.compose(this@BriefingService, true) } ?: Briefing.localSummary(this, true)
                Notifier.briefing(this, "Morning briefing", text)
                Store.addChat("brahma", text)
                if (s.speakBriefings) say(text)
            }
            Scheduler.ACTION_EVENING -> {
                val morning = kind == Scheduler.ACTION_MORNING
                val text = withTimeoutOrNull(60_000) { Briefing.compose(this@BriefingService, morning) } ?: Briefing.localSummary(this, morning)
                Notifier.briefing(this, if (morning) "Morning briefing" else "Evening review", text)
                Store.addChat("brahma", text)
                if (s.speakBriefings) say(text)
            }
            Scheduler.ACTION_REMINDER -> {
                val r = Store.reminders.value.find { it.id == id } ?: return
                if (r.fired) return
                Store.markReminderFired(r.id)
                Notifier.reminder(this, "Reminder", r.text, r.id.hashCode())
                say("${who}reminder: ${r.text}")
            }
            Scheduler.ACTION_EVENT -> {
                val e = Store.events.value.find { it.id == id } ?: return
                val mins = ((e.start - System.currentTimeMillis()) / 60_000).toInt()
                val whenTxt = if (mins <= 1) "now" else "in $mins minutes, at ${Briefing.timeOf(e.start)}"
                Notifier.reminder(this, e.title, "Starts $whenTxt", e.id.hashCode())
                say("${who}${e.title} starts $whenTxt.")
            }
        }
    }

    private suspend fun say(text: String) {
        val done = CompletableDeferred<Unit>()
        Speaker.speak(text) { done.complete(Unit) }
        withTimeoutOrNull(120_000) { done.await() }
    }

    companion object {
        const val ACTION_CALL_NOW = "com.brahma.echo.CALL_NOW"

        /** "Call me now" from Setup: rings exactly like the scheduled call. */
        fun callNow(context: android.content.Context) {
            val i = Intent(context, BriefingService::class.java).putExtra("kind", ACTION_CALL_NOW)
            androidx.core.content.ContextCompat.startForegroundService(context, i)
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
