package com.brahma.echo.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.text.font.FontFamily
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

object C {
    val Void = Color(0xFF07060A)
    val Panel = Color(0xFF110E09)
    val Panel2 = Color(0xFF19140B)
    val Line = Color(0xFF2C2310)
    val Ink = Color(0xFFF3E9CF)
    val InkDim = Color(0xFFA8996F)
    val InkFaint = Color(0xFF6D6247)
    val Gold = Color(0xFFFFBE1A)
    val GoldHot = Color(0xFFFFEA80)
    val GoldDim = Color(0xFFAA8010)
    val Cyan = Color(0xFF00E5FF)
    val Amber = Color(0xFFFF9100)
    val Violet = Color(0xFF9B7BFF)
    val Red = Color(0xFFFF5A4F)
    val Green = Color(0xFF37D67A)
    val Mono = FontFamily.Monospace
}

@Composable
fun BrahmaTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = C.Gold, onPrimary = C.Void, secondary = C.GoldDim,
            background = C.Void, onBackground = C.Ink, surface = C.Panel, onSurface = C.Ink,
            surfaceVariant = C.Panel2, onSurfaceVariant = C.InkDim, outline = C.Line, error = C.Red,
        ),
        content = content
    )
}

enum class OrbState(val color: Color, val label: String, val spin: Int) {
    IDLE(C.Gold, "Online", 14000),
    LISTENING(C.Cyan, "Listening", 16000),
    THINKING(C.Amber, "Thinking", 4000),
    EXECUTING(C.Violet, "Executing", 2600),
    SPEAKING(C.Gold, "Speaking", 9000),
    OFFLINE(C.Red, "Setup needed", 24000),
}

/** The desktop app's wireframe orb, redrawn for Compose: rings, meridians, core glow; colour follows Brahma's state. */
@Composable
fun Orb(state: OrbState, level: Float, modifier: Modifier = Modifier) {
    val color by animateColorAsState(state.color, tween(500), label = "orbColor")
    val t = rememberInfiniteTransition(label = "orb")
    val spin by t.animateFloat(0f, 360f, infiniteRepeatable(tween(state.spin, easing = LinearEasing)), label = "spin")
    val breathe by t.animateFloat(0.96f, 1.04f, infiniteRepeatable(tween(1800), RepeatMode.Reverse), label = "breathe")
    val talk by t.animateFloat(0f, 1f, infiniteRepeatable(tween(180), RepeatMode.Reverse), label = "talk")
    val lvl by animateFloatAsState(
        when (state) {
            OrbState.SPEAKING -> 0.25f + 0.35f * talk
            OrbState.LISTENING -> level
            else -> 0f
        }, tween(120), label = "lvl"
    )
    Canvas(modifier) {
        val cx = size.width / 2f
        val cy = size.height / 2f
        val r = min(size.width, size.height) * 0.36f * breathe * (1f + lvl * 0.12f)
        // halo
        drawCircle(Brush.radialGradient(listOf(color.copy(alpha = 0.28f + lvl * 0.2f), Color.Transparent), Offset(cx, cy), r * 1.9f), r * 1.9f, Offset(cx, cy))
        // latitude rings (seen slightly from above)
        val tilt = 0.28f
        for (i in -5..5) {
            val a = i * 15.0 * Math.PI / 180.0
            val rr = (r * cos(a)).toFloat()
            val y = cy - (r * sin(a)).toFloat()
            val h = rr * tilt * 2f
            val alpha = if (i == 0) 0.9f else if (i % 3 == 0) 0.5f else 0.22f
            drawOval(color.copy(alpha = alpha), Offset(cx - rr, y - h / 2f), Size(rr * 2f, h), style = Stroke(if (i == 0) 2.2f else 1.2f))
        }
        // meridians rotate around the vertical axis
        for (k in 0 until 12) {
            val ang = Math.toRadians((spin + k * 15f).toDouble())
            val w = (abs(cos(ang)) * r).toFloat()
            val front = sin(ang) > 0
            val alpha = if (k % 3 == 0) 0.55f else 0.22f
            drawOval(color.copy(alpha = if (front) alpha else alpha * 0.45f), Offset(cx - w, cy - r), Size(w * 2f, r * 2f), style = Stroke(1.2f))
        }
        // inner tilted ring
        rotate(spin * 2f, Offset(cx, cy)) {
            drawOval(C.GoldHot.copy(alpha = 0.35f), Offset(cx - r * 0.55f, cy - r * 0.2f), Size(r * 1.1f, r * 0.4f), style = Stroke(1.4f))
        }
        rotate(-spin * 1.5f + 60f, Offset(cx, cy)) {
            drawOval(color.copy(alpha = 0.3f), Offset(cx - r * 1.3f, cy - r * 0.32f), Size(r * 2.6f, r * 0.64f), style = Stroke(1.2f))
        }
        // core
        val core = r * (0.32f + lvl * 0.18f)
        drawCircle(Brush.radialGradient(listOf(Color.White, C.GoldHot, color.copy(alpha = 0.5f), Color.Transparent), Offset(cx, cy), core * 1.6f), core * 1.6f, Offset(cx, cy))
    }
}
