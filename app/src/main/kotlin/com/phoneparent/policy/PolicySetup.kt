package com.phoneparent.policy

import java.time.Instant

/**
 * How the never-blocked list is governed after setup, chosen once at first-run setup.
 */
enum class OperatingMode {
    /** The list is fixed at setup: nothing can be added to it afterwards, so a tempting app
     *  can't simply be whitelisted mid-session. Removing a non-pinned entry (making the list
     *  stricter) is still allowed. */
    COMMITMENT,

    /** The agent steers access dynamically by the user's [PolicySetup.goals]: from phase 4 its
     *  system prompt carries those goals and it negotiates time-boxed grants against them
     *  (commitment-mode negotiations get no goals and are told to be strict). The stored list
     *  itself still can't be added to — every agent grant is time-boxed, never a permanent
     *  addition. Behaviour-based re-blocks of those grants come from the monitor
     *  (`com.phoneparent.monitor`), once the user enables its accessibility service. */
    FLEXIBLE
}

/**
 * One never-blocked package. [pinned] entries (the dialer, Settings, and this app) are
 * permanently unremovable: they are what keeps the phone usable and recoverable, so no edit
 * path may drop them — see [ListEditGate].
 */
data class NeverBlockedEntry(
    val packageName: String,
    val pinned: Boolean
)

/**
 * The persisted result of first-run setup, and the single source of truth for what is never
 * blocked. Nothing about it is re-derived from the device afterwards: a later change of default
 * dialer/SMS app or a newly installed intent handler does not alter this list.
 */
data class PolicySetup(
    val mode: OperatingMode,
    /** The user's goals for [OperatingMode.FLEXIBLE], as the plain-text goals document they
     *  confirmed in onboarding (see `com.phoneparent.onboarding.GoalsDocument`; older setups hold
     *  free text); null in [OperatingMode.COMMITMENT]. */
    val goals: String?,
    val entries: Set<NeverBlockedEntry>,
    val completedAt: Instant
) {
    val neverBlocked: Set<String> get() = entries.mapTo(mutableSetOf()) { it.packageName }
}

/**
 * Decides which edits to a stored list are allowed. Pure, so the gate is exercised directly
 * by unit tests.
 *
 * Adding is refused in both modes: [OperatingMode.COMMITMENT] by design, and
 * [OperatingMode.FLEXIBLE] because its agent steers by time-boxed grants, never permanent
 * additions to the list. Removing a pinned entry is always refused; removing
 * any other entry only makes the policy stricter, so it is allowed.
 */
object ListEditGate {
    fun canAdd(setup: PolicySetup): Boolean = when (setup.mode) {
        OperatingMode.COMMITMENT -> false
        OperatingMode.FLEXIBLE -> false
    }

    fun canRemove(setup: PolicySetup, packageName: String): Boolean {
        val entry = setup.entries.firstOrNull { it.packageName == packageName } ?: return false
        return !entry.pinned
    }
}

/** Thrown when an edit to the never-blocked list is refused by [ListEditGate] or setup rules. */
class ListEditRefusedException(message: String) : Exception(message)
