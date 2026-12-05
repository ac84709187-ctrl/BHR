package com.brahma.echo.automation

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.os.Build

/** Finds installed apps by spoken name ("YouTube", "gemini", "whats app"). */
object Apps {
    data class AppInfo(val label: String, val pkg: String)

    private var cache: List<AppInfo> = emptyList()
    private var cacheAt = 0L

    private val ALIASES = mapOf(
        "youtube" to "com.google.android.youtube",
        "yt" to "com.google.android.youtube",
        "youtube music" to "com.google.android.apps.youtube.music",
        "gemini" to "com.google.android.apps.bard",
        "google" to "com.google.android.googlequicksearchbox",
        "whatsapp" to "com.whatsapp",
        "whats app" to "com.whatsapp",
        "whatsapp business" to "com.whatsapp.w4b",
        "instagram" to "com.instagram.android",
        "insta" to "com.instagram.android",
        "chrome" to "com.android.chrome",
        "gmail" to "com.google.android.gm",
        "maps" to "com.google.android.apps.maps",
        "google maps" to "com.google.android.apps.maps",
        "drive" to "com.google.android.apps.docs",
        "calendar" to "com.google.android.calendar",
        "photos" to "com.google.android.apps.photos",
        "play store" to "com.android.vending",
        "messages" to "com.google.android.apps.messaging",
        "phone" to "com.google.android.dialer",
        "contacts" to "com.google.android.contacts",
        "clock" to "com.google.android.deskclock",
        "settings" to "com.android.settings",
        "spotify" to "com.spotify.music",
        "telegram" to "org.telegram.messenger",
        "snapchat" to "com.snapchat.android",
        "facebook" to "com.facebook.katana",
        "x" to "com.twitter.android",
        "twitter" to "com.twitter.android",
        "linkedin" to "com.linkedin.android",
        "netflix" to "com.netflix.mediaclient",
        "chatgpt" to "com.openai.chatgpt",
        "claude" to "com.anthropic.claude",
        "canva" to "com.canva.editor",
        "capcut" to "com.lemon.lvoverseas",
        "notion" to "notion.id",
        "gpay" to "com.google.android.apps.nbu.paisa.user",
        "google pay" to "com.google.android.apps.nbu.paisa.user",
        "phonepe" to "com.phonepe.app",
        "paytm" to "net.one97.paytm",
        "amazon" to "in.amazon.mShop.android.shopping",
        "flipkart" to "com.flipkart.android",
        "zomato" to "com.application.zomato",
        "swiggy" to "in.swiggy.android",
        "termux" to "com.termux",
    )

    fun list(context: Context): List<AppInfo> {
        val now = System.currentTimeMillis()
        if (cache.isNotEmpty() && now - cacheAt < 60_000) return cache
        val pm = context.packageManager
        val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val infos: List<ResolveInfo> = if (Build.VERSION.SDK_INT >= 33)
            pm.queryIntentActivities(main, PackageManager.ResolveInfoFlags.of(0))
        else @Suppress("DEPRECATION") pm.queryIntentActivities(main, 0)
        cache = infos.map { AppInfo(it.loadLabel(pm).toString(), it.activityInfo.packageName) }
            .distinctBy { it.pkg }
            .sortedBy { it.label.lowercase() }
        cacheAt = now
        return cache
    }

    fun find(context: Context, name: String): AppInfo? {
        val q = name.trim().lowercase().removePrefix("the ").removeSuffix(" app").trim()
        if (q.isEmpty()) return null
        val apps = list(context)
        ALIASES[q]?.let { pkg -> apps.find { it.pkg == pkg }?.let { return it } }
        apps.find { it.pkg.equals(q, true) }?.let { return it }
        apps.find { it.label.equals(q, true) }?.let { return it }
        val squash = q.replace(" ", "")
        apps.find { it.label.lowercase().replace(" ", "") == squash }?.let { return it }
        apps.find { it.label.lowercase().startsWith(q) }?.let { return it }
        apps.filter { it.label.lowercase().contains(q) }.minByOrNull { it.label.length }?.let { return it }
        val words = q.split(" ").filter { it.length > 2 }
        return apps.maxByOrNull { a -> words.count { a.label.lowercase().contains(it) } }
            ?.takeIf { a -> words.isNotEmpty() && words.any { a.label.lowercase().contains(it) } }
    }

    fun labelFor(context: Context, pkg: String): String =
        runCatching {
            val pm = context.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        }.getOrDefault(pkg)

    fun launchIntent(context: Context, pkg: String): Intent? =
        context.packageManager.getLaunchIntentForPackage(pkg)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
}
