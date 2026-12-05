package com.brahma.echo

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import com.brahma.echo.data.Store
import com.brahma.echo.schedule.Scheduler
import com.brahma.echo.voice.Speaker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers

class BrahmaApp : Application() {
    override fun onCreate() {
        super.onCreate()
        instance = this
        Store.init(this)
        Store.pruneOldDoneTasks()
        Store.pruneOldEvents()
        createChannels(this)
        Speaker.init(this)
        Store.onScheduleChanged = { Scheduler.rescheduleAll(this) }
        Scheduler.rescheduleAll(this)
    }

    companion object {
        lateinit var instance: BrahmaApp
            private set

        /** App-wide scope for work that must outlive a screen (agent runs, briefings). */
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        const val CH_AGENT = "brahma_agent"
        const val CH_BRIEFING = "brahma_briefing"
        const val CH_REMINDER = "brahma_reminder"
        const val CH_CALL = "brahma_call"

        fun createChannels(context: Context) {
            val nm = context.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(CH_AGENT, "Brahma working", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Shown while Brahma is doing a task for you"
                }
            )
            nm.createNotificationChannel(
                NotificationChannel(CH_BRIEFING, "Daily briefings", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    description = "Morning briefing and evening progress review"
                }
            )
            nm.createNotificationChannel(
                NotificationChannel(CH_CALL, "Calls from Brahma", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "Brahma's daily call (it plays your ringtone itself)"
                    setSound(null, null)
                    enableVibration(false)
                    lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
                }
            )
            nm.createNotificationChannel(
                NotificationChannel(CH_REMINDER, "Reminders", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "Reminders and upcoming events"
                    enableVibration(true)
                }
            )
        }
    }
}
