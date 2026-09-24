package com.phoneparent.policy

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import java.time.Duration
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
}

/**
 * [clock] must be the same effective clock PolicyEngine stamps `expiresAt` with
 * ([MonotonicClock.now]). The alarm is armed on the elapsed-realtime timeline as "that much time
 * from now", not as an RTC wall-clock instant: a wall clock wound behind the effective clock
 * would otherwise defer an RTC alarm by exactly the rollback.
 */
class AlarmManagerExpiryScheduler(
    private val context: Context,
    private val clock: () -> Instant,
    private val alarmManager: AlarmManager = context.getSystemService(AlarmManager::class.java)
) : ExpiryScheduler {

    override fun arm(batchId: String, expiresAt: Instant) {
        val pendingIntent = pendingIntentFor(batchId)
        val delayMillis = Duration.between(clock(), expiresAt).toMillis().coerceAtLeast(0)
        // Exact + allow-while-idle: a grant's expiry must fire even under Doze, and "close
        // enough" would violate the "never extend" guarantee this mechanism exists for.
        alarmManager.setExactAndAllowWhileIdle(
            AlarmManager.ELAPSED_REALTIME_WAKEUP,
            SystemClock.elapsedRealtime() + delayMillis,
            pendingIntent
        )
    }

    override fun cancel(batchId: String) {
        alarmManager.cancel(pendingIntentFor(batchId))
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
}
