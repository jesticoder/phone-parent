package com.phoneparent.policy

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import java.time.Instant

/**
 * Arms/cancels the wake-up that re-suspends a grant's packages when it ends. A missed or late
 * firing (process dead, device off) is never treated as an extension: PolicyEngine's
 * reconciliation on start/boot re-suspends anything already past its expiresAt regardless of
 * whether the alarm ever fired, so this scheduler only needs to be a best-effort nudge, not the
 * sole source of truth.
 */
interface ExpiryScheduler {
    fun arm(batchId: String, expiresAt: Instant)
    fun cancel(batchId: String)

    /** Arms a one-shot wake-up at [at] that re-runs reconciliation, used when a pass could not
     *  complete (e.g. the whitelist was unresolvable) so the retry is bounded rather than
     *  waiting for an unrelated trigger. */
    fun armRetry(at: Instant)
}

class AlarmManagerExpiryScheduler(
    private val context: Context,
    private val alarmManager: AlarmManager = context.getSystemService(AlarmManager::class.java)
) : ExpiryScheduler {

    override fun arm(batchId: String, expiresAt: Instant) {
        val pendingIntent = pendingIntentFor(batchId)
        // Exact + allow-while-idle: a grant's expiry must fire even under Doze, and "close
        // enough" would violate the "never extend" guarantee this mechanism exists for.
        alarmManager.setExactAndAllowWhileIdle(
            AlarmManager.RTC_WAKEUP,
            expiresAt.toEpochMilli(),
            pendingIntent
        )
    }

    override fun cancel(batchId: String) {
        alarmManager.cancel(pendingIntentFor(batchId))
    }

    override fun armRetry(at: Instant) {
        alarmManager.setExactAndAllowWhileIdle(
            AlarmManager.RTC_WAKEUP,
            at.toEpochMilli(),
            retryPendingIntent()
        )
    }

    private fun retryPendingIntent(): PendingIntent {
        val intent = Intent(context, com.phoneparent.receivers.ExpiryReceiver::class.java)
            .setAction(com.phoneparent.receivers.ExpiryReceiver.ACTION_RETRY)
        return PendingIntent.getBroadcast(
            context,
            RETRY_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun pendingIntentFor(batchId: String): PendingIntent {
        val intent = Intent(context, com.phoneparent.receivers.ExpiryReceiver::class.java)
        return PendingIntent.getBroadcast(
            context,
            batchId.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private companion object {
        const val RETRY_REQUEST_CODE = 0
    }
}
