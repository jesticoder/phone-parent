package com.phoneparent.monitor

import com.phoneparent.policy.Grant
import com.phoneparent.policy.OperatingMode
import com.phoneparent.policy.PolicySetup
import java.time.Instant

/**
 * One app the monitor watches: a package with a live grant. [batchIds] are every active grant
 * batch covering it — a re-block revokes all of them, or the app would stay open under another.
 */
data class MonitoredApp(
    val packageName: String,
    val batchIds: Set<String>,
    /** The stated purpose of the grant (the newest one, if several cover the app). */
    val reason: String,
    /** The agent marked scrolling as part of the purpose (reading, browsing a shop), so a run of
     *  scrolling is not drift here. Passive dwell still escalates to vision. */
    val scrollingExpected: Boolean,
    val expiresAt: Instant
)

/** Everything the monitor may watch right now, plus the user's goals for the vision check. */
data class MonitorScope(val apps: Map<String, MonitoredApp>, val goals: String?) {

    val isEmpty: Boolean get() = apps.isEmpty()

    companion object {
        val EMPTY = MonitorScope(emptyMap(), null)

        /**
         * The monitored set, decided purely from persisted policy. Empty unless setup is done in
         * [OperatingMode.FLEXIBLE] and the emergency unlock hasn't been used. Only packages under a
         * live grant are in it — never a never-blocked package (those have no grant purpose to
         * drift from) and never this app itself.
         */
        fun compute(
            setup: PolicySetup?,
            activeGrants: List<Grant>,
            scrollingExpectedBatches: Set<String>,
            selfPackage: String,
            emergencyUnlocked: Boolean,
            now: Instant
        ): MonitorScope {
            if (setup == null || setup.mode != OperatingMode.FLEXIBLE || emergencyUnlocked) return EMPTY
            val apps = activeGrants
                .filter { it.isActiveAt(now) }
                .filter { it.packageName != selfPackage && it.packageName !in setup.neverBlocked }
                .groupBy { it.packageName }
                .mapValues { (packageName, grants) ->
                    val newest = grants.maxBy { it.grantedAt }
                    MonitoredApp(
                        packageName = packageName,
                        batchIds = grants.mapTo(mutableSetOf()) { it.batchId },
                        reason = newest.reason,
                        scrollingExpected = grants.any { it.batchId in scrollingExpectedBatches },
                        expiresAt = grants.maxOf { it.expiresAt }
                    )
                }
            return MonitorScope(apps, setup.goals)
        }
    }
}

/**
 * What the agent said about a grant's purpose that the monitor needs: whether scrolling is part of
 * it. Written by the `grant_apps` tool, keyed by grant batch; a batch with no row (a hand grant
 * from the adb-only debug screen) doesn't expect scrolling. Blocking calls, off the main thread.
 */
interface GrantPurposeStore {
    fun save(batchId: String, scrollingExpected: Boolean)

    /** Which of [batchIds] were granted with scrolling expected. */
    fun scrollingExpected(batchIds: Collection<String>): Set<String>

    companion object {
        /** Remembers nothing: every grant is treated as not expecting scrolling. */
        val NONE = object : GrantPurposeStore {
            override fun save(batchId: String, scrollingExpected: Boolean) = Unit
            override fun scrollingExpected(batchIds: Collection<String>): Set<String> = emptySet()
        }
    }
}
