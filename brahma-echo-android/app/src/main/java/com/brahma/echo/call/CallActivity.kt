package com.brahma.echo.call

import android.Manifest
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.brahma.echo.brain.Agent
import com.brahma.echo.data.Store
import com.brahma.echo.data.brainReady
import com.brahma.echo.ui.BrahmaTheme
import com.brahma.echo.ui.C
import com.brahma.echo.ui.Orb
import com.brahma.echo.ui.OrbState
import com.brahma.echo.voice.Listener
import com.brahma.echo.voice.Speaker
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/** Shared state of the current call with Brahma (survives the call screen going to the background). */
object CallSession {
    val active = MutableStateFlow(false)
    /** Why Brahma is calling: "morning" (schedule + video) or "ready" (a finished video to approve). */
    @Volatile var purpose: String = "morning"
}

/**
 * The incoming-call / in-call screen. After the user answers, Brahma talks (schedule, today's video)
 * and the screen listens hands-free between turns until the user says bye or hangs up.
 */
class CallActivity : ComponentActivity() {
    private enum class Ui { RINGING, CONNECTED }

    private val ui = mutableStateOf(Ui.RINGING)
    private val note = mutableStateOf("")
    private val autoListen = mutableStateOf(true)
    private lateinit var listener: Listener
    private var awaitingUser = false
    private var quietTries = 0

    private val micPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (!ok) note.value = "Microphone is off, so I can't hear you. Allow it in Brahma's Setup."
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showOverLockScreen()
        listener = Listener(this)
        setContent { BrahmaTheme { CallScreen() } }
        handle(intent)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) { conversationLoop() }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handle(intent)
    }

    override fun onPause() {
        super.onPause()
        listener.stop()
    }

    override fun onDestroy() {
        listener.stop()
        super.onDestroy()
    }

    private fun showOverLockScreen() {
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun handle(i: Intent?) {
        when {
            CallSession.active.value -> ui.value = Ui.CONNECTED            // returning to a call in progress
            i?.getBooleanExtra(EXTRA_ANSWER, false) == true -> answer()      // "Answer" on the notification / call back
            CallRinger.isRinging -> ui.value = Ui.RINGING
            else -> answer()                                                 // opened with no ringing: start the call
        }
    }

    private fun answer() {
        CallRinger.answered(this)
        ui.value = Ui.CONNECTED
        if (CallSession.active.value) return
        CallSession.active.value = true
        quietTries = 0
        autoListen.value = true
        // Ask Android to unlock: Brahma needs the phone unlocked to drive Gemini and YouTube.
        val km = getSystemService(KeyguardManager::class.java)
        if (km.isKeyguardLocked) km.requestDismissKeyguard(this, null)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            micPermission.launch(Manifest.permission.RECORD_AUDIO)
        }
        if (!Store.settings.value.brainReady) {
            note.value = "Add your AI key (Gemini or Puter) in Brahma's Setup first."
            Speaker.speak("I can't think without an AI key. Please add one in Setup.")
            return
        }
        // Brahma rang about a problem mid-task: it speaks the reason itself once answered.
        if (Agent.busy) {
            // Brahma's agent rang (call_user); it explains the reason itself in its reply.
            ProblemCall.pendingReason = ""
            awaitingUser = true
            return
        }
        val problem = ProblemCall.pendingReason
        if (problem.isNotBlank()) {
            // A background job failed: say why without needing the AI (it might be the broken part).
            ProblemCall.pendingReason = ""
            val line = "Sorry to call. Something went wrong: $problem. Tell me what to do: try again, change something, or skip it for today."
            Store.addChat("brahma", line)
            Speaker.speak(line)
            awaitingUser = true
            return
        }
        Agent.submit(this, openingPrompt(), hidden = true)
        awaitingUser = true
    }

    private fun openingPrompt(): String {
        val s = Store.settings.value
        val v = Store.todayVideo()
        val problem = ProblemCall.pendingReason
        if (problem.isNotBlank()) {
            ProblemCall.pendingReason = ""
            return "[CALL STARTED] The user is calling back about a missed call. You had called them because something went wrong: $problem. Explain it in one or two short sentences and ask what to do: try again, change something, or skip it for today."
        }
        val purpose = CallSession.purpose
        CallSession.purpose = "morning"
        val pitch = "Pitch today's video in 2 short sentences: topic, then the title. Ask: approve, change something, or should I show you?"
        if (purpose == "ready" && v.status == "ready") return "[CALL STARTED] You called the user because today's video is ready. $pitch"
        val sb = StringBuilder("[CALL STARTED] The user just answered your call. Greet them by name in one short line, then tell them today's schedule in 2-4 short spoken sentences (events with times, open tasks, reminders).")
        if (s.dailyVideo) {
            val up = java.time.Instant.ofEpochMilli(v.uploadAt).atZone(java.time.ZoneId.systemDefault()).toLocalTime().withSecond(0).withNano(0)
            when (v.status) {
                "ready" -> sb.append(" Then: $pitch")
                "making" -> sb.append(" Then say today's video is still being made in the background and you'll call again when it's ready.")
                "failed" -> sb.append(" Then say today's video failed because: ${v.error}. Ask if you should try again (remake_video) or skip today.")
                "approved" -> sb.append(" Then say today's approved video uploads at $up.")
                "uploading" -> sb.append(" Then say today's video is uploading now.")
                "uploaded" -> sb.append(" Then remind them today's video is on YouTube as private; they tap the notification to make it Public.")
                "published" -> sb.append(" Then say today's video is already done.")
                else -> sb.append(" Then say you're starting today's video in the background now, call remake_video with empty notes, and say you'll call when it's ready.")
            }
        } else sb.append(" Then ask if there's anything they need.")
        return sb.toString()
    }

    /** Hands-free turn-taking: when Brahma has finished working and speaking, listen for the user's reply. */
    private suspend fun conversationLoop() {
        var idleFor = 0
        while (true) {
            delay(300)
            if (ui.value == Ui.RINGING && !CallRinger.isRinging) { finish(); return }
            val idle = ui.value == Ui.CONNECTED && CallSession.active.value && awaitingUser && autoListen.value &&
                !Agent.busy && !Speaker.speaking.value && !listener.listening.value
            idleFor = if (idle) idleFor + 300 else 0
            if (idleFor >= 900) {
                idleFor = 0
                startListening()
            }
        }
    }

    private fun startListening() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            autoListen.value = false
            note.value = "Microphone permission is off. Allow it in Brahma's Setup."
            return
        }
        awaitingUser = false
        note.value = ""
        listener.start(
            Store.settings.value.voiceLang,
            onResult = { text -> quietTries = 0; userSaid(text) },
            onError = { msg ->
                quietTries++
                if (quietTries >= 3) {
                    autoListen.value = false
                    note.value = "Tap the mic when you want to talk."
                } else {
                    note.value = msg
                }
                awaitingUser = true
            }
        )
    }

    private fun userSaid(text: String) {
        if (BYE.containsMatchIn(text) && text.trim().split(Regex("\\s+")).size <= 6) {
            Store.addChat("user", text)
            endCall(sayBye = true)
            return
        }
        Agent.submit(this, text)
        awaitingUser = true
    }

    private fun tapMic() {
        if (listener.listening.value) { listener.stopAndSubmit(); return }
        Speaker.stop()
        autoListen.value = true
        quietTries = 0
        if (Agent.busy) { note.value = "I'm still working. I'll speak when it's done."; awaitingUser = true; return }
        startListening()
    }

    private fun endCall(sayBye: Boolean) {
        listener.stop()
        CallSession.active.value = false
        awaitingUser = false
        if (sayBye) Speaker.speak("Okay. Have a great day.") else Speaker.stop()
        finish()
    }

    private fun decline() {
        CallRinger.declined(this)
        finish()
    }

    private fun watchVideo() {
        val uri = Store.todayVideo().uri
        if (uri.isBlank()) { note.value = "The video isn't ready yet."; return }
        Speaker.stop()
        listener.stop()
        try {
            startActivity(
                Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(uri), "video/*")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            )
            awaitingUser = true
        } catch (e: Exception) {
            note.value = "No video player could open it."
        }
    }

    @Composable
    private fun CallScreen() {
        val s by Store.settings.collectAsState()
        val chat by Store.chat.collectAsState()
        val phase by Agent.phase.collectAsState()
        val status by Agent.status.collectAsState()
        val speaking by Speaker.speaking.collectAsState()
        val listening by listener.listening.collectAsState()
        val partial by listener.partial.collectAsState()
        val level by listener.level.collectAsState()
        val video by Store.video.collectAsState()
        val connected = ui.value == Ui.CONNECTED
        val orb = when {
            !connected -> OrbState.IDLE
            listening -> OrbState.LISTENING
            speaking -> OrbState.SPEAKING
            phase == Agent.Phase.EXECUTING -> OrbState.EXECUTING
            phase == Agent.Phase.THINKING -> OrbState.THINKING
            else -> OrbState.IDLE
        }
        val lines = chat.filter { it.role == "brahma" || it.role == "user" || it.role == "error" }.takeLast(3)

        Column(
            Modifier.fillMaxSize().background(C.Void).systemBarsPadding().padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Spacer(Modifier.height(24.dp))
            Text(if (connected) "ON CALL" else "INCOMING CALL", color = C.GoldDim, fontFamily = C.Mono, fontSize = 12.sp, letterSpacing = 3.sp)
            Spacer(Modifier.height(6.dp))
            Text(s.assistantName, color = C.Ink, fontSize = 30.sp, fontWeight = FontWeight.SemiBold)
            Text(
                when {
                    !connected -> if (s.dailyVideo) "Schedule + today's video" else "Morning briefing"
                    listening -> "Listening…"
                    speaking -> "Speaking"
                    phase != Agent.Phase.IDLE -> status.ifBlank { "Working…" }
                    else -> "Connected"
                },
                color = C.InkDim, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis
            )
            Orb(orb, level, Modifier.size(240.dp).padding(vertical = 8.dp))

            if (connected) {
                Column(Modifier.fillMaxWidth().weight(1f), verticalArrangement = Arrangement.Bottom) {
                    lines.forEach { m ->
                        Text(
                            (if (m.role == "user") "You: " else "") + m.text,
                            color = when (m.role) { "user" -> C.InkDim; "error" -> C.Red; else -> C.Ink },
                            fontSize = 15.sp, maxLines = 4, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(vertical = 4.dp)
                        )
                    }
                    if (partial.isNotBlank()) Text("You: $partial…", color = C.Cyan, fontSize = 15.sp)
                    if (note.value.isNotBlank()) Text(note.value, color = C.Amber, fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp))
                }
                if (video?.date == java.time.LocalDate.now().toString() && video?.uri?.isNotBlank() == true) {
                    Spacer(Modifier.height(10.dp))
                    Pill("▶  Watch today's video", C.Panel2, C.Gold) { watchVideo() }
                }
                Spacer(Modifier.height(18.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(40.dp), verticalAlignment = Alignment.CenterVertically) {
                    RoundButton(if (listening) "■" else "🎙", if (listening) C.Cyan else C.Panel2, if (listening) C.Void else C.Gold, "Talk") { tapMic() }
                    RoundButton("✕", C.Red, Color.White, "End") { endCall(sayBye = false) }
                }
            } else {
                Spacer(Modifier.weight(1f))
                Row(horizontalArrangement = Arrangement.spacedBy(72.dp)) {
                    RoundButton("✕", C.Red, Color.White, "Decline") { decline() }
                    RoundButton("✆", C.Green, Color.White, "Answer") { answer() }
                }
            }
            Spacer(Modifier.height(28.dp))
        }
    }

    @Composable
    private fun RoundButton(glyph: String, bg: Color, fg: Color, label: String, onClick: () -> Unit) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.size(72.dp).clip(CircleShape).background(bg).clickable(onClick = onClick), contentAlignment = Alignment.Center) {
                Text(glyph, color = fg, fontSize = 28.sp, textAlign = TextAlign.Center)
            }
            Spacer(Modifier.height(6.dp))
            Text(label, color = C.InkDim, fontSize = 12.sp)
        }
    }

    @Composable
    private fun Pill(text: String, bg: Color, fg: Color, onClick: () -> Unit) {
        Box(
            Modifier.clip(CircleShape).background(bg).clickable(onClick = onClick).padding(horizontal = 22.dp, vertical = 12.dp).width(220.dp),
            contentAlignment = Alignment.Center
        ) { Text(text, color = fg, fontSize = 15.sp, fontWeight = FontWeight.Medium) }
    }

    companion object {
        const val EXTRA_ANSWER = "brahma_answer"
        private val BYE = Regex("\\b(bye|goodbye|good bye|hang up|end (the )?call|that'?s all|thank you bye|chalo bye|rakh(o|ta)?)\\b", RegexOption.IGNORE_CASE)

        /** Brings the call screen back to the front (used by Brahma after it finishes working in other apps). */
        fun bringToFront(context: Context): Intent =
            Intent(context, CallActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
    }
}
