package com.brahma.echo.schedule

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.CalendarContract
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.brahma.echo.BrahmaApp
import com.brahma.echo.R
import com.brahma.echo.data.Store
import com.brahma.echo.studio.StudioRunner
import com.brahma.echo.ui.MainActivity
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

/** Sets the phone's alarms for briefings, reminders and event alerts. They fire even with the screen off. */
object Scheduler {
    const val ACTION_MORNING = "com.brahma.echo.MORNING"
    const val ACTION_EVENING = "com.brahma.echo.EVENING"
    const val ACTION_REMINDER = "com.brahma.echo.REMINDER"
    const val ACTION_EVENT = "com.brahma.echo.EVENT"

    fun canExact(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 31) return true
        return context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()
    }

    @Synchronized
    fun rescheduleAll(context: Context) {
        val ctx = context.applicationContext
        val prefs = ctx.getSharedPreferences("brahma_alarms", Context.MODE_PRIVATE)
        val previous = prefs.getStringSet("keys", emptySet()) ?: emptySet()
        val now = System.currentTimeMillis()
        val wanted = HashMap<String, Long>()
        val s = Store.settings.value

        if (s.morningOn) wanted["$ACTION_MORNING|daily"] = nextDaily(s.morningMinutes)
        if (s.eveningOn) wanted["$ACTION_EVENING|daily"] = nextDaily(s.eveningMinutes)
        // Daily video: start making it ~40 minutes before the morning call; upload an approved one at its time.
        if (s.dailyVideo) wanted["${StudioRunner.KIND_PREP}|daily"] = nextDaily(((s.morningMinutes - 40) % 1440 + 1440) % 1440)
        Store.video.value?.let { v ->
            if (v.status == "approved" && v.uploadAt > 0) wanted["${StudioRunner.KIND_UPLOAD}|${v.date}"] = maxOf(v.uploadAt, now + 2000)
        }
        Store.reminders.value.filter { !it.fired && it.at > now - 60_000 }.forEach {
            wanted["$ACTION_REMINDER|${it.id}"] = maxOf(it.at, now + 1000)
        }
        Store.events.value.forEach { e ->
            val at = e.start - e.remindBefore * 60_000L
            if (at > now) wanted["$ACTION_EVENT|${e.id}"] = at
        }

        (previous - wanted.keys).forEach { key ->
            val (action, id) = key.split("|", limit = 2).let { it[0] to it.getOrElse(1) { "" } }
            ctx.getSystemService(AlarmManager::class.java).cancel(pending(ctx, action, id))
        }
        wanted.forEach { (key, at) ->
            val (action, id) = key.split("|", limit = 2).let { it[0] to it.getOrElse(1) { "" } }
            setAt(ctx, at, pending(ctx, action, id))
        }
        prefs.edit().putStringSet("keys", wanted.keys.toSet()).apply()
    }

    private fun pending(ctx: Context, action: String, id: String): PendingIntent {
        val i = Intent(ctx, AlarmReceiver::class.java).setAction(action).putExtra("id", id)
        return PendingIntent.getBroadcast(ctx, (action + id).hashCode(), i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun setAt(ctx: Context, at: Long, pi: PendingIntent) {
        val am = ctx.getSystemService(AlarmManager::class.java)
        try {
            if (canExact(ctx)) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
            else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        } catch (e: SecurityException) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        }
    }

    fun nextDaily(minutesOfDay: Int): Long {
        val now = ZonedDateTime.now()
        var t = now.withHour(minutesOfDay / 60).withMinute(minutesOfDay % 60).withSecond(0).withNano(0)
        if (!t.isAfter(now.plusSeconds(5))) t = t.plusDays(1)
        return t.toInstant().toEpochMilli()
    }
}

class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val id = intent.getStringExtra("id").orEmpty()
        val svc = Intent(context, BriefingService::class.java).putExtra("kind", action).putExtra("id", id)
        try {
            ContextCompat.startForegroundService(context, svc)
        } catch (e: Exception) {
            // Android refused a background start (inexact alarm). Fall back to a plain notification.
            val pending = goAsync()
            BrahmaApp.scope.launch {
                try { fallback(context.applicationContext, action, id) } finally { pending.finish() }
            }
        }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Scheduler.rescheduleAll(context)
    }
}

private fun fallback(context: Context, action: String, id: String) {
    when (action) {
        Scheduler.ACTION_REMINDER -> Store.reminders.value.find { it.id == id }?.let {
            Store.markReminderFired(it.id)
            Notifier.reminder(context, "Reminder", it.text, it.id.hashCode())
        }
        Scheduler.ACTION_EVENT -> Store.events.value.find { it.id == id }?.let {
            Notifier.reminder(context, it.title, "Starts at " + Briefing.timeOf(it.start), it.id.hashCode())
        }
        StudioRunner.KIND_PREP, StudioRunner.KIND_UPLOAD ->
            Notifier.reminder(context, "Today's video", "Android stopped Brahma from working in the background. Open Brahma and allow 'Battery: unrestricted' in Setup.", 77)
        else -> Notifier.briefing(
            context,
            if (action == Scheduler.ACTION_MORNING) "Morning briefing" else "Evening review",
            Briefing.localSummary(context, action == Scheduler.ACTION_MORNING)
        )
    }
    Scheduler.rescheduleAll(context)
}

/** Reads the phone's own calendar (Google Calendar etc.) if the user allowed it. */
object DeviceCalendar {
    data class Item(val title: String, val begin: Long, val end: Long, val allDay: Boolean)

    fun granted(context: Context) =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED

    fun between(context: Context, start: Long, end: Long): List<Item> {
        if (!granted(context)) return emptyList()
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon().also {
            android.content.ContentUris.appendId(it, start)
            android.content.ContentUris.appendId(it, end)
        }.build()
        val out = ArrayList<Item>()
        runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(CalendarContract.Instances.TITLE, CalendarContract.Instances.BEGIN, CalendarContract.Instances.END, CalendarContract.Instances.ALL_DAY),
                null, null, CalendarContract.Instances.BEGIN + " ASC"
            )?.use { c ->
                while (c.moveToNext() && out.size < 40) {
                    out.add(Item(c.getString(0) ?: "(no title)", c.getLong(1), c.getLong(2), c.getInt(3) == 1))
                }
            }
        }
        return out
    }

    fun day(context: Context, date: LocalDate): List<Item> {
        val z = ZoneId.systemDefault()
        return between(context, date.atStartOfDay(z).toInstant().toEpochMilli(), date.plusDays(1).atStartOfDay(z).toInstant().toEpochMilli())
    }
}

object Notifier {
    private fun openApp(context: Context): PendingIntent =
        PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    private fun post(context: Context, id: Int, n: Notification) {
        try { context.getSystemService(NotificationManager::class.java).notify(id, n) } catch (_: SecurityException) {}
    }

    fun briefing(context: Context, title: String, text: String) {
        val n = NotificationCompat.Builder(context, BrahmaApp.CH_BRIEFING)
            .setSmallIcon(R.drawable.ic_stat_brahma)
            .setContentTitle(title)
            .setContentText(text.take(120))
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(openApp(context))
            .setAutoCancel(true)
            .setColor(0xFFFFBE1A.toInt())
            .build()
        post(context, 2001, n)
    }

    fun reminder(context: Context, title: String, text: String, id: Int) {
        val n = NotificationCompat.Builder(context, BrahmaApp.CH_REMINDER)
            .setSmallIcon(R.drawable.ic_stat_brahma)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setContentIntent(openApp(context))
            .setAutoCancel(true)
            .setColor(0xFFFFBE1A.toInt())
            .build()
        post(context, 3000 + (id and 0xFFFF), n)
    }
}
