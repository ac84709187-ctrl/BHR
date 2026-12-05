package com.brahma.echo.schedule

import android.content.Context
import com.brahma.echo.automation.NotifLog
import com.brahma.echo.brain.Gemini
import com.brahma.echo.data.Store
import com.brahma.echo.data.brainReady
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Builds the morning briefing and the evening progress review. */
object Briefing {
    private val TIME = DateTimeFormatter.ofPattern("h:mm a", Locale.ENGLISH)
    private val DAY = DateTimeFormatter.ofPattern("EEEE, d MMMM", Locale.ENGLISH)

    fun timeOf(ms: Long): String = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).format(TIME)

    private fun startOf(d: LocalDate) = d.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()

    /** Everything Brahma knows about a day, as plain text for the model or for display. */
    fun dayData(context: Context, date: LocalDate): String {
        val from = startOf(date); val to = startOf(date.plusDays(1))
        val sb = StringBuilder()
        sb.append("Date: ").append(date.format(DAY)).append('\n')
        val own = Store.events.value.filter { it.start in from until to }
        val dev = DeviceCalendar.day(context, date)
        if (own.isEmpty() && dev.isEmpty()) sb.append("Schedule: nothing scheduled.\n") else {
            sb.append("Schedule:\n")
            own.forEach { sb.append("- ").append(timeOf(it.start)).append(" ").append(it.title).append(" [id ").append(it.id).append("]\n") }
            dev.forEach { sb.append("- ").append(if (it.allDay) "all day" else timeOf(it.begin)).append(" ").append(it.title).append(" (phone calendar)\n") }
        }
        val rem = Store.reminders.value.filter { !it.fired && it.at in from until to }
        if (rem.isNotEmpty()) {
            sb.append("Reminders:\n")
            rem.forEach { sb.append("- ").append(timeOf(it.at)).append(" ").append(it.text).append('\n') }
        }
        return sb.toString()
    }

    fun progressData(): String {
        val today = startOf(LocalDate.now())
        val tasks = Store.tasks.value
        val doneToday = tasks.filter { it.done && it.doneAt >= today }
        val open = tasks.filter { !it.done }
        val sb = StringBuilder()
        sb.append("Tasks done today: ").append(doneToday.size).append(" of ").append(doneToday.size + open.size).append('\n')
        doneToday.forEach { sb.append("  ✓ ").append(it.title).append('\n') }
        if (open.isNotEmpty()) {
            sb.append("Open tasks:\n")
            open.forEach { sb.append("  - ").append(it.title).append(if (it.due.isNotBlank()) " (due ${it.due})" else "").append(" [id ").append(it.id).append("]\n") }
        }
        return sb.toString()
    }

    fun notificationData(context: Context, hours: Int): String {
        val items = NotifLog.recent(context, System.currentTimeMillis() - hours * 3_600_000L, 30)
        if (items.isEmpty()) return ""
        val byApp = items.groupBy { it.app }.entries.sortedByDescending { it.value.size }
        val sb = StringBuilder("Notifications in the last $hours h: ")
        sb.append(byApp.joinToString(", ") { "${it.key} ${it.value.size}" }).append('\n')
        items.take(10).forEach { sb.append("  - ").append(it.app).append(": ").append(it.title).append(" — ").append(it.text.take(100)).append('\n') }
        return sb.toString()
    }

    fun localSummary(context: Context, morning: Boolean): String {
        val s = Store.settings.value
        val name = s.ownerName.ifBlank { "" }
        val date = if (morning) LocalDate.now() else LocalDate.now().plusDays(1)
        val own = Store.events.value.filter { it.start in startOf(date) until startOf(date.plusDays(1)) }.size +
            DeviceCalendar.day(context, date).size
        val open = Store.tasks.value.count { !it.done }
        val done = Store.tasks.value.count { it.done && it.doneAt >= startOf(LocalDate.now()) }
        return if (morning)
            "Good morning${if (name.isNotEmpty()) ", $name" else ""}. Today is ${LocalDate.now().format(DAY)}. You have $own scheduled ${if (own == 1) "item" else "items"} and $open open ${if (open == 1) "task" else "tasks"}."
        else
            "Evening review${if (name.isNotEmpty()) ", $name" else ""}: you finished $done ${if (done == 1) "task" else "tasks"} today and $open ${if (open == 1) "is" else "are"} still open. Tomorrow has $own scheduled ${if (own == 1) "item" else "items"}."
    }

    /** Full AI briefing; falls back to [localSummary] if Gemini isn't available. */
    suspend fun compose(context: Context, morning: Boolean): String {
        val s = Store.settings.value
        if (!s.brainReady) return localSummary(context, morning)
        val facts = Store.facts.value.takeLast(30).joinToString("\n") { "- ${it.fact}" }
        val data = StringBuilder()
        if (morning) {
            data.append(dayData(context, LocalDate.now())).append('\n').append(progressData()).append('\n')
            data.append(notificationData(context, 12))
        } else {
            data.append("TODAY\n").append(progressData()).append('\n')
            data.append("TOMORROW\n").append(dayData(context, LocalDate.now().plusDays(1))).append('\n')
            data.append(notificationData(context, 10))
        }
        val web = s.briefingWeb && morning
        val prompt = buildString {
            append("You are ${s.assistantName}, a personal AI assistant like JARVIS, speaking to ${s.ownerName.ifBlank { "your user" }}")
            if (s.ownerRole.isNotBlank()) append(" (${s.ownerRole})")
            append(".\n")
            if (facts.isNotEmpty()) append("What you know about them:\n$facts\n")
            Store.rules.value.filter { it.active }.takeIf { it.isNotEmpty() }?.let { r -> append("Their standing rules for you:\n" + r.joinToString("\n") { "- ${it.rule}" } + "\n") }
            append("\nDATA\n").append(data).append("\n")
            if (morning) {
                append("Write their spoken MORNING BRIEFING: greeting, today's schedule in time order, the 1–3 most important tasks, anything notable from notifications")
                if (web) append(if (s.city.isNotBlank()) ", today's weather in ${s.city} and one important India news headline (use Google Search)" else ", and one important India news headline (use Google Search)")
                append(". End with one line of focus advice.")
            } else {
                append("Write their spoken EVENING REVIEW: what they got done today (be specific and honest, no fake praise), what's still open, tomorrow's schedule, and the top 3 things to do first tomorrow.")
            }
            append(" Under 140 words, natural spoken style, no markdown, no lists with symbols. Mirror Hinglish if their rules ask for it.")
        }
        return try {
            val body = JSONObject().put("contents", JSONArray().put(Gemini.userContent(prompt)))
            if (web) body.put("tools", JSONArray().put(JSONObject().put("google_search", JSONObject())))
            Gemini.textOf(Gemini.firstContent(Gemini.generate(s.apiKey, s.model, body))).ifBlank { localSummary(context, morning) }
        } catch (e: Exception) {
            localSummary(context, morning)
        }
    }
}
