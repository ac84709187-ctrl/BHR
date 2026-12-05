package com.brahma.echo.automation

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.TextUtils
import android.util.Base64
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.annotation.RequiresApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume

/**
 * Brahma's hands: reads what is on screen and taps, types, scrolls and presses buttons.
 * Only used while the agent is carrying out a task the user asked for.
 */
class BrahmaAccessibilityService : AccessibilityService() {

    private class El(val node: AccessibilityNodeInfo, val bounds: Rect, val label: String, val editable: Boolean, val password: Boolean)

    @Volatile private var elements: List<El> = emptyList()
    @Volatile var lastEventAt: Long = 0L
        private set

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        lastEventAt = System.currentTimeMillis()
    }

    override fun onInterrupt() {}

    // ------------------------------------------------------------------ reading

    fun currentPackage(): String = rootInActiveWindow?.packageName?.toString().orEmpty()

    /** A numbered, compact description of the current screen that the model can act on. */
    fun readScreen(): String {
        val root = rootInActiveWindow ?: findAppRoot()
            ?: return "Screen unreadable right now (no active window). Wait a second and try again."
        val pkg = root.packageName?.toString().orEmpty()
        val list = ArrayList<El>()
        val sb = StringBuilder()
        val screenH = resources.displayMetrics.heightPixels
        walk(root, list, sb, 0, false, screenH)
        elements = list
        val header = "App on screen: ${Apps.labelFor(this, pkg)} ($pkg). ${list.size} elements."
        if (list.isEmpty()) return "$header Nothing readable is shown; try look_at_screen."
        return header + "\n" + sb.toString().trimEnd()
    }

    private fun findAppRoot(): AccessibilityNodeInfo? =
        windows?.firstOrNull { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION }?.root

    private fun walk(node: AccessibilityNodeInfo, out: MutableList<El>, sb: StringBuilder, depth: Int, labelled: Boolean, screenH: Int) {
        if (out.size >= MAX_ELEMENTS || depth > 45) return
        if (!node.isVisibleToUser) return
        val clickable = node.isClickable || node.isLongClickable
        val editable = node.isEditable
        val scrollable = node.isScrollable
        val own = ownText(node)
        var label = own
        var childrenLabelled = labelled
        if ((clickable || editable) && label.isEmpty()) {
            label = descendantText(node, 3)
            if (label.isNotEmpty()) childrenLabelled = true
        }
        if (clickable && own.isNotEmpty()) childrenLabelled = true

        val interesting = clickable || editable || scrollable || node.isCheckable || (own.isNotEmpty() && !labelled)
        if (interesting) {
            val r = Rect()
            node.getBoundsInScreen(r)
            if (r.width() > 0 && r.height() > 0) {
                val idx = out.size
                val password = node.isPassword
                out.add(El(node, r, label, editable, password))
                val kind = node.className?.toString()?.substringAfterLast('.')?.let { shortKind(it) } ?: "View"
                val flags = buildList {
                    if (clickable) add("tap")
                    if (editable) add("input")
                    if (scrollable) add("scroll")
                    if (node.isCheckable) add(if (node.isChecked) "checked" else "unchecked")
                    if (node.isSelected) add("selected")
                    if (password) add("password")
                    if (!node.isEnabled) add("disabled")
                }
                val pos = when {
                    r.centerY() < screenH / 3 -> "top"
                    r.centerY() > screenH * 2 / 3 -> "bottom"
                    else -> "mid"
                }
                val shown = if (password) "••••" else label.take(80)
                sb.append('[').append(idx).append("] ").append(kind)
                if (shown.isNotEmpty()) sb.append(" \"").append(shown.replace('\n', ' ')).append('"')
                if (flags.isNotEmpty()) sb.append(" {").append(flags.joinToString(",")).append('}')
                sb.append(" ").append(pos).append('\n')
            }
        }
        for (i in 0 until node.childCount) {
            val c = node.getChild(i) ?: continue
            walk(c, out, sb, depth + 1, childrenLabelled, screenH)
        }
    }

    private fun shortKind(k: String): String = when {
        k.contains("Button", true) -> "Button"
        k.contains("EditText", true) -> "TextField"
        k.contains("TextView", true) -> "Text"
        k.contains("Image", true) -> "Image"
        k.contains("RecyclerView", true) || k.contains("ListView", true) || k.contains("ScrollView", true) -> "List"
        k.contains("CheckBox", true) -> "Checkbox"
        k.contains("Switch", true) -> "Switch"
        k.contains("Tab", true) -> "Tab"
        else -> "View"
    }

    private fun ownText(n: AccessibilityNodeInfo): String {
        val t = n.text?.toString()?.trim().orEmpty()
        if (t.isNotEmpty()) return t
        val d = n.contentDescription?.toString()?.trim().orEmpty()
        if (d.isNotEmpty()) return d
        if (Build.VERSION.SDK_INT >= 26) {
            val h = n.hintText?.toString()?.trim().orEmpty()
            if (h.isNotEmpty()) return "hint: $h"
        }
        return ""
    }

    private fun descendantText(n: AccessibilityNodeInfo, depth: Int): String {
        if (depth < 0) return ""
        val parts = ArrayList<String>()
        for (i in 0 until n.childCount) {
            val c = n.getChild(i) ?: continue
            val t = ownText(c)
            if (t.isNotEmpty()) parts.add(t) else {
                val d = descendantText(c, depth - 1)
                if (d.isNotEmpty()) parts.add(d)
            }
            if (parts.joinToString(" ").length > 80) break
        }
        return parts.joinToString(" · ").take(90)
    }

    fun labelOf(index: Int): String? = elements.getOrNull(index)?.label

    // ------------------------------------------------------------------ acting

    fun tap(index: Int): String {
        val el = elements.getOrNull(index) ?: return "ERROR: element [$index] not found. Call read_screen again."
        val node = el.node
        node.refresh()
        var n: AccessibilityNodeInfo? = node
        var hops = 0
        while (n != null && !n.isClickable && hops < 6) { n = n.parent; hops++ }
        if (n != null && n.isClickable && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            return "Tapped [$index] \"${el.label.take(50)}\"."
        }
        val ok = tapAt(el.bounds.centerX().toFloat(), el.bounds.centerY().toFloat())
        return if (ok) "Tapped [$index] \"${el.label.take(50)}\" by touch." else "ERROR: tap on [$index] failed."
    }

    fun tapAt(x: Float, y: Float): Boolean {
        val p = Path().apply { moveTo(x, y) }
        val g = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(p, 0, 60)).build()
        return dispatchGesture(g, null, null)
    }

    fun longPress(index: Int): String {
        val el = elements.getOrNull(index) ?: return "ERROR: element [$index] not found."
        if (el.node.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)) return "Long-pressed [$index]."
        val p = Path().apply { moveTo(el.bounds.centerX().toFloat(), el.bounds.centerY().toFloat()) }
        val ok = dispatchGesture(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(p, 0, 700)).build(), null, null)
        return if (ok) "Long-pressed [$index]." else "ERROR: long press failed."
    }

    suspend fun typeText(index: Int?, text: String, submit: Boolean): String {
        var target: AccessibilityNodeInfo? = null
        if (index != null) {
            val el = elements.getOrNull(index) ?: return "ERROR: element [$index] not found. Call read_screen again."
            if (el.password) return "REFUSED: that is a password field. Brahma never types passwords, PINs or OTPs; ask the user to type it."
            target = el.node
            if (!el.editable) {
                tap(index)
                delay(600)
                target = rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: target
            }
        }
        if (target == null) target = rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (target == null) target = rootInActiveWindow?.let { firstEditable(it) }
        if (target == null) return "ERROR: no text field found. Tap the search box or field first."
        if (target.isPassword) return "REFUSED: that is a password field. Brahma never types passwords, PINs or OTPs."
        target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
        if (!target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return "ERROR: the field didn't accept text."
        if (!submit) return "Typed \"${text.take(60)}\"."
        delay(250)
        if (Build.VERSION.SDK_INT >= 30) {
            target.refresh()
            if (imeEnter(target)) return "Typed \"${text.take(60)}\" and pressed enter."
        }
        return "Typed \"${text.take(60)}\". Enter key isn't available here; tap the search/send button instead."
    }

    @RequiresApi(30)
    private fun imeEnter(n: AccessibilityNodeInfo): Boolean =
        n.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)

    private fun firstEditable(n: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (n.isEditable && n.isVisibleToUser) return n
        for (i in 0 until n.childCount) {
            val c = n.getChild(i) ?: continue
            firstEditable(c)?.let { return it }
        }
        return null
    }

    fun scroll(direction: String): String {
        val dir = direction.lowercase()
        val forward = dir == "down" || dir == "right"
        val scrollables = elements.filter { it.node.isScrollable }.sortedByDescending { it.bounds.width() * it.bounds.height() }
        for (s in scrollables) {
            s.node.refresh()
            val action = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            if (s.node.performAction(action)) return "Scrolled $dir."
        }
        val dm = resources.displayMetrics
        val w = dm.widthPixels.toFloat(); val h = dm.heightPixels.toFloat()
        val p = Path()
        when (dir) {
            "up" -> { p.moveTo(w / 2, h * 0.30f); p.lineTo(w / 2, h * 0.72f) }
            "left" -> { p.moveTo(w * 0.2f, h / 2); p.lineTo(w * 0.85f, h / 2) }
            "right" -> { p.moveTo(w * 0.85f, h / 2); p.lineTo(w * 0.2f, h / 2) }
            else -> { p.moveTo(w / 2, h * 0.72f); p.lineTo(w / 2, h * 0.30f) }
        }
        val ok = dispatchGesture(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(p, 0, 350)).build(), null, null)
        return if (ok) "Swiped $dir." else "ERROR: couldn't scroll."
    }

    fun pressButton(button: String): String {
        val action = when (button.lowercase()) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents", "recent_apps" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings" -> GLOBAL_ACTION_QUICK_SETTINGS
            else -> return "ERROR: unknown button '$button'. Use back, home, recents, notifications or quick_settings."
        }
        return if (performGlobalAction(action)) "Pressed $button." else "ERROR: couldn't press $button."
    }

    /** Starts an activity from this bound service (allowed even when Brahma is in the background). */
    fun launch(intent: Intent): Boolean = try {
        startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (e: Exception) {
        false
    }

    /** Waits until the UI stops changing (or [maxMs] passes). */
    suspend fun settle(maxMs: Long = 2500) {
        val start = System.currentTimeMillis()
        delay(350)
        while (System.currentTimeMillis() - start < maxMs) {
            if (System.currentTimeMillis() - lastEventAt > 450) return
            delay(150)
        }
    }

    /** Screenshot as base64 JPEG (Android 11+), or null. */
    suspend fun screenshotJpeg(): String? {
        if (Build.VERSION.SDK_INT < 30) return null
        return takeShot()
    }

    @RequiresApi(30)
    private suspend fun takeShot(): String? = suspendCancellableCoroutine { cont ->
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
                override fun onSuccess(result: ScreenshotResult) {
                    val out = try {
                        val hb = result.hardwareBuffer
                        val hw = Bitmap.wrapHardwareBuffer(hb, result.colorSpace)
                        val soft = hw?.copy(Bitmap.Config.ARGB_8888, false)
                        hb.close()
                        soft?.let { bmp ->
                            val scale = 768f / bmp.width
                            val scaled = if (scale < 1f) Bitmap.createScaledBitmap(bmp, 768, (bmp.height * scale).toInt(), true) else bmp
                            val bos = ByteArrayOutputStream()
                            scaled.compress(Bitmap.CompressFormat.JPEG, 70, bos)
                            Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
                        }
                    } catch (e: Exception) { null }
                    if (cont.isActive) cont.resume(out)
                }
                override fun onFailure(errorCode: Int) { if (cont.isActive) cont.resume(null) }
            })
        } catch (e: Exception) {
            if (cont.isActive) cont.resume(null)
        }
    }

    companion object {
        private const val MAX_ELEMENTS = 140

        @Volatile var instance: BrahmaAccessibilityService? = null
            private set

        fun isEnabled(context: Context): Boolean {
            if (instance != null) return true
            val enabled = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
            val me = context.packageName + "/" + BrahmaAccessibilityService::class.java.name
            val splitter = TextUtils.SimpleStringSplitter(':')
            splitter.setString(enabled)
            while (splitter.hasNext()) {
                val s = splitter.next()
                if (s.equals(me, true) || s.equals(context.packageName + "/.automation.BrahmaAccessibilityService", true)) return true
            }
            return false
        }

        fun isLocked(context: Context): Boolean =
            context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true
    }
}
