package com.phoneparent.agent

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Process
import java.time.Duration
import java.time.Instant

/**
 * On-device usage summary. Only these aggregates ever reach the agent's context — the raw event
 * stream (which app, when, for how long each time) stays on the phone, per PLAN.md's privacy table.
 */
data class UsageSummary(
    /** Foreground time per package since [windowStart]. */
    val foregroundByPackage: Map<String, Duration>,
    val unlocksToday: Int,
    val unlocksLastHour: Int
)

/** Seam over [UsageStatsManager]. Returns null when usage access hasn't been granted. */
interface UsageSource {
    fun summary(windowStart: Instant, now: Instant): UsageSummary?
}

/** One usage event, reduced to what [UsageAggregator] needs. */
data class UsageEvent(val at: Instant, val type: Type, val packageName: String) {
    enum class Type { RESUMED, PAUSED, UNLOCKED }
}

/** Pure reduction of [UsageEvent]s to a [UsageSummary], so the arithmetic is unit-testable. */
object UsageAggregator {
    fun aggregate(events: List<UsageEvent>, windowStart: Instant, now: Instant): UsageSummary {
        val foreground = mutableMapOf<String, Duration>()
        val resumedAt = mutableMapOf<String, Instant>()
        var unlocksToday = 0
        var unlocksLastHour = 0
        val hourAgo = now.minus(Duration.ofHours(1))

        fun close(pkg: String, at: Instant) {
            val start = resumedAt.remove(pkg) ?: return
            val from = if (start.isBefore(windowStart)) windowStart else start
            if (at.isAfter(from)) foreground.merge(pkg, Duration.between(from, at), Duration::plus)
        }

        for (event in events.sortedBy { it.at }) {
            when (event.type) {
                UsageEvent.Type.RESUMED -> resumedAt.putIfAbsent(event.packageName, event.at)
                UsageEvent.Type.PAUSED -> close(event.packageName, event.at)
                UsageEvent.Type.UNLOCKED -> {
                    if (!event.at.isBefore(windowStart)) unlocksToday++
                    if (!event.at.isBefore(hourAgo)) unlocksLastHour++
                }
            }
        }
        // Still in the foreground right now: count up to now.
        resumedAt.keys.toList().forEach { close(it, now) }

        return UsageSummary(foreground, unlocksToday, unlocksLastHour)
    }
}

/**
 * Reads [UsageStatsManager] events. Needs the usage-access special permission (a one-time
 * approval in Settings, see PLAN.md); without it this returns null and the agent is told usage
 * is unknown rather than zero.
 */
class AndroidUsageSource(private val context: Context) : UsageSource {

    override fun summary(windowStart: Instant, now: Instant): UsageSummary? {
        if (!hasUsageAccess()) return null
        val usageStatsManager = context.getSystemService(UsageStatsManager::class.java) ?: return null
        val raw = usageStatsManager.queryEvents(windowStart.toEpochMilli(), now.toEpochMilli()) ?: return null
        val events = mutableListOf<UsageEvent>()
        val event = UsageEvents.Event()
        while (raw.hasNextEvent()) {
            raw.getNextEvent(event)
            val type = when (event.eventType) {
                UsageEvents.Event.ACTIVITY_RESUMED -> UsageEvent.Type.RESUMED
                UsageEvents.Event.ACTIVITY_PAUSED, UsageEvents.Event.ACTIVITY_STOPPED -> UsageEvent.Type.PAUSED
                UsageEvents.Event.KEYGUARD_HIDDEN -> UsageEvent.Type.UNLOCKED
                else -> null
            } ?: continue
            events += UsageEvent(Instant.ofEpochMilli(event.timeStamp), type, event.packageName)
        }
        return UsageAggregator.aggregate(events, windowStart, now)
    }

    /** Whether the one-time usage-access approval has been given in Settings. */
    fun hasUsageAccess(): Boolean {
        val appOps = context.getSystemService(AppOpsManager::class.java) ?: return false
        val mode = appOps.unsafeCheckOpNoThrow(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            Process.myUid(),
            context.packageName
        )
        return mode == AppOpsManager.MODE_ALLOWED
    }
}
