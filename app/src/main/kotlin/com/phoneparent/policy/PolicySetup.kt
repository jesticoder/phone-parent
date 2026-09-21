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

    /** The list is meant to be managed by the agent (negotiated additions, behaviour-based
     *  re-blocks). That dynamic behaviour is a later phase; until it exists this mode stores the
     *  user's [PolicySetup.goals] and otherwise behaves exactly like [COMMITMENT] at runtime. */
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
    /** The user's stated goals/mindset, captured for [OperatingMode.FLEXIBLE]; null in
     *  [OperatingMode.COMMITMENT]. */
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
 * [OperatingMode.FLEXIBLE] because its agent-managed additions don't exist yet and it must
 * behave like the fixed list until they do. Removing a pinned entry is always refused; removing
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
