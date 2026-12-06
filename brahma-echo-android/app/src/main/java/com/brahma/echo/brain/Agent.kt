package com.brahma.echo.brain

import android.content.Context
import com.brahma.echo.BrahmaApp
import com.brahma.echo.automation.BrahmaAccessibilityService
import com.brahma.echo.call.CallSession
import com.brahma.echo.data.Store
import com.brahma.echo.schedule.Briefing
import com.brahma.echo.voice.Speaker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Brahma's mind: runs the Gemini tool-calling loop for each thing the user asks. */
object Agent {
    enum class Phase { IDLE, LISTENING, THINKING, EXECUTING }

    val phase = MutableStateFlow(Phase.IDLE)
    val status = MutableStateFlow("")

    @Volatile var awaitingConfirm = false
    /** The user's own latest words (not Brahma's hidden prompts); used to verify approvals. */
    @Volatile var lastUserText = ""
    private var job: Job? = null
    private const val MAX_STEPS = 60
    private val AFFIRM = Regex("\\b(yes|yeah|yep|haan|ha|han|ok|okay|sure|confirm|confirmed|do it|go ahead|kar do|karo|send it|pay it|proceed)\\b", RegexOption.IGNORE_CASE)

    val busy: Boolean get() = job?.isActive == true

    /** [hidden] = an instruction from Brahma itself (e.g. "the call started"), not shown as the user's message. */
    fun submit(context: Context, text: String, hidden: Boolean = false) {
        val t = text.trim()
        if (t.isEmpty()) return
        val app = context.applicationContext
        job?.cancel()
        Speaker.stop()
        // A previous step asked for confirmation; a "yes" unlocks risky taps for a few minutes.
        lastUserText = if (hidden) "" else t
        if (hidden) awaitingConfirm = false
        if (awaitingConfirm) {
            if (AFFIRM.containsMatchIn(t)) ConfirmGate.open() else ConfirmGate.close()
            awaitingConfirm = false
        }
        val history = Store.chat.value.filter { it.role == "user" || it.role == "brahma" }.takeLast(8)
        if (!hidden) Store.addChat("user", t)
        AgentService.start(app)
        val newJob = BrahmaApp.scope.launch(start = CoroutineStart.LAZY) {
            try {
                val reply = run(app, t, history.map { it.role to it.text })
                Store.addChat("brahma", reply)
                if (Store.settings.value.speakReplies || CallSession.active.value) Speaker.speak(reply)
            } catch (e: CancellationException) {
                Store.addChat("step", "Stopped.")
            } catch (e: GeminiException) {
                Store.addChat("error", e.message)
                if (Store.settings.value.speakReplies || CallSession.active.value) Speaker.speak(e.message)
            } catch (e: Exception) {
                Store.addChat("error", "Something went wrong: ${e.message ?: e.javaClass.simpleName}")
            } finally {
                // Only the newest run resets state; an older, cancelled run must not stop the new one's service.
                if (job === coroutineContext[Job]) {
                    phase.value = Phase.IDLE
                    status.value = ""
                    AgentService.stop(app)
                }
            }
        }
        job = newJob
        newJob.start()
    }

    fun stop() {
        job?.cancel()
        Speaker.stop()
    }

    private suspend fun run(context: Context, userText: String, history: List<Pair<String, String>>): String {
        val s = Store.settings.value
        val contents = ArrayList<JSONObject>()
        // Previous turns as plain text, merging same-role neighbours (Gemini prefers alternating roles).
        for ((role, text) in history) {
            val r = if (role == "user") "user" else "model"
            val last = contents.lastOrNull()
            if (last != null && last.getString("role") == r) {
                val p = last.getJSONArray("parts").getJSONObject(0)
                p.put("text", p.getString("text") + "\n" + text)
            } else contents.add(if (r == "user") Gemini.userContent(text) else Gemini.modelContent(text))
        }
        if (contents.firstOrNull()?.getString("role") == "model") contents.removeAt(0)
        val lastUser = contents.lastOrNull()
        if (lastUser != null && lastUser.getString("role") == "user") {
            val p = lastUser.getJSONArray("parts").getJSONObject(0)
            p.put("text", p.getString("text") + "\n" + userText)
        } else contents.add(Gemini.userContent(userText))

        val screenResponses = ArrayList<JSONObject>()
        val toolTurns = ArrayList<JSONArray>()
        repeat(MAX_STEPS) {
            phase.value = Phase.THINKING
            status.value = "Thinking…"
            AgentService.update(context, "Thinking…")
            val body = JSONObject()
                .put("systemInstruction", JSONObject().put("parts", JSONArray().put(Gemini.textPart(systemPrompt(context)))))
                .put("contents", JSONArray(contents))
                .put("tools", JSONArray().put(JSONObject().put("functionDeclarations", Tools.declarations)))
                .put("generationConfig", JSONObject().put("temperature", 0.4))
            val content = Gemini.firstContent(Gemini.generate(s.apiKey, s.model, body))
            contents.add(content)

            val parts = content.getJSONArray("parts")
            val calls = ArrayList<JSONObject>()
            for (i in 0 until parts.length()) parts.getJSONObject(i).optJSONObject("functionCall")?.let { calls.add(it) }
            if (calls.isEmpty()) {
                return Gemini.textOf(content).ifBlank { "Done." }
            }

            val responses = JSONArray()
            for (call in calls) {
                val name = call.getString("name")
                val args = call.optJSONObject("args") ?: JSONObject()
                val label = Tools.label(name, args)
                phase.value = Phase.EXECUTING
                status.value = label
                AgentService.update(context, label)
                if (name != "read_screen") Store.addChat("step", label)
                val result = Tools.execute(context, name, args)
                if (name == "read_screen") {
                    // Older screen dumps are stale; drop them to keep requests small.
                    screenResponses.forEach { it.put("result", "(older screen omitted)") }
                    screenResponses.add(result)
                }
                responses.put(JSONObject().put("functionResponse", JSONObject().put("name", name).put("response", result)))
            }
            contents.add(JSONObject().put("role", "user").put("parts", responses))
            // Keep requests small (fewer tokens = free limits last longer): shorten tool results older than 6 turns.
            toolTurns.add(responses)
            if (toolTurns.size > 6) shrink(toolTurns[toolTurns.size - 7])
        }
        return "I stopped after $MAX_STEPS steps without finishing. Tell me how you'd like me to continue."
    }

    private fun shrink(responses: JSONArray) {
        for (i in 0 until responses.length()) {
            val fr = responses.optJSONObject(i)?.optJSONObject("functionResponse") ?: continue
            val txt = fr.optJSONObject("response")?.toString().orEmpty()
            if (txt.length > 240) fr.put("response", JSONObject().put("result", txt.take(200) + "…(older, shortened)"))
        }
    }

    private fun videoSection(): String {
        val s = Store.settings.value
        val v = Store.todayVideo()
        val upload = java.time.LocalTime.of(s.uploadMinutes / 60, s.uploadMinutes % 60)
        return """

DAILY YOUTUBE SHORT: fully automatic, in the BACKGROUND. Never open apps or touch the screen for it; the user is busy (e.g. watching Netflix).
Brahma's background studio writes the script (AI), records the ElevenLabs voice, makes AI pictures with captions and renders the MP4. After approval it uploads to YouTube at $upload as Private, then the user taps a notification to make it Public.
Today's job: status=${v.status}; topic=${v.topic.ifBlank { "-" }}; title=${v.title.ifBlank { "-" }}; error=${v.error.ifBlank { "-" }}; revisions=${v.revisions}
- Pitch a ready video in 2 short sentences (topic, title) and ask: approve, change something, or show you?
- Approve: only when the user's own latest words clearly approve → approve_video (upload_now=true only if they asked for now). Then tell them the upload time.
- Changes: remake_video with their exact requested changes, then tell them you'll call when it's ready (6-10 minutes). Never claim it's done before it is.
- "Show me": show_video. Status questions: video_status.
- Failed: explain the error simply and offer remake_video or skipping today. If something fails that you can't fix, call_user with a short reason.
- Never upload without approval.
"""
    }

    private fun systemPrompt(context: Context): String {
        val s = Store.settings.value
        val now = LocalDateTime.now()
        val mode = when (s.mode) {
            "casual" -> "warm, relaxed and friendly, like a smart friend"
            "technical" -> "precise and technical, with specifics and correct terms"
            "minimal" -> "extremely brief"
            "proactive" -> "proactive: after answering, suggest one useful next step"
            else -> "calm, confident and professional, like JARVIS"
        }
        val sb = StringBuilder()
        sb.append("You are ${s.assistantName}, a JARVIS-style personal AI assistant living on ${s.ownerName.ifBlank { "the user" }}'s Android phone")
        if (s.ownerRole.isNotBlank()) sb.append(" (they are: ${s.ownerRole})")
        sb.append(". You can control the phone with tools, manage their schedule, tasks and reminders, search the web and remember things.\n")
        sb.append("Personality: $mode.\n")
        if (s.city.isNotBlank()) sb.append("User's city: ${s.city}.\n")
        if (s.custom.isNotBlank()) sb.append("User's custom instructions: ${s.custom}\n")
        val rules = Store.rules.value.filter { it.active }
        if (rules.isNotEmpty()) sb.append("\nLEARNED RULES (always follow):\n").append(rules.joinToString("\n") { "- ${it.rule}" }).append('\n')
        val facts = Store.facts.value.takeLast(50)
        if (facts.isNotEmpty()) sb.append("\nWHAT YOU KNOW ABOUT THE USER:\n").append(facts.joinToString("\n") { "- [${it.category}] ${it.fact}" }).append('\n')
        sb.append("\nTODAY\n").append(Briefing.dayData(context, LocalDate.now())).append(Briefing.progressData())
        sb.append("\nNow: ").append(now.format(DateTimeFormatter.ofPattern("EEEE d MMMM yyyy, h:mm a", Locale.ENGLISH)))
            .append(" (local ISO ").append(now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm"))).append(").\n")
        if (CallSession.active.value) sb.append("\nYOU ARE ON A LIVE VOICE CALL with the user right now. Keep each spoken reply to 1-3 short sentences and end with a clear question when you need their answer. While working in other apps, use the say tool for a short progress line at most once per stage, and call return_to_call before your final reply.\n")
        if (s.dailyVideo) sb.append(videoSection())
        sb.append("Phone control: ").append(if (BrahmaAccessibilityService.instance != null) "ON" else "OFF (ask the user to enable it in Setup if a task needs it)").append(".\n")
        sb.append(
            """

HOW TO OPERATE APPS
1. Prefer direct tools: youtube_search for YouTube, open_link for websites, set_alarm/set_timer, add_event, set_reminder.
2. Otherwise: open_app, then read_screen, then act (tap / type_text / scroll), then read_screen again to check the result. Repeat until done.
3. Element numbers change after every action; only use numbers from the latest read_screen.
4. If something doesn't appear, wait 1–2 s and read again, try scrolling, or use look_at_screen.
5. To ask the Gemini app or another chatbot something: open it, type the question with submit=true, wait, then read_screen and report the answer.
6. Never type passwords, PINs, OTPs or card numbers; never change security settings. Ask the user to do those.
7. If a tool returns needs_confirmation, stop and ask the user one short yes/no question.
8. Never claim you did something unless the tool result confirms it. If a tool fails twice, explain what blocked you.

STYLE
Your final reply is spoken aloud: 1–3 short sentences unless the user asks for detail. No markdown, no emojis. Mirror Hinglish if the user speaks Hinglish. Save durable facts with remember_fact and corrections with learn_rule without being asked.
""".trimIndent()
        )
        return sb.toString()
    }
}
