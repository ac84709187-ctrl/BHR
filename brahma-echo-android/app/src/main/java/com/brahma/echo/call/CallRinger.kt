package com.brahma.echo.call

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import com.brahma.echo.BrahmaApp
import com.brahma.echo.R
import com.brahma.echo.data.Store
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Makes Brahma "call" the user: a full-screen incoming-call screen (even on the lock screen),
 * a looping ringtone and vibration, with Answer / Decline. Unanswered after a minute = missed call.
 */
object CallRinger {
    const val NOTIF_ID = 4001
    const val MISSED_ID = 4002
    const val ACTION_DECLINE = "com.brahma.echo.CALL_DECLINE"

    enum class Outcome { ANSWERED, DECLINED, MISSED }

    @Volatile private var player: MediaPlayer? = null
    @Volatile private var vibrator: Vibrator? = null
    @Volatile private var pending: CompletableDeferred<Outcome>? = null

    val isRinging: Boolean get() = pending?.isActive == true

    /** Rings until answered, declined or [timeoutMs] passes. Call from a foreground service. */
    suspend fun ring(context: Context, timeoutMs: Long = 60_000, reason: String? = null, title: String? = null): Outcome {
        val app = context.applicationContext
        pending?.complete(Outcome.DECLINED)
        val d = CompletableDeferred<Outcome>()
        pending = d
        postCallNotification(app, reason, title)
        startSound(app)
        val r = withTimeoutOrNull(timeoutMs) { d.await() } ?: Outcome.MISSED
        stopSound()
        cancel(app, NOTIF_ID)
        if (r == Outcome.MISSED) postMissed(app, reason)
        pending = null
        return r
    }

    /** Called by the call screen when the user answers. */
    fun answered(context: Context) {
        stopSound()
        cancel(context, NOTIF_ID)
        cancel(context, MISSED_ID)
        pending?.complete(Outcome.ANSWERED)
    }

    fun declined(context: Context) {
        stopSound()
        cancel(context, NOTIF_ID)
        pending?.complete(Outcome.DECLINED)
    }

    private fun startSound(context: Context) {
        stopSound()
        try {
            val uri = RingtoneManager.getActualDefaultRingtoneUri(context, RingtoneManager.TYPE_RINGTONE)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            player = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                setDataSource(context, uri)
                isLooping = true
                prepare()
                start()
            }
        } catch (_: Exception) {
            player = null
        }
        try {
            val v = if (Build.VERSION.SDK_INT >= 31) context.getSystemService(VibratorManager::class.java).defaultVibrator
            else @Suppress("DEPRECATION") context.getSystemService(Vibrator::class.java)
            v?.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 800, 700), 0))
            vibrator = v
        } catch (_: Exception) {}
    }

    fun stopSound() {
        try { player?.stop() } catch (_: Exception) {}
        try { player?.release() } catch (_: Exception) {}
        player = null
        try { vibrator?.cancel() } catch (_: Exception) {}
        vibrator = null
    }

    private fun cancel(context: Context, id: Int) {
        context.getSystemService(NotificationManager::class.java).cancel(id)
    }

    private fun callScreen(context: Context, answer: Boolean, code: Int): PendingIntent =
        PendingIntent.getActivity(
            context, code,
            Intent(context, CallActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(CallActivity.EXTRA_ANSWER, answer),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun postCallNotification(context: Context, reason: String?, title: String?) {
        val s = Store.settings.value
        val caller = Person.Builder().setName(s.assistantName).setImportant(true).build()
        val decline = PendingIntent.getBroadcast(
            context, 41, Intent(context, CallActionReceiver::class.java).setAction(ACTION_DECLINE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val n = NotificationCompat.Builder(context, BrahmaApp.CH_CALL)
            .setSmallIcon(R.drawable.ic_stat_brahma)
            .setContentTitle("${s.assistantName} is calling")
            .setContentText(reason?.let { "Problem: $it" } ?: title ?: if (s.dailyVideo) "Your schedule and today's video" else "Your morning briefing")
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .addPerson(caller)
            .setOngoing(true)
            .setAutoCancel(false)
            .setColor(0xFFFFBE1A.toInt())
            .setFullScreenIntent(callScreen(context, false, 42), true)
            .setContentIntent(callScreen(context, false, 43))
            .addAction(0, "Decline", decline)
            .addAction(0, "Answer", callScreen(context, true, 44))
            .build()
        try { context.getSystemService(NotificationManager::class.java).notify(NOTIF_ID, n) } catch (_: SecurityException) {}
    }

    private fun postMissed(context: Context, reason: String?) {
        val s = Store.settings.value
        val n = NotificationCompat.Builder(context, BrahmaApp.CH_REMINDER)
            .setSmallIcon(R.drawable.ic_stat_brahma)
            .setContentTitle("Missed call from ${s.assistantName}")
            .setContentText(reason?.let { "Problem: $it. Tap to call back." } ?: "Tap to call back: schedule${if (s.dailyVideo) " and today's video" else ""}")
            .setCategory("missed_call")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(callScreen(context, true, 45))
            .setAutoCancel(true)
            .setColor(0xFFFFBE1A.toInt())
            .build()
        try { context.getSystemService(NotificationManager::class.java).notify(MISSED_ID, n) } catch (_: SecurityException) {}
    }
}

class CallActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == CallRinger.ACTION_DECLINE) CallRinger.declined(context)
    }
}
