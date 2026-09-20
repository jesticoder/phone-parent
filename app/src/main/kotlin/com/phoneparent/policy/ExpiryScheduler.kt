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

    /** Re-arms every currently active batch, e.g. after BOOT_COMPLETED. */
    fun rearmAll(batches: Map<String, Instant>) {
        batches.forEach { (batchId, expiresAt) -> arm(batchId, expiresAt) }
    }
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

    private fun pendingIntentFor(batchId: String): PendingIntent {
        val intent = Intent(context, com.phoneparent.receivers.ExpiryReceiver::class.java)
            .putExtra(com.phoneparent.receivers.ExpiryReceiver.EXTRA_BATCH_ID, batchId)
        return PendingIntent.getBroadcast(
            context,
            batchId.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}
