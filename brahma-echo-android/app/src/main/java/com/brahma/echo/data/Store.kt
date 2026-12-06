package com.brahma.echo.data

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

data class Fact(val id: String, val fact: String, val category: String, val at: Long)
data class Rule(val id: String, val rule: String, val active: Boolean, val at: Long)
data class Task(val id: String, val title: String, val done: Boolean, val due: String, val at: Long, val doneAt: Long)
data class Event(val id: String, val title: String, val start: Long, val end: Long, val remindBefore: Int)
data class Reminder(val id: String, val text: String, val at: Long, val fired: Boolean)
data class ChatMsg(val id: String, val role: String, val text: String, val at: Long) // role: user | brahma | step | error

data class Settings(
    val apiKey: String = "",
    val provider: String = "gemini", // gemini (Google key) | puter (Puter token)
    val keys: Map<String, String> = emptyMap(),   // provider id → API key/token (non-Google brains)
    val models: Map<String, String> = emptyMap(), // provider id → chosen model
    val model: String = "gemini-3.5-flash-lite",
    val assistantName: String = "Brahma Echo",
    val ownerName: String = "",
    val ownerRole: String = "",
    val city: String = "",
    val mode: String = "professional",
    val custom: String = "",
    val morningMinutes: Int = 8 * 60,
    val eveningMinutes: Int = 21 * 60,
    val morningOn: Boolean = true,
    val eveningOn: Boolean = true,
    val speakReplies: Boolean = true,
    val speakBriefings: Boolean = true,
    val briefingWeb: Boolean = true,
    val confirmRisky: Boolean = true,
    val voiceLang: String = "en-IN",
    // Daily YouTube video
    val dailyVideo: Boolean = false,
    val morningCall: Boolean = true,
    val gemName: String = "",
    val channelNiche: String = "",
    val videoNotes: String = "",
    val elevenKey: String = "",
    val voiceId: String = "nZyvxotzaGDEPIaigNEe", // ElevenLabs "James - Calm, Measured and Husky"
    val uploadMinutes: Int = 18 * 60,
    val youtubeLinked: Boolean = false,
    val ytClientId: String = "",
    val ytClientSecret: String = "",
    val ytRefresh: String = "",
)

/** Today's video: what Brahma is making, where the file is, and whether the user approved it. */
data class VideoJob(
    val date: String,
    val topic: String = "",
    val title: String = "",
    val description: String = "",
    val tags: String = "",
    val uri: String = "",
    val fileName: String = "",
    val status: String = "planning", // planning | making | ready | approved | published
    val approvedAt: Long = 0,
    val revisions: Int = 0,
    val script: String = "",
    val filePath: String = "",
    val uploadAt: Long = 0,
    val youtubeId: String = "",
    val notes: String = "",
    val error: String = "",
)

/** True when Brahma has a working brain configured (Google key or Puter token). */
val Settings.brainReady: Boolean get() = if (provider == "gemini") apiKey.isNotBlank() else keyFor(provider).isNotBlank()

fun Settings.keyFor(id: String): String = keys[id].orEmpty()

fun Settings.modelFor(id: String): String =
    models[id]?.takeIf { it.isNotBlank() } ?: com.brahma.echo.brain.Compat.provider(id)?.defaultModel.orEmpty()

fun newId(): String = UUID.randomUUID().toString().substring(0, 8)

/**
 * All of Brahma's data lives in one private SharedPreferences file as JSON.
 * Every list is exposed as a StateFlow so the UI updates live, including when the
 * agent changes something from the background.
 */
object Store {
    private lateinit var prefs: SharedPreferences
    private lateinit var appContext: Context

    val settings = MutableStateFlow(Settings())
    val facts = MutableStateFlow<List<Fact>>(emptyList())
    val rules = MutableStateFlow<List<Rule>>(emptyList())
    val tasks = MutableStateFlow<List<Task>>(emptyList())
    val events = MutableStateFlow<List<Event>>(emptyList())
    val reminders = MutableStateFlow<List<Reminder>>(emptyList())
    val chat = MutableStateFlow<List<ChatMsg>>(emptyList())
    val video = MutableStateFlow<VideoJob?>(null)

    /** Called whenever anything time-related changes so alarms get rescheduled. */
    var onScheduleChanged: (() -> Unit)? = null

    fun init(context: Context) {
        appContext = context.applicationContext
        prefs = appContext.getSharedPreferences("brahma_store", Context.MODE_PRIVATE)
        settings.value = readSettings()
        facts.value = readList("facts") { Fact(it.getString("id"), it.getString("fact"), it.optString("category", "general"), it.optLong("at")) }
        rules.value = readList("rules") { Rule(it.getString("id"), it.getString("rule"), it.optBoolean("active", true), it.optLong("at")) }
        tasks.value = readList("tasks") { Task(it.getString("id"), it.getString("title"), it.optBoolean("done"), it.optString("due"), it.optLong("at"), it.optLong("doneAt")) }
        events.value = readList("events") { Event(it.getString("id"), it.getString("title"), it.getLong("start"), it.optLong("end"), it.optInt("remindBefore", 10)) }
        reminders.value = readList("reminders") { Reminder(it.getString("id"), it.getString("text"), it.getLong("at"), it.optBoolean("fired")) }
        video.value = runCatching {
            val o = JSONObject(prefs.getString("video", "") ?: "")
            VideoJob(
                o.getString("date"), o.optString("topic"), o.optString("title"), o.optString("description"), o.optString("tags"),
                o.optString("uri"), o.optString("fileName"), o.optString("status", "planning"), o.optLong("approvedAt"), o.optInt("revisions"),
                o.optString("script"), o.optString("filePath"), o.optLong("uploadAt"), o.optString("youtubeId"), o.optString("notes"), o.optString("error"),
            )
        }.getOrNull()
        chat.value = readList("chat") { ChatMsg(it.getString("id"), it.getString("role"), it.getString("text"), it.optLong("at")) }
    }

    // ---------- settings ----------
    private fun readSettings(): Settings {
        val o = runCatching { JSONObject(prefs.getString("settings", "{}") ?: "{}") }.getOrElse { JSONObject() }
        val d = Settings()
        return Settings(
            apiKey = o.optString("apiKey", d.apiKey),
            provider = o.optString("provider", d.provider),
            keys = readMap(o.optJSONObject("keys")).let { m ->
                // v1.0.4 stored the Puter token separately
                val old = o.optString("puterToken")
                if (old.isNotBlank() && m["puter"].isNullOrBlank()) m + ("puter" to old) else m
            },
            models = readMap(o.optJSONObject("models")),
            model = o.optString("model", d.model),
            assistantName = o.optString("assistantName", d.assistantName).ifBlank { d.assistantName },
            ownerName = o.optString("ownerName", d.ownerName),
            ownerRole = o.optString("ownerRole", d.ownerRole),
            city = o.optString("city", d.city),
            mode = o.optString("mode", d.mode),
            custom = o.optString("custom", d.custom),
            morningMinutes = o.optInt("morningMinutes", d.morningMinutes),
            eveningMinutes = o.optInt("eveningMinutes", d.eveningMinutes),
            morningOn = o.optBoolean("morningOn", d.morningOn),
            eveningOn = o.optBoolean("eveningOn", d.eveningOn),
            speakReplies = o.optBoolean("speakReplies", d.speakReplies),
            speakBriefings = o.optBoolean("speakBriefings", d.speakBriefings),
            briefingWeb = o.optBoolean("briefingWeb", d.briefingWeb),
            confirmRisky = o.optBoolean("confirmRisky", d.confirmRisky),
            voiceLang = o.optString("voiceLang", d.voiceLang),
            dailyVideo = o.optBoolean("dailyVideo", d.dailyVideo),
            morningCall = o.optBoolean("morningCall", d.morningCall),
            gemName = o.optString("gemName", d.gemName),
            channelNiche = o.optString("channelNiche", d.channelNiche),
            videoNotes = o.optString("videoNotes", d.videoNotes),
            elevenKey = o.optString("elevenKey", d.elevenKey),
            voiceId = o.optString("voiceId", d.voiceId).ifBlank { d.voiceId },
            uploadMinutes = o.optInt("uploadMinutes", d.uploadMinutes),
            youtubeLinked = o.optBoolean("youtubeLinked", d.youtubeLinked),
            ytClientId = o.optString("ytClientId", ""), ytClientSecret = o.optString("ytClientSecret", ""), ytRefresh = o.optString("ytRefresh", ""),
        )
    }

    fun updateSettings(change: (Settings) -> Settings) {
        val old = settings.value
        val s = change(old)
        settings.value = s
        val o = JSONObject()
            .put("apiKey", s.apiKey).put("provider", s.provider).put("keys", JSONObject(s.keys)).put("models", JSONObject(s.models)).put("model", s.model).put("assistantName", s.assistantName)
            .put("ownerName", s.ownerName).put("ownerRole", s.ownerRole).put("city", s.city)
            .put("mode", s.mode).put("custom", s.custom)
            .put("morningMinutes", s.morningMinutes).put("eveningMinutes", s.eveningMinutes)
            .put("morningOn", s.morningOn).put("eveningOn", s.eveningOn)
            .put("speakReplies", s.speakReplies).put("speakBriefings", s.speakBriefings)
            .put("briefingWeb", s.briefingWeb).put("confirmRisky", s.confirmRisky).put("voiceLang", s.voiceLang)
            .put("dailyVideo", s.dailyVideo).put("morningCall", s.morningCall).put("gemName", s.gemName)
            .put("channelNiche", s.channelNiche).put("videoNotes", s.videoNotes)
            .put("elevenKey", s.elevenKey).put("voiceId", s.voiceId).put("uploadMinutes", s.uploadMinutes).put("youtubeLinked", s.youtubeLinked)
            .put("ytClientId", s.ytClientId).put("ytClientSecret", s.ytClientSecret).put("ytRefresh", s.ytRefresh)
        prefs.edit().putString("settings", o.toString()).apply()
        if (old.morningMinutes != s.morningMinutes || old.eveningMinutes != s.eveningMinutes ||
            old.morningOn != s.morningOn || old.eveningOn != s.eveningOn
        ) onScheduleChanged?.invoke()
    }

    private fun readMap(o: JSONObject?): Map<String, String> {
        if (o == null) return emptyMap()
        val m = HashMap<String, String>()
        for (k in o.keys()) m[k] = o.optString(k)
        return m
    }

    // ---------- generic list persistence ----------
    private fun <T> readList(key: String, parse: (JSONObject) -> T): List<T> {
        val arr = runCatching { JSONArray(prefs.getString(key, "[]") ?: "[]") }.getOrElse { JSONArray() }
        val out = ArrayList<T>()
        for (i in 0 until arr.length()) {
            runCatching { out.add(parse(arr.getJSONObject(i))) }
        }
        return out
    }

    private fun writeList(key: String, arr: JSONArray) {
        prefs.edit().putString(key, arr.toString()).apply()
    }

    private fun saveFacts() = writeList("facts", JSONArray().apply {
        facts.value.forEach { put(JSONObject().put("id", it.id).put("fact", it.fact).put("category", it.category).put("at", it.at)) }
    })

    private fun saveRules() = writeList("rules", JSONArray().apply {
        rules.value.forEach { put(JSONObject().put("id", it.id).put("rule", it.rule).put("active", it.active).put("at", it.at)) }
    })

    private fun saveTasks() = writeList("tasks", JSONArray().apply {
        tasks.value.forEach { put(JSONObject().put("id", it.id).put("title", it.title).put("done", it.done).put("due", it.due).put("at", it.at).put("doneAt", it.doneAt)) }
    })

    private fun saveEvents() {
        writeList("events", JSONArray().apply {
            events.value.forEach { put(JSONObject().put("id", it.id).put("title", it.title).put("start", it.start).put("end", it.end).put("remindBefore", it.remindBefore)) }
        })
        onScheduleChanged?.invoke()
    }

    private fun saveReminders() {
        writeList("reminders", JSONArray().apply {
            reminders.value.forEach { put(JSONObject().put("id", it.id).put("text", it.text).put("at", it.at).put("fired", it.fired)) }
        })
        onScheduleChanged?.invoke()
    }

    private fun saveChat() = writeList("chat", JSONArray().apply {
        chat.value.takeLast(120).forEach { put(JSONObject().put("id", it.id).put("role", it.role).put("text", it.text).put("at", it.at)) }
    })

    // ---------- facts & rules ----------
    @Synchronized
    fun addFact(text: String, category: String = "general"): Boolean {
        val t = text.trim()
        if (t.isEmpty() || facts.value.any { it.fact.equals(t, ignoreCase = true) }) return false
        facts.value = facts.value + Fact(newId(), t, category.lowercase().take(20).ifBlank { "general" }, System.currentTimeMillis())
        saveFacts(); return true
    }

    @Synchronized
    fun removeFact(id: String) { facts.value = facts.value.filterNot { it.id == id }; saveFacts() }

    @Synchronized
    fun addRule(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return false
        val existing = rules.value.find { it.rule.equals(t, ignoreCase = true) }
        rules.value = if (existing != null) rules.value.map { if (it.id == existing.id) it.copy(active = true) else it }
        else rules.value + Rule(newId(), t, true, System.currentTimeMillis())
        saveRules(); return true
    }

    @Synchronized
    fun toggleRule(id: String) { rules.value = rules.value.map { if (it.id == id) it.copy(active = !it.active) else it }; saveRules() }

    @Synchronized
    fun removeRule(id: String) { rules.value = rules.value.filterNot { it.id == id }; saveRules() }

    @Synchronized
    fun forget(query: String): Int {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return 0
        val f0 = facts.value.size; val r0 = rules.value.size
        facts.value = facts.value.filterNot { it.fact.lowercase().contains(q) }
        rules.value = rules.value.filterNot { it.rule.lowercase().contains(q) }
        saveFacts(); saveRules()
        return (f0 - facts.value.size) + (r0 - rules.value.size)
    }

    // ---------- tasks ----------
    @Synchronized
    fun addTask(title: String, due: String = ""): Task {
        val t = Task(newId(), title.trim(), false, due.trim(), System.currentTimeMillis(), 0)
        tasks.value = tasks.value + t; saveTasks(); return t
    }

    @Synchronized
    fun setTaskDone(id: String, done: Boolean) {
        tasks.value = tasks.value.map { if (it.id == id) it.copy(done = done, doneAt = if (done) System.currentTimeMillis() else 0) else it }
        saveTasks()
    }

    @Synchronized
    fun removeTask(id: String) { tasks.value = tasks.value.filterNot { it.id == id }; saveTasks() }

    /** Removes tasks finished before today so the list stays short. Progress stats keep today's. */
    @Synchronized
    fun pruneOldDoneTasks() {
        val startOfToday = LocalDate.now().atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val keep = tasks.value.filterNot { it.done && it.doneAt in 1 until startOfToday }
        if (keep.size != tasks.value.size) { tasks.value = keep; saveTasks() }
    }

    // ---------- events ----------
    @Synchronized
    fun addEvent(title: String, start: Long, end: Long, remindBefore: Int): Event {
        val e = Event(newId(), title.trim(), start, if (end > start) end else start + 60 * 60 * 1000L, remindBefore.coerceIn(0, 24 * 60))
        events.value = (events.value + e).sortedBy { it.start }; saveEvents(); return e
    }

    @Synchronized
    fun removeEvent(id: String) { events.value = events.value.filterNot { it.id == id }; saveEvents() }

    @Synchronized
    fun pruneOldEvents() {
        val cutoff = System.currentTimeMillis() - 2L * 24 * 60 * 60 * 1000
        val keep = events.value.filter { it.end > cutoff }
        if (keep.size != events.value.size) { events.value = keep; saveEvents() }
    }

    // ---------- reminders ----------
    @Synchronized
    fun addReminder(text: String, at: Long): Reminder {
        val r = Reminder(newId(), text.trim(), at, false)
        reminders.value = (reminders.value + r).sortedBy { it.at }; saveReminders(); return r
    }

    @Synchronized
    fun markReminderFired(id: String) { reminders.value = reminders.value.map { if (it.id == id) it.copy(fired = true) else it }; saveReminders() }

    @Synchronized
    fun removeReminder(id: String) { reminders.value = reminders.value.filterNot { it.id == id }; saveReminders() }

    // ---------- daily video ----------
    /** Today's job, starting a fresh one if the stored job is from another day. */
    @Synchronized
    fun todayVideo(): VideoJob {
        val today = LocalDate.now().toString()
        val v = video.value
        return if (v != null && v.date == today) v else VideoJob(today).also { saveVideo(it) }
    }

    @Synchronized
    fun updateVideo(change: (VideoJob) -> VideoJob): VideoJob {
        val v = change(todayVideo())
        saveVideo(v)
        return v
    }

    private fun saveVideo(v: VideoJob) {
        video.value = v
        prefs.edit().putString(
            "video", JSONObject().put("date", v.date).put("topic", v.topic).put("title", v.title).put("description", v.description)
                .put("tags", v.tags).put("uri", v.uri).put("fileName", v.fileName).put("status", v.status)
                .put("approvedAt", v.approvedAt).put("revisions", v.revisions)
                .put("script", v.script).put("filePath", v.filePath).put("uploadAt", v.uploadAt).put("youtubeId", v.youtubeId)
                .put("notes", v.notes).put("error", v.error).toString()
        ).apply()
    }

    // ---------- chat ----------
    @Synchronized
    fun addChat(role: String, text: String): ChatMsg {
        val m = ChatMsg(newId(), role, text, System.currentTimeMillis())
        chat.value = (chat.value + m).takeLast(120); saveChat(); return m
    }

    @Synchronized
    fun clearChat() { chat.value = emptyList(); saveChat() }

    @Synchronized
    fun eraseMemory() {
        facts.value = emptyList(); rules.value = emptyList(); tasks.value = emptyList()
        events.value = emptyList(); reminders.value = emptyList()
        saveFacts(); saveRules(); saveTasks(); saveEvents(); saveReminders()
    }

    val chatFlow: StateFlow<List<ChatMsg>> get() = chat
}
