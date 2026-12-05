package com.brahma.echo.brain

import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.os.BatteryManager
import android.provider.AlarmClock
import com.brahma.echo.automation.Apps
import com.brahma.echo.automation.BrahmaAccessibilityService
import com.brahma.echo.automation.BrahmaNotificationListener
import com.brahma.echo.automation.NotifLog
import com.brahma.echo.call.CallActivity
import com.brahma.echo.data.Store
import com.brahma.echo.video.VideoTools
import com.brahma.echo.voice.Speaker
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import com.brahma.echo.schedule.Briefing
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Opens for a few minutes after the user says "yes" to a risky action (send, pay, delete…). */
object ConfirmGate {
    @Volatile private var openUntil = 0L
    fun open() { openUntil = System.currentTimeMillis() + 3 * 60_000 }
    fun close() { openUntil = 0L }
    fun isOpen() = System.currentTimeMillis() < openUntil
}

/** Brahma's tools: declarations for Gemini plus the code that carries them out. */
object Tools {
    private val RISKY = Regex(
        "\\b(send|pay|payment|buy|purchase|place order|order now|checkout|check out|transfer|delete|remove|uninstall|post|publish|confirm|subscribe|book now|proceed|upload)\\b",
        RegexOption.IGNORE_CASE
    )

    // ------------------------------------------------------------------ declarations

    private fun obj(vararg props: Pair<String, JSONObject>, required: List<String> = emptyList()): JSONObject {
        val p = JSONObject()
        props.forEach { p.put(it.first, it.second) }
        val o = JSONObject().put("type", "OBJECT").put("properties", p)
        if (required.isNotEmpty()) o.put("required", JSONArray(required))
        return o
    }
    private fun str(desc: String) = JSONObject().put("type", "STRING").put("description", desc)
    private fun int(desc: String) = JSONObject().put("type", "INTEGER").put("description", desc)
    private fun num(desc: String) = JSONObject().put("type", "NUMBER").put("description", desc)
    private fun bool(desc: String) = JSONObject().put("type", "BOOLEAN").put("description", desc)
    private fun fn(name: String, desc: String, params: JSONObject? = null) =
        JSONObject().put("name", name).put("description", desc).also { if (params != null) it.put("parameters", params) }

    val declarations: JSONArray by lazy {
        JSONArray()
            // phone control
            .put(fn("open_app", "Open an installed app by name (e.g. YouTube, Gemini, WhatsApp, Instagram, Settings).", obj("name" to str("App name as the user said it"), required = listOf("name"))))
            .put(fn("read_screen", "Read what is currently on screen as numbered elements. Call after opening an app or after any action to see the result before the next step."))
            .put(fn("tap", "Tap a numbered element from the latest read_screen.", obj("element" to int("Element number from read_screen"), required = listOf("element"))))
            .put(fn("long_press", "Long-press a numbered element.", obj("element" to int("Element number"), required = listOf("element"))))
            .put(fn("type_text", "Type text into a field. Give element to choose the field, otherwise the focused field is used. submit=true presses enter/search.",
                obj("text" to str("Text to type"), "element" to int("Optional element number of the field"), "submit" to bool("Press enter after typing"), required = listOf("text"))))
            .put(fn("scroll", "Scroll the screen.", obj("direction" to str("down, up, left or right"), required = listOf("direction"))))
            .put(fn("press_button", "Press a system button.", obj("button" to str("back, home, recents, notifications or quick_settings"), required = listOf("button"))))
            .put(fn("wait", "Wait for something to load.", obj("seconds" to num("1 to 30"), required = listOf("seconds"))))
            .put(fn("wait_for_screen", "Wait (checking every few seconds) until any of these words appear on screen, e.g. when Gemini is generating a video. Returns as soon as one appears.",
                obj("texts" to str("Comma-separated words to look for, e.g. Download,Share,ready"), "max_seconds" to int("Up to 420, default 240"), required = listOf("texts"))))
            .put(fn("say", "Speak a short line aloud right now, while you keep working (progress updates on a call). Waits until it's spoken.", obj("text" to str("One short sentence"), required = listOf("text"))))
            .put(fn("look_at_screen", "Take a screenshot and have vision answer a question about it. Use when read_screen isn't enough (videos, images, games, unlabeled icons).",
                obj("question" to str("What to find or describe"), required = listOf("question"))))
            .put(fn("open_link", "Open a web link or app deep link.", obj("url" to str("https:// link"), required = listOf("url"))))
            .put(fn("youtube_search", "Open YouTube with search results for a query. To play, then read_screen and tap the first video.", obj("query" to str("What to search"), required = listOf("query"))))
            .put(fn("set_alarm", "Set an alarm in the phone's clock app.", obj("hour" to int("0-23"), "minute" to int("0-59"), "label" to str("Optional label"), required = listOf("hour", "minute"))))
            .put(fn("set_timer", "Start a countdown timer in the clock app.", obj("seconds" to int("Length in seconds"), "label" to str("Optional label"), required = listOf("seconds"))))
            .put(fn("flashlight", "Turn the flashlight on or off.", obj("on" to bool("true for on"), required = listOf("on"))))
            .put(fn("battery_status", "Battery level and charging state."))
            .put(fn("read_notifications", "Recent notifications Brahma has seen (messages, emails, app alerts).", obj("hours" to int("How many hours back, default 6"))))
            // knowledge
            .put(fn("web_search", "Search the live web (Google) for current info: news, weather, prices, scores, facts.", obj("question" to str("The question"), required = listOf("question"))))
            // schedule
            .put(fn("get_schedule", "The user's schedule, reminders and tasks for a day.", obj("day" to str("today, tomorrow, or YYYY-MM-DD"))))
            .put(fn("add_event", "Add an event to Brahma's schedule. Brahma alerts before it starts.",
                obj("title" to str("Event title"), "start" to str("Local start time YYYY-MM-DDTHH:MM"), "duration_minutes" to int("Default 60"), "remind_minutes_before" to int("Default 10"), required = listOf("title", "start"))))
            .put(fn("delete_event", "Delete a Brahma event by id.", obj("id" to str("Event id"), required = listOf("id"))))
            .put(fn("add_task", "Add a to-do task.", obj("title" to str("Task"), "due" to str("Optional due text, e.g. Friday"), required = listOf("title"))))
            .put(fn("complete_task", "Mark a task done by id or part of its title.", obj("task" to str("Task id or title"), required = listOf("task"))))
            .put(fn("set_reminder", "Set a reminder that rings and is spoken aloud, even with the screen off. Give minutes_from_now OR at.",
                obj("text" to str("What to remind"), "minutes_from_now" to num("Minutes from now"), "at" to str("Local time YYYY-MM-DDTHH:MM"), required = listOf("text"))))
            .put(fn("get_progress", "Today's progress: tasks done vs open."))
            // memory
            .put(fn("remember_fact", "Save a durable fact about the user (name, city, goals, people, preferences).", obj("fact" to str("The fact"), "category" to str("identity, location, project, preference, people or general"), required = listOf("fact"))))
            .put(fn("learn_rule", "Save a standing rule for how Brahma should behave (when the user corrects you or says always/never).", obj("rule" to str("The rule"), required = listOf("rule"))))
            // daily YouTube video
            .put(fn("save_video_plan", "Save today's video plan: topic, YouTube title, description (with hashtags) and tags.",
                obj("topic" to str("The topic"), "title" to str("Catchy title, max 70 characters"), "description" to str("2-4 lines plus 3-5 hashtags"), "tags" to str("10-15 comma-separated tags"), required = listOf("topic", "title"))))
            .put(fn("find_new_video", "Find the video file just downloaded (e.g. from Gemini) and save it as today's video.", obj("minutes" to int("Look back this many minutes, default 30"))))
            .put(fn("show_video", "Play today's video for the user."))
            .put(fn("return_to_call", "Bring the call screen back to the front after working in other apps (or notify the user that the video is ready if they hung up)."))
            .put(fn("approve_video", "Record the user's approval to publish today's video. Only call right after the user clearly said approve / post it. Brahma checks their words."))
            .put(fn("share_to_youtube", "After approval: open the YouTube app's upload flow with today's video file. Then fill in title/description on its screens and tap Upload."))
            .put(fn("call_user", "Ring the user's phone like a call when something goes wrong or you need them (they may not be watching). Speaks the reason when they answer.",
                obj("reason" to str("Short plain reason, e.g. Gemini says the daily video limit is reached"), required = listOf("reason"))))
            .put(fn("mark_published", "Mark today's video as published after YouTube confirms the upload."))
            .put(fn("forget", "Delete remembered facts and rules containing this text.", obj("text" to str("Text to match"), required = listOf("text"))))
    }

    /** Human-readable step label shown in the chat and notification. */
    fun label(name: String, args: JSONObject): String = when (name) {
        "open_app" -> "Opening ${args.optString("name")}"
        "read_screen" -> "Reading the screen"
        "tap" -> "Tapping [${args.optInt("element")}]"
        "long_press" -> "Long-pressing [${args.optInt("element")}]"
        "type_text" -> "Typing \"${args.optString("text").take(40)}\""
        "scroll" -> "Scrolling ${args.optString("direction")}"
        "press_button" -> "Pressing ${args.optString("button")}"
        "wait" -> "Waiting"
        "wait_for_screen" -> "Waiting for: ${args.optString("texts").take(40)}"
        "say" -> "Saying: ${args.optString("text").take(40)}"
        "save_video_plan" -> "Video plan: ${args.optString("title").take(40)}"
        "find_new_video" -> "Finding the downloaded video"
        "show_video" -> "Playing today's video"
        "return_to_call" -> "Back to the call"
        "approve_video" -> "Recording your approval"
        "share_to_youtube" -> "Opening YouTube upload"
        "mark_published" -> "Marking video published"
        "call_user" -> "Calling you: ${args.optString("reason").take(40)}"
        "look_at_screen" -> "Looking at the screen"
        "open_link" -> "Opening link"
        "youtube_search" -> "Searching YouTube for \"${args.optString("query").take(40)}\""
        "web_search" -> "Searching the web"
        "set_alarm" -> "Setting alarm"
        "set_timer" -> "Starting timer"
        "flashlight" -> "Flashlight ${if (args.optBoolean("on")) "on" else "off"}"
        "battery_status" -> "Checking battery"
        "read_notifications" -> "Reading notifications"
        "get_schedule" -> "Checking schedule"
        "add_event" -> "Adding event: ${args.optString("title").take(40)}"
        "delete_event" -> "Deleting event"
        "add_task" -> "Adding task: ${args.optString("title").take(40)}"
        "complete_task" -> "Completing task"
        "set_reminder" -> "Setting reminder"
        "get_progress" -> "Checking progress"
        "remember_fact" -> "Remembering: ${args.optString("fact").take(40)}"
        "learn_rule" -> "Learning rule: ${args.optString("rule").take(40)}"
        "forget" -> "Forgetting \"${args.optString("text").take(30)}\""
        else -> name
    }

    // ------------------------------------------------------------------ execution

    private fun ok(msg: String) = JSONObject().put("result", msg)
    private fun err(msg: String) = JSONObject().put("error", msg)

    private val PHONE_TOOLS = setOf("read_screen", "tap", "long_press", "type_text", "scroll", "press_button", "look_at_screen")

    suspend fun execute(context: Context, name: String, args: JSONObject): JSONObject {
        return try {
            if (name in PHONE_TOOLS) {
                val svc = BrahmaAccessibilityService.instance
                    ?: return err("Phone control is off. Tell the user to turn on 'Brahma Echo Autopilot' in Brahma's Setup screen (Accessibility).")
                if (BrahmaAccessibilityService.isLocked(context) && name != "press_button")
                    return err("The phone is locked. Ask the user to unlock it, then try again.")
                phoneTool(context, svc, name, args)
            } else otherTool(context, name, args)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            err("${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private suspend fun phoneTool(context: Context, svc: BrahmaAccessibilityService, name: String, a: JSONObject): JSONObject {
        return when (name) {
            "read_screen" -> ok(svc.readScreen())
            "tap" -> {
                val i = a.optInt("element", -1)
                val lbl = svc.labelOf(i)
                // Nothing gets published on YouTube unless the user approved today's video.
                if (lbl != null && svc.currentPackage() == VideoTools.YOUTUBE && VideoTools.PUBLISH_LABEL.containsMatchIn(lbl)) {
                    return if (VideoTools.isApproved()) { val r = svc.tap(i); svc.settle(); ok(r) }
                    else err("Blocked: \"$lbl\" would publish on YouTube, but the user hasn't approved today's video. Ask them: approve, revise, or show me?")
                }
                if (Store.settings.value.confirmRisky && lbl != null && RISKY.containsMatchIn(lbl) && !ConfirmGate.isOpen()) {
                    Agent.awaitingConfirm = true
                    JSONObject().put("needs_confirmation", "Tapping \"$lbl\" could send, pay, post or delete something. Stop and ask the user to confirm in one short question. Do not tap it until they say yes.")
                } else {
                    val r = svc.tap(i); svc.settle(); ok(r)
                }
            }
            "long_press" -> { val r = svc.longPress(a.optInt("element", -1)); svc.settle(); ok(r) }
            "type_text" -> {
                val el = if (a.has("element") && !a.isNull("element")) a.optInt("element") else null
                val r = svc.typeText(el, a.optString("text"), a.optBoolean("submit", false)); svc.settle(); ok(r)
            }
            "scroll" -> { val r = svc.scroll(a.optString("direction", "down")); svc.settle(1500); ok(r) }
            "press_button" -> { val r = svc.pressButton(a.optString("button")); svc.settle(); ok(r) }
            "look_at_screen" -> {
                val jpg = svc.screenshotJpeg() ?: return err("Screenshots need Android 11 or newer, or this screen blocks them. Use read_screen.")
                val s = Store.settings.value
                ok(Gemini.vision(s.apiKey, s.model, "This is the user's phone screen. " + a.optString("question", "Describe what's on screen."), jpg))
            }
            else -> err("unknown tool $name")
        }
    }

    private suspend fun otherTool(context: Context, name: String, a: JSONObject): JSONObject {
        return when (name) {
            "open_app" -> {
                val app = Apps.find(context, a.optString("name")) ?: return err("No installed app matches \"${a.optString("name")}\".")
                val intent = Apps.launchIntent(context, app.pkg) ?: return err("${app.label} can't be opened directly.")
                if (!startActivity(context, intent)) return err("Android blocked opening ${app.label}.")
                BrahmaAccessibilityService.instance?.settle(3000) ?: delay(1500)
                ok("Opened ${app.label}. Call read_screen to see it.")
            }
            "wait" -> { delay((a.optDouble("seconds", 2.0).coerceIn(0.5, 30.0) * 1000).toLong()); ok("Waited.") }
            "wait_for_screen" -> {
                val svc = BrahmaAccessibilityService.instance ?: return err("Phone control is off. Ask the user to turn on 'Brahma Echo Autopilot' in Setup.")
                val words = a.optString("texts").split(',').map { it.trim() }.filter { it.isNotEmpty() }
                if (words.isEmpty()) return err("Give texts to look for.")
                val until = System.currentTimeMillis() + a.optInt("max_seconds", 240).coerceIn(5, 420) * 1000L
                while (System.currentTimeMillis() < until) {
                    if (BrahmaAccessibilityService.isLocked(context)) return err("The phone got locked. Ask the user to unlock it.")
                    val screen = svc.readScreen()
                    val hit = words.firstOrNull { screen.contains(it, ignoreCase = true) }
                    if (hit != null) return ok("\"$hit\" is on screen now. Call read_screen for element numbers.")
                    delay(4000)
                }
                ok("None of [${words.joinToString()}] appeared yet. read_screen or look_at_screen to see what's happening.")
            }
            "say" -> {
                val done = CompletableDeferred<Unit>()
                Speaker.speak(a.optString("text")) { done.complete(Unit) }
                withTimeoutOrNull(45_000) { done.await() }
                ok("Said it.")
            }
            "save_video_plan" -> {
                val v = VideoTools.savePlan(a.optString("topic"), a.optString("title"), a.optString("description"), a.optString("tags"))
                ok("Saved plan for ${v.date}: \"${v.title}\".")
            }
            "find_new_video" -> {
                if (!VideoTools.canReadVideos(context)) return err("Brahma can't see videos on the phone. Ask the user to allow 'Photos and videos' (Allow all) in Brahma's Setup, or use Gemini's Share button to send it to YouTube instead.")
                VideoTools.findNewVideo(context, a.optInt("minutes", 30)).ifBlank { null }?.let { ok(it) }
                    ?: err("No new video saved in that time. Make sure the Download finished (check for a 'Downloaded' message), then try again.")
            }
            "show_video" -> {
                val v = Store.todayVideo()
                if (v.uri.isBlank()) return err("Today's video file isn't saved yet.")
                if (!startActivity(context, VideoTools.viewIntent(v.uri))) return err("No video player could open it.")
                ok("Playing it. The user can press Back to return.")
            }
            "return_to_call" -> {
                if (VideoTools.callIsOpen()) {
                    startActivity(context, CallActivity.bringToFront(context))
                    delay(1200)
                    ok("Call screen is back. Now give your spoken reply.")
                } else {
                    VideoTools.notifyReady(context)
                    ok("The user isn't on the call; I sent them a 'video ready' notification.")
                }
            }
            "approve_video" -> {
                VideoTools.approve(Agent.lastUserText)?.let { return err(it) }
                ok("Approved. Now share_to_youtube and complete the upload.")
            }
            "share_to_youtube" -> {
                val v = Store.todayVideo()
                if (!VideoTools.isApproved(v)) return err("Not approved yet. Ask the user to approve first.")
                if (v.uri.isBlank()) return err("No downloaded file. Open the video in the Gemini app and use its Share button, then choose YouTube.")
                if (!startActivity(context, VideoTools.shareToYouTubeIntent(v))) return err("The YouTube app isn't installed or refused the video.")
                BrahmaAccessibilityService.instance?.settle(4000) ?: delay(3000)
                ok("YouTube opened with the video. read_screen and continue: Next, fill title \"${v.title}\" and description, then Upload.")
            }
            "call_user" -> {
                when (com.brahma.echo.call.ProblemCall.ring(context, a.optString("reason"))) {
                    com.brahma.echo.call.CallRinger.Outcome.ANSWERED -> ok("The user is on the call and heard the reason. Now ask what they want: try again, change something, or skip it today.")
                    else -> ok("The user didn't answer; a missed-call notification is waiting. Stop here and give a one-line summary.")
                }
            }
            "mark_published" -> {
                Store.updateVideo { it.copy(status = "published") }
                ok("Marked as published.")
            }
            "open_link" -> {
                val url = a.optString("url")
                if (!url.startsWith("http://") && !url.startsWith("https://")) return err("Only http(s) links.")
                if (!startActivity(context, Intent(Intent.ACTION_VIEW, Uri.parse(url)))) return err("No app can open that link.")
                BrahmaAccessibilityService.instance?.settle(3000) ?: delay(1500)
                ok("Opened $url.")
            }
            "youtube_search" -> {
                val q = a.optString("query")
                val yt = Intent(Intent.ACTION_SEARCH).setPackage("com.google.android.youtube").putExtra("query", q)
                val opened = startActivity(context, yt) ||
                    startActivity(context, Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=" + Uri.encode(q))))
                if (!opened) return err("YouTube couldn't be opened.")
                BrahmaAccessibilityService.instance?.settle(3500) ?: delay(2000)
                ok("YouTube results for \"$q\" are open. read_screen to pick a video.")
            }
            "web_search" -> {
                val s = Store.settings.value
                ok(Gemini.searchAnswer(s.apiKey, s.model, a.optString("question") + "\nAnswer briefly with the key facts and figures. Today is " + LocalDate.now() + "."))
            }
            "set_alarm" -> {
                val i = Intent(AlarmClock.ACTION_SET_ALARM)
                    .putExtra(AlarmClock.EXTRA_HOUR, a.optInt("hour"))
                    .putExtra(AlarmClock.EXTRA_MINUTES, a.optInt("minute"))
                    .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                a.optString("label").takeIf { it.isNotBlank() }?.let { i.putExtra(AlarmClock.EXTRA_MESSAGE, it) }
                if (startActivity(context, i)) ok("Alarm set for %02d:%02d.".format(a.optInt("hour"), a.optInt("minute"))) else err("No clock app accepted the alarm.")
            }
            "set_timer" -> {
                val i = Intent(AlarmClock.ACTION_SET_TIMER)
                    .putExtra(AlarmClock.EXTRA_LENGTH, a.optInt("seconds").coerceIn(1, 86_399))
                    .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                a.optString("label").takeIf { it.isNotBlank() }?.let { i.putExtra(AlarmClock.EXTRA_MESSAGE, it) }
                if (startActivity(context, i)) ok("Timer started.") else err("No clock app accepted the timer.")
            }
            "flashlight" -> {
                val cm = context.getSystemService(CameraManager::class.java)
                val id = cm.cameraIdList.firstOrNull { cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true }
                    ?: return err("This phone has no flashlight.")
                cm.setTorchMode(id, a.optBoolean("on"))
                ok("Flashlight ${if (a.optBoolean("on")) "on" else "off"}.")
            }
            "battery_status" -> {
                val bm = context.getSystemService(BatteryManager::class.java)
                val pct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
                ok("Battery $pct%, ${if (bm.isCharging) "charging" else "not charging"}.")
            }
            "read_notifications" -> {
                if (!BrahmaNotificationListener.isEnabled(context)) return err("Notification access is off. Tell the user to enable it in Brahma's Setup screen.")
                val h = a.optInt("hours", 6).coerceIn(1, 48)
                val items = NotifLog.recent(context, System.currentTimeMillis() - h * 3_600_000L, 25)
                if (items.isEmpty()) ok("No notifications in the last $h hours.")
                else ok(items.joinToString("\n") { "${Briefing.timeOf(it.at)} ${it.app}: ${it.title} — ${it.text}" })
            }
            "get_schedule" -> {
                val d = parseDay(a.optString("day", "today"))
                ok(Briefing.dayData(context, d) + "\n" + Briefing.progressData())
            }
            "add_event" -> {
                val start = parseLocal(a.optString("start")) ?: return err("start must look like 2026-12-05T18:30")
                val dur = a.optInt("duration_minutes", 60).coerceIn(5, 24 * 60)
                val e = Store.addEvent(a.optString("title"), start, start + dur * 60_000L, a.optInt("remind_minutes_before", 10))
                ok("Added \"${e.title}\" on ${dateOf(e.start)} at ${Briefing.timeOf(e.start)} (id ${e.id}). I'll alert ${e.remindBefore} min before.")
            }
            "delete_event" -> {
                val id = a.optString("id")
                if (Store.events.value.none { it.id == id }) return err("No event with id $id.")
                Store.removeEvent(id); ok("Deleted.")
            }
            "add_task" -> { val t = Store.addTask(a.optString("title"), a.optString("due")); ok("Task added (id ${t.id}).") }
            "complete_task" -> {
                val q = a.optString("task").trim()
                val t = Store.tasks.value.find { it.id == q } ?: Store.tasks.value.filter { !it.done }.find { it.title.contains(q, true) }
                    ?: return err("No open task matches \"$q\".")
                Store.setTaskDone(t.id, true); ok("Marked done: ${t.title}.")
            }
            "set_reminder" -> {
                val at = when {
                    a.has("minutes_from_now") && !a.isNull("minutes_from_now") -> System.currentTimeMillis() + (a.optDouble("minutes_from_now") * 60_000).toLong()
                    a.optString("at").isNotBlank() -> parseLocal(a.optString("at")) ?: return err("at must look like 2026-12-05T18:30")
                    else -> return err("Give minutes_from_now or at.")
                }
                if (at < System.currentTimeMillis() - 60_000) return err("That time has already passed.")
                val r = Store.addReminder(a.optString("text"), at)
                ok("Reminder set for ${Briefing.timeOf(r.at)}${if (dateOf(r.at) != LocalDate.now()) " on " + dateOf(r.at) else ""}.")
            }
            "get_progress" -> ok(Briefing.progressData())
            "remember_fact" -> ok(if (Store.addFact(a.optString("fact"), a.optString("category", "general"))) "Saved." else "Already known.")
            "learn_rule" -> ok(if (Store.addRule(a.optString("rule"))) "Rule learned." else "Rule was empty.")
            "forget" -> ok("Forgot ${Store.forget(a.optString("text"))} item(s).")
            else -> err("Unknown tool $name")
        }
    }

    private fun startActivity(context: Context, intent: Intent): Boolean {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        BrahmaAccessibilityService.instance?.let { if (it.launch(intent)) return true }
        return try { context.startActivity(intent); true } catch (e: Exception) { false }
    }

    private fun dateOf(ms: Long): LocalDate = java.time.Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).toLocalDate()

    private fun parseDay(s: String): LocalDate = when (s.trim().lowercase()) {
        "", "today" -> LocalDate.now()
        "tomorrow" -> LocalDate.now().plusDays(1)
        "yesterday" -> LocalDate.now().minusDays(1)
        else -> runCatching { LocalDate.parse(s.trim().take(10)) }.getOrDefault(LocalDate.now())
    }

    private fun parseLocal(s: String): Long? {
        val t = s.trim().replace(' ', 'T').removeSuffix("Z")
        val patterns = listOf("yyyy-MM-dd'T'HH:mm", "yyyy-MM-dd'T'HH:mm:ss")
        for (p in patterns) {
            val dt = runCatching { LocalDateTime.parse(t.take(p.replace("'", "").length), DateTimeFormatter.ofPattern(p)) }.getOrNull()
            if (dt != null) return dt.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        }
        return null
    }
}
