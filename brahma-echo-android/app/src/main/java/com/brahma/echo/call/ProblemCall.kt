package com.brahma.echo.call

import android.content.Context
import com.brahma.echo.automation.BrahmaAccessibilityService
import com.brahma.echo.data.Store
import com.brahma.echo.voice.Speaker
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/** "If anything goes wrong, call me": rings the user and tells them what broke. */
object ProblemCall {
    /** Why Brahma last called about a problem; kept if the call is missed so the call-back can explain. */
    @Volatile var pendingReason: String = ""

    /**
     * Rings the user about [reason] (or, if they're already on the call, brings the call screen up).
     * Speaks the reason once they answer. Call from a running foreground service (the agent's).
     */
    suspend fun ring(context: Context, reason: String): CallRinger.Outcome {
        val r = reason.trim().ifBlank { "something went wrong with today's task" }.take(300)
        if (CallSession.active.value) {
            bringCallToFront(context)
            return CallRinger.Outcome.ANSWERED
        }
        pendingReason = r
        val outcome = CallRinger.ring(context, reason = r)
        if (outcome == CallRinger.Outcome.ANSWERED) {
            pendingReason = ""
            val line = "Sorry to call. Something went wrong: $r. Tell me what to do: try again, change something, or skip it for today."
            Store.addChat("brahma", line)
            val done = CompletableDeferred<Unit>()
            Speaker.speak(line) { done.complete(Unit) }
            withTimeoutOrNull(60_000) { done.await() }
        }
        return outcome
    }

    fun bringCallToFront(context: Context) {
        val i = CallActivity.bringToFront(context)
        val svc = BrahmaAccessibilityService.instance
        if (svc == null || !svc.launch(i)) runCatching { context.startActivity(i) }
    }

    /** True while today's daily video is being made or published, so failures should ring the user. */
    fun videoInProgress(): Boolean =
        Store.settings.value.dailyVideo && Store.todayVideo().status in setOf("making", "ready", "approved")
}
