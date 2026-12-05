package com.brahma.echo.automation

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import org.json.JSONArray
import org.json.JSONObject

/** Keeps a short log of incoming notifications so Brahma can summarise them. */
class BrahmaNotificationListener : NotificationListenerService() {
    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val n = sbn ?: return
        if (n.packageName == packageName || n.isOngoing) return
        val notif = n.notification ?: return
        if ((notif.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return
        val ex = notif.extras ?: return
        val title = ex.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = (ex.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: ex.getCharSequence(Notification.EXTRA_TEXT))?.toString().orEmpty()
        if (title.isBlank() && text.isBlank()) return
        NotifLog.add(this, Apps.labelFor(this, n.packageName), title, text, n.postTime)
    }

    companion object {
        fun isEnabled(context: Context): Boolean {
            val flat = Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners") ?: return false
            val me = ComponentName(context, BrahmaNotificationListener::class.java)
            return flat.split(":").any { ComponentName.unflattenFromString(it) == me }
        }
    }
}

object NotifLog {
    data class Item(val app: String, val title: String, val text: String, val at: Long)

    private const val MAX = 80
    private var items: MutableList<Item>? = null

    private fun load(context: Context): MutableList<Item> {
        items?.let { return it }
        val prefs = context.getSharedPreferences("brahma_notifs", Context.MODE_PRIVATE)
        val arr = runCatching { JSONArray(prefs.getString("items", "[]")) }.getOrElse { JSONArray() }
        val list = ArrayList<Item>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            list.add(Item(o.optString("app"), o.optString("title"), o.optString("text"), o.optLong("at")))
        }
        items = list
        return list
    }

    @Synchronized
    fun add(context: Context, app: String, title: String, text: String, at: Long) {
        val list = load(context)
        // Messaging apps re-post the same conversation; keep only the latest copy.
        list.removeAll { it.app == app && it.title == title && it.text == text }
        list.add(Item(app, title.take(80), text.take(240), at))
        while (list.size > MAX) list.removeAt(0)
        val arr = JSONArray()
        list.forEach { arr.put(JSONObject().put("app", it.app).put("title", it.title).put("text", it.text).put("at", it.at)) }
        context.getSharedPreferences("brahma_notifs", Context.MODE_PRIVATE).edit().putString("items", arr.toString()).apply()
    }

    @Synchronized
    fun recent(context: Context, sinceMs: Long, limit: Int): List<Item> =
        load(context).filter { it.at >= sinceMs }.takeLast(limit).reversed()
}
