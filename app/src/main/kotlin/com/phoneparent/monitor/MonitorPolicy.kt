package com.phoneparent.monitor

import com.phoneparent.agent.AppLabeler
import com.phoneparent.agent.GrantLog
import com.phoneparent.agent.LogEntry
import com.phoneparent.agent.LogKind
import com.phoneparent.agent.PolicyRunner
import com.phoneparent.policy.PolicyEngine
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

/**
 * Everything the monitor reads from or does to the policy, through the same seams the agent uses:
 * the monitored set comes from [PolicyEngine]'s own snapshots, and a re-block is
 * [PolicyEngine.revoke] on the policy thread — so reconciliation, expiry, and the `grants` table
 * stay the single source of truth, and a re-blocked app is suspended exactly like an agent revoke.
 * Drift events go into the agent's [GrantLog], so the agent sees them as context in later requests.
 */
class MonitorPolicy(
    private val policyEngine: PolicyEngine,
    private val purposes: GrantPurposeStore,
    private val policy: PolicyRunner,
    private val log: GrantLog,
    private val labeler: AppLabeler,
    private val selfPackage: String,
    private val isEmergencyUnlocked: () -> Boolean,
    private val clock: () -> Instant = { Instant.now() },
    private val zone: () -> ZoneId = { ZoneId.systemDefault() },
    private val onError: (String, Throwable) -> Unit = { _, _ -> },
    private val newId: () -> String = { "monitor-${UUID.randomUUID()}" }
) {

    /** The monitored set right now; [MonitorScope.EMPTY] if the stores can't be read (monitoring off, never a block). */
    fun readScope(): MonitorScope = try {
        policy.run {
            val grants = policyEngine.activeGrantsSnapshot()
            MonitorScope.compute(
                setup = policyEngine.setupSnapshot(),
                activeGrants = grants,
                scrollingExpectedBatches = purposes.scrollingExpected(grants.map { it.batchId }.distinct()),
                selfPackage = selfPackage,
                emergencyUnlocked = isEmergencyUnlocked(),
                now = clock()
            )
        }
    } catch (e: Exception) {
        onError("Reading the monitored set failed; monitoring nothing until the next read", e)
        MonitorScope.EMPTY
    }

    fun label(packageName: String): String = labeler.label(packageName)

    /** Logs [drift] as the agent will see it. */
    fun recordNudge(drift: Drift) {
        val app = drift.app
        val why = when (drift.cause) {
            DriftCause.SCROLLING -> "sustained scrolling, which its grant for \"${app.reason}\" didn't expect"
            DriftCause.OFF_GOAL -> "screen judged off the user's goals and the grant's purpose \"${app.reason}\"" +
                (drift.activity?.let { " (looked like: $it)" } ?: "")
        }
        append(
            LogKind.DRIFT,
            "${label(app.packageName)} (grant_id=${app.batchIds.sorted().joinToString()}): $why; " +
                "nudged, re-block at ${formatTime(drift.reblockAt)} unless appealed",
            app.batchIds.minOrNull()
        )
    }

    /**
     * Re-blocks [drift]'s app by revoking every still-active grant batch covering it. Returns false
     * if none was left (it expired or the agent revoked it meanwhile); nothing is logged then.
     */
    fun reblock(drift: Drift): Boolean {
        val revoked = policy.run {
            val live = policyEngine.activeGrantsSnapshot().map { it.batchId }.toSet()
            drift.app.batchIds.filter { it in live }.onEach(policyEngine::revoke)
        }
        if (revoked.isEmpty()) return false
        val cause = when (drift.cause) {
            DriftCause.SCROLLING -> "scrolling"
            DriftCause.OFF_GOAL -> "off-goal screen"
        }
        append(
            LogKind.REBLOCKED,
            "${label(drift.app.packageName)} re-blocked after drift ($cause); grant_id=${revoked.sorted().joinToString()} revoked",
            revoked.minOrNull()
        )
        return true
    }

    /** What the nudge says. */
    fun nudgeText(drift: Drift): String {
        val app = label(drift.app.packageName)
        val what = when (drift.cause) {
            DriftCause.SCROLLING -> "All this scrolling in $app"
            DriftCause.OFF_GOAL -> "What's on screen in $app"
        }
        return "$what doesn't look like what it was opened for (\"${drift.app.reason}\"). " +
            "It will be blocked again at ${formatTime(drift.reblockAt)}. Wrap up, or appeal if I've got it wrong."
    }

    /** The chat text an appeal starts from: the drift context, ready for the user's side of it. */
    fun appealPrompt(drift: Drift): String {
        val app = label(drift.app.packageName)
        val what = when (drift.cause) {
            DriftCause.SCROLLING -> "scrolling"
            DriftCause.OFF_GOAL -> "the screen not fitting my goals"
        }
        return "Appeal: you flagged $app for $what (grant for \"${drift.app.reason}\"). My side: "
    }

    private fun append(kind: LogKind, text: String, batchId: String?) {
        try {
            log.append(LogEntry(clock(), newId(), kind, text, batchId))
        } catch (e: Exception) {
            onError("Logging a drift event failed", e)
        }
    }

    private fun formatTime(at: Instant): String = at.atZone(zone()).format(TIME)

    private companion object {
        val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
    }
}
