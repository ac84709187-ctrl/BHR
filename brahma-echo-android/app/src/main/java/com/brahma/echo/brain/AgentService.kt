package com.brahma.echo.brain

import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.brahma.echo.BrahmaApp
import com.brahma.echo.R
import com.brahma.echo.data.Store
import com.brahma.echo.ui.MainActivity

/** Keeps Brahma alive (and shows a Stop button) while it works inside other apps. */
class AgentService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            Agent.stop()
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            ServiceCompat.startForeground(this, NOTIF_ID, build(this, "Working…"), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } catch (e: Exception) {
            stopSelf()
        }
        return START_NOT_STICKY
    }

    companion object {
        private const val NOTIF_ID = 1001
        private const val ACTION_STOP = "com.brahma.echo.STOP_AGENT"

        fun start(context: Context) {
            try { ContextCompat.startForegroundService(context, Intent(context, AgentService::class.java)) } catch (_: Exception) {}
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, AgentService::class.java))
        }

        fun update(context: Context, text: String) {
            try { context.getSystemService(NotificationManager::class.java).notify(NOTIF_ID, build(context, text)) } catch (_: Exception) {}
        }

        private fun build(context: Context, text: String) =
            NotificationCompat.Builder(context, BrahmaApp.CH_AGENT)
                .setSmallIcon(R.drawable.ic_stat_brahma)
                .setContentTitle("${Store.settings.value.assistantName} is working")
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setColor(0xFFFFBE1A.toInt())
                .setContentIntent(
                    PendingIntent.getActivity(context, 1, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                )
                .addAction(0, "Stop", PendingIntent.getService(context, 2, Intent(context, AgentService::class.java).setAction(ACTION_STOP),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
                .build()
    }
}
