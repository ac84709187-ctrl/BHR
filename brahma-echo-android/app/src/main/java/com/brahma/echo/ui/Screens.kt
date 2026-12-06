package com.brahma.echo.ui

import android.Manifest
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.app.role.RoleManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.brahma.echo.automation.BrahmaAccessibilityService
import com.brahma.echo.automation.BrahmaNotificationListener
import com.brahma.echo.brain.Agent
import com.brahma.echo.data.Store
import com.brahma.echo.data.brainReady
import com.brahma.echo.data.keyFor
import com.brahma.echo.data.modelFor
import com.brahma.echo.brain.Compat
import com.brahma.echo.schedule.Briefing
import com.brahma.echo.schedule.DeviceCalendar
import com.brahma.echo.schedule.Scheduler
import com.brahma.echo.voice.Speaker
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private enum class Tab(val label: String) { ECHO("Echo"), PLAN("Plan"), MEMORY("Memory"), SETUP("Setup") }

@Composable
fun BrahmaScreen(activity: MainActivity) {
    var tab by remember { mutableStateOf(Tab.ECHO) }
    val settings by Store.settings.collectAsState()
    val phase by Agent.phase.collectAsState()
    val speaking by Speaker.speaking.collectAsState()
    val listening by activity.listener.listening.collectAsState()
    val level by activity.listener.level.collectAsState()
    val tick = activity.resumeTick.intValue

    val orbState = when {
        listening -> OrbState.LISTENING
        phase == Agent.Phase.EXECUTING -> OrbState.EXECUTING
        phase == Agent.Phase.THINKING -> OrbState.THINKING
        speaking -> OrbState.SPEAKING
        !settings.brainReady -> OrbState.OFFLINE
        else -> OrbState.IDLE
    }
    val orbHeight by animateDpAsState(if (tab == Tab.ECHO) 230.dp else 84.dp, label = "orbH")

    Column(
        Modifier.fillMaxSize().background(C.Void).statusBarsPadding().navigationBarsPadding().imePadding()
    ) {
        // Header
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(settings.assistantName.uppercase(), color = C.GoldHot, fontWeight = FontWeight.Bold, fontSize = 15.sp, letterSpacing = 3.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("MOBILE AGENT", color = C.InkFaint, fontFamily = C.Mono, fontSize = 10.sp, letterSpacing = 1.sp)
            }
            Row(
                Modifier.border(1.dp, orbState.color.copy(alpha = 0.45f), RoundedCornerShape(50)).background(orbState.color.copy(alpha = 0.08f), RoundedCornerShape(50))
                    .padding(horizontal = 10.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(Modifier.size(7.dp).background(orbState.color, CircleShape))
                Spacer(Modifier.width(7.dp))
                Text(orbState.label.uppercase(), color = orbState.color, fontFamily = C.Mono, fontSize = 11.sp, letterSpacing = 1.sp)
            }
        }

        Box(Modifier.fillMaxWidth().height(orbHeight).clickable(enabled = speaking) { Speaker.stop() }) {
            Orb(orbState, level, Modifier.fillMaxSize())
        }

        Box(Modifier.weight(1f).fillMaxWidth()) {
            when (tab) {
                Tab.ECHO -> EchoTab(activity, onSetup = { tab = Tab.SETUP })
                Tab.PLAN -> PlanTab(activity)
                Tab.MEMORY -> MemoryTab()
                Tab.SETUP -> SetupTab(activity, tick)
            }
        }

        if (tab == Tab.ECHO) Composer(activity, listening)

        // Tab bar
        Row(Modifier.fillMaxWidth().background(C.Void).border(width = 1.dp, color = C.Line, shape = RoundedCornerShape(0.dp))) {
            Tab.entries.forEach { t ->
                val sel = t == tab
                Column(
                    Modifier.weight(1f).clickable { tab = t }.padding(vertical = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Icon(
                        when (t) { Tab.ECHO -> Icons.Filled.Home; Tab.PLAN -> Icons.Filled.DateRange; Tab.MEMORY -> Icons.Filled.Person; Tab.SETUP -> Icons.Filled.Settings },
                        contentDescription = t.label, tint = if (sel) C.Gold else C.InkFaint, modifier = Modifier.size(21.dp)
                    )
                    Text(t.label.uppercase(), color = if (sel) C.Gold else C.InkFaint, fontSize = 10.sp, letterSpacing = 1.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

// ============================================================ ECHO

@Composable
private fun EchoTab(activity: MainActivity, onSetup: () -> Unit) {
    val chat by Store.chat.collectAsState()
    val settings by Store.settings.collectAsState()
    val partial by activity.listener.partial.collectAsState()
    val status by Agent.status.collectAsState()
    val state = rememberLazyListState()
    val needsSetup = !settings.brainReady || !BrahmaAccessibilityService.isEnabled(activity)

    LaunchedEffect(chat.size, partial, status) {
        val count = state.layoutInfo.totalItemsCount
        if (count > 0) state.animateScrollToItem(count - 1)
    }

    LazyColumn(state = state, modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (needsSetup) item {
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(C.Panel2).border(1.dp, C.GoldDim, RoundedCornerShape(14.dp))
                    .clickable { onSetup() }.padding(14.dp)
            ) {
                Text("Finish setup", color = C.GoldHot, fontWeight = FontWeight.SemiBold)
                Text(
                    if (!settings.brainReady) "Add your AI key (Gemini or Puter) and turn on phone control so I can work."
                    else "Turn on phone control so I can operate apps for you.",
                    color = C.InkDim, fontSize = 13.sp
                )
            }
        }
        item {
            Bubble("brahma", greeting(settings.ownerName, settings.assistantName), settings.assistantName, settings.ownerName)
        }
        if (chat.isEmpty()) item {
            Suggestions { activity.send(it) }
        }
        items(chat, key = { it.id }) { m -> Bubble(m.role, m.text, settings.assistantName, settings.ownerName) }
        if (status.isNotBlank()) item {
            Text("▸ $status", color = C.Amber, fontFamily = C.Mono, fontSize = 12.sp)
        }
        if (partial.isNotBlank()) item {
            Text(partial, color = C.Cyan, fontFamily = C.Mono, fontSize = 13.sp)
        }
        item { Spacer(Modifier.height(4.dp)) }
    }
}

private fun greeting(owner: String, name: String): String {
    val h = LocalDateTime.now().hour
    val part = when { h < 5 -> "Working late"; h < 12 -> "Good morning"; h < 17 -> "Good afternoon"; else -> "Good evening" }
    return "$part${if (owner.isNotBlank()) ", $owner" else ""}. $name online. Tap the mic or long-press home and tell me what to do: open apps, search YouTube, ask Gemini, plan your day or set reminders."
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Suggestions(onPick: (String) -> Unit) {
    val items = listOf(
        "Brief me on today",
        "Play lofi music on YouTube",
        "Ask Gemini for 5 video ideas about AI",
        "Remind me in 30 minutes to drink water",
        "What did I miss in my notifications?",
        "Add study session tomorrow at 6 pm",
    )
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items.forEach { s ->
            Text(
                s, color = C.Ink, fontSize = 13.sp,
                modifier = Modifier.clip(RoundedCornerShape(50)).background(C.Panel).border(1.dp, C.Line, RoundedCornerShape(50))
                    .clickable { onPick(s) }.padding(horizontal = 12.dp, vertical = 8.dp)
            )
        }
    }
}

@Composable
private fun Bubble(role: String, text: String, assistant: String, owner: String) {
    when (role) {
        "user" -> Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            Column(horizontalAlignment = Alignment.End) {
                Text((owner.ifBlank { "You" }).uppercase(), color = C.InkFaint, fontFamily = C.Mono, fontSize = 10.sp, letterSpacing = 1.sp)
                Text(
                    text, color = C.Ink, fontSize = 15.sp,
                    modifier = Modifier.widthIn(max = 300.dp).clip(RoundedCornerShape(14.dp, 14.dp, 4.dp, 14.dp))
                        .background(C.Panel2).border(1.dp, C.Line, RoundedCornerShape(14.dp, 14.dp, 4.dp, 14.dp)).padding(12.dp)
                )
            }
        }
        "step" -> Text("◆ $text", color = C.Violet, fontFamily = C.Mono, fontSize = 11.5.sp, modifier = Modifier.padding(start = 14.dp))
        "error" -> Row {
            Box(Modifier.width(2.dp).height(40.dp).background(C.Red))
            Text(text, color = Color(0xFFFFC2BD), fontSize = 14.sp, modifier = Modifier.padding(start = 12.dp))
        }
        else -> Column {
            Text(assistant.uppercase(), color = C.GoldDim, fontFamily = C.Mono, fontSize = 10.sp, letterSpacing = 1.sp, modifier = Modifier.padding(start = 14.dp))
            Row {
                Box(Modifier.width(2.dp).height(18.dp).background(C.GoldDim))
                Text(text, color = C.Ink, fontSize = 15.sp, lineHeight = 21.sp, modifier = Modifier.padding(start = 12.dp))
            }
        }
    }
}

@Composable
private fun Composer(activity: MainActivity, listening: Boolean) {
    var text by remember { mutableStateOf("") }
    val phase by Agent.phase.collectAsState()
    val busy = phase != Agent.Phase.IDLE
    fun submit() { val t = text.trim(); if (t.isNotEmpty()) { activity.send(t); text = "" } }
    Row(
        Modifier.fillMaxWidth().border(1.dp, C.Line, RoundedCornerShape(0.dp)).padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier.weight(1f).clip(RoundedCornerShape(24.dp)).background(C.Panel).border(1.dp, C.Line, RoundedCornerShape(24.dp))
                .padding(horizontal = 16.dp, vertical = 13.dp)
        ) {
            if (text.isEmpty()) Text(if (listening) "Listening…" else "Tell Brahma what to do…", color = C.InkFaint, fontSize = 15.sp)
            BasicTextField(
                value = text, onValueChange = { text = it },
                textStyle = TextStyle(color = C.Ink, fontSize = 15.sp),
                cursorBrush = SolidColor(C.Gold),
                maxLines = 4,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { submit() }),
                modifier = Modifier.fillMaxWidth()
            )
        }
        Spacer(Modifier.width(8.dp))
        if (busy) {
            RoundButton(C.Panel, C.Red, "Stop") { Agent.stop() }
        } else if (text.isNotBlank()) {
            Box(Modifier.size(46.dp).clip(CircleShape).background(C.Panel).border(1.dp, C.Line, CircleShape).clickable { submit() }, contentAlignment = Alignment.Center) {
                Icon(Icons.Filled.Send, contentDescription = "Send", tint = C.Gold, modifier = Modifier.size(20.dp))
            }
        }
        Spacer(Modifier.width(8.dp))
        MicButton(listening) { activity.toggleListening() }
    }
}

@Composable
private fun RoundButton(bg: Color, fg: Color, label: String, onClick: () -> Unit) {
    Box(Modifier.size(46.dp).clip(CircleShape).background(bg).border(1.dp, fg.copy(alpha = 0.5f), CircleShape).clickable { onClick() }, contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(14.dp)) { drawRoundRect(fg, cornerRadius = CornerRadius(3f, 3f)) }
    }
}

@Composable
private fun MicButton(on: Boolean, onClick: () -> Unit) {
    val c = if (on) C.Cyan else C.Gold
    Box(
        Modifier.size(56.dp).clip(CircleShape).background(c).clickable { onClick() },
        contentAlignment = Alignment.Center
    ) {
        Canvas(Modifier.size(26.dp)) {
            val w = size.width; val h = size.height
            val stroke = Stroke(width = w * 0.09f)
            drawRoundRect(C.Void, topLeft = Offset(w * 0.34f, h * 0.06f), size = Size(w * 0.32f, h * 0.52f), cornerRadius = CornerRadius(w * 0.16f, w * 0.16f))
            drawArc(C.Void, 0f, 180f, false, topLeft = Offset(w * 0.18f, h * 0.18f), size = Size(w * 0.64f, h * 0.56f), style = stroke)
            drawLine(C.Void, Offset(w / 2, h * 0.74f), Offset(w / 2, h * 0.94f), strokeWidth = w * 0.09f)
        }
    }
}

// ============================================================ PLAN

private val DAY_FMT = DateTimeFormatter.ofPattern("EEE d MMM", Locale.ENGLISH)

@Composable
private fun PlanTab(activity: MainActivity) {
    val tasks by Store.tasks.collectAsState()
    val events by Store.events.collectAsState()
    val reminders by Store.reminders.collectAsState()
    val zone = ZoneId.systemDefault()
    val today = LocalDate.now()
    val startToday = today.atStartOfDay(zone).toInstant().toEpochMilli()
    val doneToday = tasks.count { it.done && it.doneAt >= startToday }
    val open = tasks.count { !it.done }
    val total = doneToday + open
    var newTask by remember { mutableStateOf("") }
    var evTitle by remember { mutableStateOf("") }
    val deviceToday = remember(activity.resumeTick.intValue) { DeviceCalendar.day(activity, today) }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
        // Progress
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(C.Panel).border(1.dp, C.Line, RoundedCornerShape(14.dp)).padding(14.dp)) {
            Row(verticalAlignment = Alignment.Bottom) {
                Text("$doneToday", color = C.GoldHot, fontSize = 30.sp, fontWeight = FontWeight.Bold)
                Text(" / $total tasks done today", color = C.InkDim, fontSize = 14.sp, modifier = Modifier.padding(bottom = 5.dp))
            }
            Spacer(Modifier.height(8.dp))
            LinearProgressIndicator(
                progress = { if (total == 0) 0f else doneToday.toFloat() / total },
                modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)),
                color = C.Gold, trackColor = C.Panel2,
            )
            Spacer(Modifier.height(12.dp))
            GoldButton("Brief me now") { activity.send("Give me my briefing now: today's schedule, tasks, progress and anything important in my notifications.") }
        }

        Section("Today · ${today.format(DAY_FMT)}") {
            val todays = events.filter { it.start in startToday until startToday + 86_400_000L }
            if (todays.isEmpty() && deviceToday.isEmpty()) Empty("Nothing scheduled today.")
            todays.forEach { e -> ItemRow(e.title, Briefing.timeOf(e.start) + if (e.remindBefore > 0) " · alert ${e.remindBefore} min before" else "", onDelete = { Store.removeEvent(e.id) }) }
            deviceToday.forEach { d -> ItemRow(d.title, (if (d.allDay) "All day" else Briefing.timeOf(d.begin)) + " · phone calendar", onDelete = null) }
        }

        Section("Coming up") {
            val upcoming = events.filter { it.start >= startToday + 86_400_000L }.take(15)
            if (upcoming.isEmpty()) Empty("No upcoming events. Add one below or just tell Brahma.")
            upcoming.forEach { e ->
                val d = Instant.ofEpochMilli(e.start).atZone(zone).toLocalDate()
                ItemRow(e.title, d.format(DAY_FMT) + " · " + Briefing.timeOf(e.start), onDelete = { Store.removeEvent(e.id) })
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Field(evTitle, { evTitle = it }, "New event title", Modifier.weight(1f))
                Spacer(Modifier.width(8.dp))
                GoldButton("Pick time") {
                    val title = evTitle.trim()
                    if (title.isEmpty()) return@GoldButton
                    val now = LocalDateTime.now()
                    DatePickerDialog(activity, { _, y, m, d ->
                        TimePickerDialog(activity, { _, hh, mm ->
                            val start = LocalDateTime.of(y, m + 1, d, hh, mm).atZone(zone).toInstant().toEpochMilli()
                            Store.addEvent(title, start, start + 3_600_000L, 10)
                            evTitle = ""
                        }, now.hour, now.minute, false).show()
                    }, now.year, now.monthValue - 1, now.dayOfMonth).show()
                }
            }
        }

        Section("Tasks") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Field(newTask, { newTask = it }, "Add a task", Modifier.weight(1f))
                Spacer(Modifier.width(8.dp))
                GoldButton("Add") { if (newTask.isNotBlank()) { Store.addTask(newTask); newTask = "" } }
            }
            if (tasks.isEmpty()) Empty("No tasks. Say “add finish notes to my tasks”.")
            (tasks.filter { !it.done } + tasks.filter { it.done }).forEach { t ->
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(C.Panel).padding(start = 4.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox(
                        checked = t.done, onCheckedChange = { Store.setTaskDone(t.id, it) },
                        colors = CheckboxDefaults.colors(checkedColor = C.Gold, uncheckedColor = C.GoldDim, checkmarkColor = C.Void)
                    )
                    Column(Modifier.weight(1f)) {
                        Text(t.title, color = if (t.done) C.InkFaint else C.Ink, fontSize = 14.5.sp)
                        if (t.due.isNotBlank()) Text("Due ${t.due}", color = C.InkFaint, fontFamily = C.Mono, fontSize = 11.sp)
                    }
                    DeleteX { Store.removeTask(t.id) }
                }
            }
        }

        Section("Reminders") {
            val list = reminders.sortedBy { it.at }
            if (list.isEmpty()) Empty("No reminders. Say “remind me at 7 pm to call Ravi”.")
            list.forEach { r ->
                val d = Instant.ofEpochMilli(r.at).atZone(zone).toLocalDate()
                val whenTxt = (if (d == today) "Today" else d.format(DAY_FMT)) + " " + Briefing.timeOf(r.at) + if (r.fired) " · done" else ""
                ItemRow(r.text, whenTxt, dim = r.fired, onDelete = { Store.removeReminder(r.id) })
            }
        }
        Spacer(Modifier.height(12.dp))
    }
}

// ============================================================ MEMORY

@Composable
private fun MemoryTab() {
    val rules by Store.rules.collectAsState()
    val facts by Store.facts.collectAsState()
    var rule by remember { mutableStateOf("") }
    var fact by remember { mutableStateOf("") }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
        Section("Learned rules · ${rules.count { it.active }} active") {
            Text("Standing instructions Brahma always follows. Say “always reply in Hinglish” and it learns.", color = C.InkDim, fontSize = 13.sp)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Field(rule, { rule = it }, "e.g. Call me boss", Modifier.weight(1f))
                Spacer(Modifier.width(8.dp))
                GoldButton("Learn") { if (rule.isNotBlank()) { Store.addRule(rule); rule = "" } }
            }
            if (rules.isEmpty()) Empty("No rules yet.")
            rules.forEach { r ->
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(C.Panel).padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(r.rule, color = if (r.active) C.Ink else C.InkFaint, fontSize = 14.sp, modifier = Modifier.weight(1f))
                    GoldSwitch(r.active) { Store.toggleRule(r.id) }
                    DeleteX { Store.removeRule(r.id) }
                }
            }
        }
        Section("Knowledge graph · ${facts.size}") {
            Text("What Brahma knows about you. It adds facts as you talk.", color = C.InkDim, fontSize = 13.sp)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Field(fact, { fact = it }, "e.g. I'm preparing for JEE", Modifier.weight(1f))
                Spacer(Modifier.width(8.dp))
                GoldButton("Save") { if (fact.isNotBlank()) { Store.addFact(fact); fact = "" } }
            }
            if (facts.isEmpty()) Empty("Nothing remembered yet.")
            facts.forEach { f -> ItemRow(f.fact, f.category, onDelete = { Store.removeFact(f.id) }) }
        }
        Spacer(Modifier.height(12.dp))
    }
}

// ============================================================ SETUP

@Composable
private fun SetupTab(activity: MainActivity, tick: Int) {
    val s by Store.settings.collectAsState()
    var keyDraft by remember { mutableStateOf(s.apiKey) }
    var elevenDraft by remember { mutableStateOf(s.elevenKey) }
    var tokenDraft by remember(s.provider) { mutableStateOf(s.keyFor(s.provider)) }
    var modelDraft by remember(s.provider) { mutableStateOf(s.models[s.provider].orEmpty()) }
    var nameDraft by remember { mutableStateOf(s.assistantName) }
    var confirmClear by remember { mutableStateOf(false) }
    var confirmErase by remember { mutableStateOf(false) }
    val ctx = LocalContext.current

    // Recomputed on every resume (tick) so ticks appear after returning from Android settings.
    val access = remember(tick) { BrahmaAccessibilityService.isEnabled(ctx) }
    val notifAccess = remember(tick) { BrahmaNotificationListener.isEnabled(ctx) }
    val mic = remember(tick) { activity.granted(Manifest.permission.RECORD_AUDIO) }
    val notif = remember(tick) { Build.VERSION.SDK_INT < 33 || activity.granted(Manifest.permission.POST_NOTIFICATIONS) }
    val cal = remember(tick) { activity.granted(Manifest.permission.READ_CALENDAR) }
    val battery = remember(tick) { ctx.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(ctx.packageName) }
    val exact = remember(tick) { Scheduler.canExact(ctx) }
    val fullScreen = remember(tick) {
        Build.VERSION.SDK_INT < 34 || ctx.getSystemService(android.app.NotificationManager::class.java).canUseFullScreenIntent()
    }
    val videos = remember(tick) { com.brahma.echo.video.VideoTools.canReadVideos(ctx) }
    val video by Store.video.collectAsState()
    val assistant = remember(tick) {
        if (Build.VERSION.SDK_INT >= 29) ctx.getSystemService(RoleManager::class.java)?.isRoleHeld(RoleManager.ROLE_ASSISTANT) == true
        else Settings.Secure.getString(ctx.contentResolver, "assistant")?.contains(ctx.packageName) == true
    }

    fun open(intent: Intent) {
        try { activity.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (e: Exception) {
            activity.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
    val appDetails = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + ctx.packageName))

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
        Section("1 · Brain") {
            Text("Brahma needs an AI brain. Pick where it comes from:", color = C.InkDim, fontSize = 13.sp)
            ChipRow(listOf("gemini" to "Google Gemini") + Compat.PROVIDERS.map { it.id to it.label }, s.provider) { p -> Store.updateSettings { it.copy(provider = p) } }
            val prov = Compat.provider(s.provider)
            if (prov != null) {
                Text(prov.howTo, color = C.InkDim, fontSize = 13.sp)
                Field(tokenDraft, { tokenDraft = it.trim() }, "Paste ${prov.label} key", Modifier.fillMaxWidth(), password = true)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GoldButton(if (s.keyFor(prov.id).isNotBlank() && tokenDraft == s.keyFor(prov.id)) "Saved ✓" else "Save key") {
                        Store.updateSettings { it.copy(keys = it.keys + (prov.id to tokenDraft)) }
                    }
                    GhostButton("Get key") { open(Intent(Intent.ACTION_VIEW, Uri.parse(prov.keyUrl))) }
                }
                Text("Model", color = C.InkDim, fontSize = 13.sp)
                ChipRow(prov.models, s.modelFor(prov.id)) { m -> modelDraft = m; Store.updateSettings { it.copy(models = it.models + (prov.id to m)) } }
                Field(modelDraft, { v ->
                    modelDraft = v.trim()
                    Store.updateSettings { it.copy(models = it.models + (prov.id to v.trim())) }
                }, "Or type any model ID", Modifier.fillMaxWidth())
            } else {
                Text("Get a Gemini API key at aistudio.google.com/apikey, then paste it here.", color = C.InkDim, fontSize = 13.sp)
                Field(keyDraft, { keyDraft = it.trim() }, "Paste Gemini API key", Modifier.fillMaxWidth(), password = true)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GoldButton(if (s.apiKey.isNotBlank() && keyDraft == s.apiKey) "Saved ✓" else "Save key") { Store.updateSettings { it.copy(apiKey = keyDraft) } }
                    GhostButton("Get key") { open(Intent(Intent.ACTION_VIEW, Uri.parse("https://aistudio.google.com/apikey"))) }
                }
                Text("Model", color = C.InkDim, fontSize = 13.sp)
                ChipRow(listOf("gemini-4-hydrogen" to "Gemini 4 Hydrogen", "gemini-3.5-flash-lite" to "3.5 Flash-Lite (fast)", "gemini-3.5-flash" to "3.5 Flash (smart)", "gemini-2.5-flash" to "2.5 Flash"), s.model) { m -> Store.updateSettings { it.copy(model = m) } }
            }
        }

        Section("2 · Permissions") {
            SetupRow("Microphone", "So you can talk to Brahma", mic) { activity.requestPermission(Manifest.permission.RECORD_AUDIO) }
            if (Build.VERSION.SDK_INT >= 33) SetupRow("Notifications", "Briefings, reminders and progress", notif) { activity.requestPermission(Manifest.permission.POST_NOTIFICATIONS) }
            SetupRow("Phone control", "Accessibility → Installed apps → Brahma Echo Autopilot → On", access) { open(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
            if (!access && Build.VERSION.SDK_INT >= 33) {
                Text(
                    "If the switch is greyed out (“Restricted setting”): open App info → ⋮ menu (top right) → Allow restricted settings, then try again.",
                    color = C.Amber, fontSize = 12.5.sp
                )
                GhostButton("Open App info") { open(appDetails) }
            }
            SetupRow("Notification access", "So briefings can tell you what you missed", notifAccess) { open(Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS")) }
            SetupRow("Run in background", "Battery → Unrestricted, so briefings arrive on time", battery) {
                open(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + ctx.packageName)))
            }
            if (Build.VERSION.SDK_INT >= 31) SetupRow("Exact alarms", "Reminders ring at the exact minute", exact) {
                open(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:" + ctx.packageName)))
            }
            if (Build.VERSION.SDK_INT >= 34) SetupRow("Ring like a call", "Full-screen call even when the phone is locked", fullScreen) {
                open(Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, Uri.parse("package:" + ctx.packageName)))
            }
            SetupRow("Calendar", "Include your Google Calendar in briefings (optional)", cal) { activity.requestPermission(Manifest.permission.READ_CALENDAR) }
            SetupRow("Default assistant", "Long-press home/power opens Brahma: Digital assistant app → Brahma Echo", assistant) {
                open(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS))
            }
        }

        Section("3 · About you") {
            Field(s.ownerName, { v -> Store.updateSettings { it.copy(ownerName = v) } }, "Your name", Modifier.fillMaxWidth())
            Field(s.ownerRole, { v -> Store.updateSettings { it.copy(ownerRole = v) } }, "What you do (student, creator…)", Modifier.fillMaxWidth())
            Field(s.city, { v -> Store.updateSettings { it.copy(city = v) } }, "Your city (for weather)", Modifier.fillMaxWidth())
            Field(nameDraft, { v -> nameDraft = v; if (v.isNotBlank()) Store.updateSettings { it.copy(assistantName = v.trim()) } }, "Assistant name", Modifier.fillMaxWidth())
            Text("Personality", color = C.InkDim, fontSize = 13.sp)
            ChipRow(listOf("professional" to "Professional", "casual" to "Casual", "technical" to "Technical", "minimal" to "Minimal", "proactive" to "Proactive"), s.mode) { m -> Store.updateSettings { it.copy(mode = m) } }
            Field(s.custom, { v -> Store.updateSettings { it.copy(custom = v) } }, "Custom instructions (optional)", Modifier.fillMaxWidth(), single = false)
            Text("Voice language", color = C.InkDim, fontSize = 13.sp)
            ChipRow(listOf("en-IN" to "English (India)", "hi-IN" to "Hindi", "en-US" to "English (US)"), s.voiceLang) { l -> Store.updateSettings { it.copy(voiceLang = l) } }
        }

        Section("4 · Daily briefings") {
            TimeRow(if (s.morningCall) "Morning call" else "Morning briefing", s.morningMinutes, s.morningOn, onToggle = { v -> Store.updateSettings { it.copy(morningOn = v) } }) { m -> Store.updateSettings { it.copy(morningMinutes = m) } }
            TimeRow("Evening progress review", s.eveningMinutes, s.eveningOn, onToggle = { v -> Store.updateSettings { it.copy(eveningOn = v) } }) { m -> Store.updateSettings { it.copy(eveningMinutes = m) } }
            ToggleRow("Brahma calls me", "At the morning time your phone rings like a call; answer and Brahma talks you through the day", s.morningCall) { v -> Store.updateSettings { it.copy(morningCall = v) } }
            ToggleRow("Speak briefings aloud", "Even with the screen off", s.speakBriefings) { v -> Store.updateSettings { it.copy(speakBriefings = v) } }
            ToggleRow("Weather & news in morning briefing", "Uses Google Search through Gemini", s.briefingWeb) { v -> Store.updateSettings { it.copy(briefingWeb = v) } }
        }

        Section("5 · Daily YouTube video") {
            ToggleRow("Make a Short every day", "In the background: AI script, ElevenLabs voice, pictures and captions. Brahma calls you to approve, then uploads at your time", s.dailyVideo) { v ->
                Store.updateSettings { it.copy(dailyVideo = v, morningCall = if (v) true else it.morningCall, morningOn = if (v) true else it.morningOn) }
            }
            if (s.dailyVideo) {
                Field(s.channelNiche, { v -> Store.updateSettings { it.copy(channelNiche = v) } }, "Channel niche (e.g. scary true stories, space facts)", Modifier.fillMaxWidth())
                Field(s.videoNotes, { v -> Store.updateSettings { it.copy(videoNotes = v) } }, "Style rules: paste your Gem's instructions here (language, tone, format)", Modifier.fillMaxWidth(), single = false)
                Text("ElevenLabs voice", color = C.InkDim, fontSize = 13.sp)
                Field(elevenDraft, { elevenDraft = it.trim() }, "Paste ElevenLabs API key", Modifier.fillMaxWidth(), password = true)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GoldButton(if (s.elevenKey.isNotBlank() && elevenDraft == s.elevenKey) "Saved ✓" else "Save key") { Store.updateSettings { it.copy(elevenKey = elevenDraft) } }
                    GhostButton("Get key") { open(Intent(Intent.ACTION_VIEW, Uri.parse("https://elevenlabs.io/app/settings/api-keys"))) }
                }
                Field(s.voiceId, { v -> Store.updateSettings { it.copy(voiceId = v.trim()) } }, "Voice ID (default: James, husky)", Modifier.fillMaxWidth())
                TimeRow("Upload time", s.uploadMinutes, true, {}, { m -> Store.updateSettings { it.copy(uploadMinutes = m) } })
                Field(s.ytClientId, { v -> Store.updateSettings { it.copy(ytClientId = v.trim()) } }, "Google Client ID (TVs and Limited Input devices)", Modifier.fillMaxWidth())
                Field(s.ytClientSecret, { v -> Store.updateSettings { it.copy(ytClientSecret = v.trim()) } }, "Google Client secret", Modifier.fillMaxWidth(), password = true)
                val ytMsg by com.brahma.echo.studio.YouTube.connectMsg.collectAsState()
                SetupRow("YouTube channel", if (s.youtubeLinked) "Connected" else "Tap to get a code, then type it at google.com/device", s.youtubeLinked) { activity.connectYouTube() }
                if (ytMsg.isNotBlank()) Text(ytMsg, color = C.Gold, fontSize = 13.sp)
                val v = video?.takeIf { it.date == java.time.LocalDate.now().toString() }
                Text(
                    if (v == null) "Today's video: not started" else "Today's video: ${v.status}" + (if (v.title.isNotBlank()) " · ${v.title}" else "") + (if (v.error.isNotBlank()) "\nProblem: ${v.error}" else ""),
                    color = C.InkDim, fontSize = 13.sp
                )
                if (v?.uri?.isNotBlank() == true) GhostButton("▶ Watch today's video") {
                    open(com.brahma.echo.video.VideoTools.viewIntent(v.uri))
                }
                Text("Brahma starts making it 40 minutes before your morning call. Nothing happens on your screen.", color = C.InkFaint, fontSize = 12.sp)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                GoldButton("Call me now") { com.brahma.echo.schedule.BriefingService.callNow(ctx) }
                if (s.dailyVideo) GhostButton("Make video now") {
                    if (!com.brahma.echo.studio.StudioRunner.isBusy) {
                        Store.updateVideo { com.brahma.echo.data.VideoJob(it.date) }
                        com.brahma.echo.studio.StudioRunner.start(ctx, com.brahma.echo.studio.StudioRunner.KIND_MAKE)
                    }
                }
            }
        }

        Section("6 · Behaviour") {
            ToggleRow("Speak replies", "Brahma answers out loud", s.speakReplies) { v -> Store.updateSettings { it.copy(speakReplies = v) } }
            ToggleRow("Ask before risky taps", "Confirm before Send, Pay, Buy, Delete, Post", s.confirmRisky) { v -> Store.updateSettings { it.copy(confirmRisky = v) } }
        }

        Section("Data") {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                GhostButton(if (confirmClear) "Tap again to clear" else "Clear chat", danger = true) {
                    if (confirmClear) { Store.clearChat(); confirmClear = false } else confirmClear = true
                }
                GhostButton(if (confirmErase) "Tap again to erase" else "Erase memory", danger = true) {
                    if (confirmErase) { Store.eraseMemory(); confirmErase = false } else confirmErase = true
                }
            }
            Text("Everything stays on this phone. Only your messages go to Google Gemini to be answered.", color = C.InkFaint, fontSize = 12.sp)
        }
        Spacer(Modifier.height(16.dp))
    }
}

// ============================================================ shared bits

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(title.uppercase(), color = C.Gold, fontWeight = FontWeight.SemiBold, fontSize = 12.5.sp, letterSpacing = 2.sp)
        content()
    }
}

@Composable
private fun Empty(text: String) {
    Text(text, color = C.InkFaint, fontSize = 13.5.sp, modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(C.Panel).padding(12.dp))
}

@Composable
private fun ItemRow(title: String, meta: String, dim: Boolean = false, onDelete: (() -> Unit)?) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(C.Panel).padding(start = 12.dp, top = 8.dp, bottom = 8.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, color = if (dim) C.InkFaint else C.Ink, fontSize = 14.5.sp)
            if (meta.isNotBlank()) Text(meta, color = C.InkFaint, fontFamily = C.Mono, fontSize = 11.sp)
        }
        if (onDelete != null) DeleteX(onDelete)
    }
}

@Composable
private fun DeleteX(onClick: () -> Unit) {
    Box(Modifier.size(36.dp).clip(CircleShape).clickable { onClick() }, contentAlignment = Alignment.Center) {
        Icon(Icons.Filled.Close, contentDescription = "Delete", tint = C.InkFaint, modifier = Modifier.size(18.dp))
    }
}

@Composable
private fun Field(value: String, onChange: (String) -> Unit, hint: String, modifier: Modifier = Modifier, password: Boolean = false, single: Boolean = true) {
    Box(modifier.clip(RoundedCornerShape(10.dp)).background(C.Panel).border(1.dp, C.Line, RoundedCornerShape(10.dp)).padding(horizontal = 12.dp, vertical = 12.dp)) {
        if (value.isEmpty()) Text(hint, color = C.InkFaint, fontSize = 14.sp)
        BasicTextField(
            value = value, onValueChange = onChange,
            textStyle = TextStyle(color = C.Ink, fontSize = 14.sp),
            cursorBrush = SolidColor(C.Gold),
            singleLine = single,
            maxLines = if (single) 1 else 5,
            visualTransformation = if (password) PasswordVisualTransformation() else VisualTransformation.None,
            modifier = Modifier.fillMaxWidth()
        )
    }
}

@Composable
private fun GoldButton(label: String, onClick: () -> Unit) {
    Text(
        label, color = C.GoldHot, fontWeight = FontWeight.SemiBold, fontSize = 14.sp,
        modifier = Modifier.clip(RoundedCornerShape(10.dp)).background(C.Gold.copy(alpha = 0.12f)).border(1.dp, C.GoldDim, RoundedCornerShape(10.dp))
            .clickable { onClick() }.padding(horizontal = 14.dp, vertical = 11.dp)
    )
}

@Composable
private fun GhostButton(label: String, danger: Boolean = false, onClick: () -> Unit) {
    val c = if (danger) C.Red else C.InkDim
    Text(
        label, color = c, fontWeight = FontWeight.SemiBold, fontSize = 14.sp,
        modifier = Modifier.clip(RoundedCornerShape(10.dp)).border(1.dp, if (danger) C.Red.copy(alpha = 0.5f) else C.Line, RoundedCornerShape(10.dp))
            .clickable { onClick() }.padding(horizontal = 14.dp, vertical = 11.dp)
    )
}

@Composable
private fun GoldSwitch(checked: Boolean, onChange: (Boolean) -> Unit) {
    Switch(
        checked = checked, onCheckedChange = onChange,
        colors = SwitchDefaults.colors(checkedThumbColor = C.Void, checkedTrackColor = C.Gold, uncheckedThumbColor = C.InkFaint, uncheckedTrackColor = C.Panel2, uncheckedBorderColor = C.Line)
    )
}

@Composable
private fun ToggleRow(title: String, sub: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(C.Panel).padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, color = C.Ink, fontSize = 14.5.sp)
            Text(sub, color = C.InkFaint, fontSize = 12.sp)
        }
        GoldSwitch(checked, onChange)
    }
}

@Composable
private fun TimeRow(title: String, minutes: Int, on: Boolean, onToggle: (Boolean) -> Unit, onTime: (Int) -> Unit) {
    val ctx = LocalContext.current
    val label = LocalDateTime.now().withHour(minutes / 60).withMinute(minutes % 60).format(DateTimeFormatter.ofPattern("h:mm a", Locale.ENGLISH))
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(C.Panel).padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, color = C.Ink, fontSize = 14.5.sp)
            Text(label + " · tap to change", color = C.Gold, fontFamily = C.Mono, fontSize = 12.sp,
                modifier = Modifier.clickable { TimePickerDialog(ctx, { _, h, m -> onTime(h * 60 + m) }, minutes / 60, minutes % 60, false).show() })
        }
        GoldSwitch(on, onToggle)
    }
}

@Composable
private fun SetupRow(title: String, sub: String, done: Boolean, onFix: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(C.Panel).border(1.dp, if (done) C.Line else C.GoldDim.copy(alpha = 0.6f), RoundedCornerShape(10.dp))
            .clickable(enabled = !done) { onFix() }.padding(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.size(10.dp).background(if (done) C.Green else C.Amber, CircleShape))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(title, color = C.Ink, fontSize = 14.5.sp, fontWeight = FontWeight.Medium)
            Text(sub, color = C.InkFaint, fontSize = 12.sp)
        }
        Text(if (done) "ON" else "SET UP", color = if (done) C.Green else C.Gold, fontFamily = C.Mono, fontSize = 11.sp)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChipRow(options: List<Pair<String, String>>, selected: String, onPick: (String) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach { (value, label) ->
            val sel = value == selected
            Text(
                label, color = if (sel) C.Void else C.Ink, fontSize = 13.sp,
                modifier = Modifier.clip(RoundedCornerShape(50)).background(if (sel) C.Gold else C.Panel)
                    .border(1.dp, if (sel) C.Gold else C.Line, RoundedCornerShape(50))
                    .clickable { onPick(value) }.padding(horizontal = 12.dp, vertical = 8.dp)
            )
        }
    }
}
