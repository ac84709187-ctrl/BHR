package com.brahma.echo.brain

import android.content.Context
import com.brahma.echo.BrahmaApp
import com.brahma.echo.automation.BrahmaAccessibilityService
import com.brahma.echo.call.CallSession
import com.brahma.echo.call.ProblemCall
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
                if (reply.startsWith("I stopped after") && ProblemCall.videoInProgress()) ProblemCall.ring(app, "I got stuck making today's video and stopped")
            } catch (e: CancellationException) {
                Store.addChat("step", "Stopped.")
            } catch (e: GeminiException) {
                Store.addChat("error", e.message)
                if (Store.settings.value.speakReplies || CallSession.active.value) Speaker.speak(e.message)
                if (ProblemCall.videoInProgress()) ProblemCall.ring(app, "the AI stopped working while making today's video. ${e.message}")
            } catch (e: Exception) {
                Store.addChat("error", "Something went wrong: ${e.message ?: e.javaClass.simpleName}")
                if (ProblemCall.videoInProgress()) ProblemCall.ring(app, "an app error stopped today's video: ${e.message ?: e.javaClass.simpleName}")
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
        val gem = s.gemName.trim()
        return """

DAILY YOUTUBE VIDEO (the user wants one video made and posted every day, ONLY after they approve it)
Channel niche: ${s.channelNiche.ifBlank { "not set; pick a broad, evergreen, curiosity-driven topic" }}
Gemini Gem that makes the video: ${if (gem.isBlank()) "not set (use a normal Gemini chat)" else "\"$gem\""}
Extra notes for the video: ${s.videoNotes.ifBlank { "none" }}
Today's job: status=${v.status}; topic=${v.topic.ifBlank { "-" }}; title=${v.title.ifBlank { "-" }}; file=${v.fileName.ifBlank { "none yet" }}; revisions=${v.revisions}

Procedure:
1. TOPIC: if there's no topic yet, web_search what is trending right now for the niche and choose the single best topic (strong hook, curiosity, search demand, not covered to death). save_video_plan with a title (max 70 chars, hook first), a description (2-4 lines + 3-5 hashtags incl. #shorts) and 10-15 tags. Tell the user the topic in one line with say.
2. MAKE: open_app Gemini. ${if (gem.isBlank()) "Start a new chat." else "Open the Gem \"$gem\": open the side menu (top-left) and look under Gems, or 'Explore Gems'; scroll if needed. Use read_screen to find it."} Type one message asking it to make today's video about the topic${if (s.videoNotes.isNotBlank()) " (include the extra notes)" else ""} with submit=true. Then wait_for_screen with texts like "Download,Share,video" (max_seconds 300). If Gemini shows a limit, error or question, tell the user exactly what it said.
3. DOWNLOAD: open/tap the finished video and tap its Download button (or the ⋮ / more menu then Download), wait 5 s, then find_new_video. If no file appears after two tries, skip it: in step 6 use Gemini's Share button and pick YouTube instead.
4. REPORT: return_to_call, then reply: it's ready, give the title in one line, and ask "approve, revise, or should I show you?". If they say show me, call show_video.
5. REVISE: if they ask for changes, go back to Gemini (same chat), ask it to remake the video with their exact changes, then steps 3-4 again; update the plan with save_video_plan if the topic/title changed.
6. PUBLISH: only when the user's latest words clearly approve: approve_video (Brahma verifies their words), then share_to_youtube. On YouTube's screens tap Next as needed, put the title in the title/caption field and the description+hashtags in the description field if shown, keep it Public unless told otherwise, then tap Upload. Confirm it's uploading, mark_published, and tell the user it's live. The YouTube app has no tags field; the hashtags carry them.
IF ANYTHING GOES WRONG (Gemini error or limit, video won't generate or download, YouTube refuses, phone locked, anything you can't fix after 2 tries): call call_user with a short plain reason, then end your turn asking what to do. It rings the user's phone if they're not on the call.
Never publish without approval: YouTube's upload button is locked until approve_video succeeds. Keep videos original; don't copy other creators' work.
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
