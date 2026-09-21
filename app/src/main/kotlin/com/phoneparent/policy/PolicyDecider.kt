package com.phoneparent.policy

/** What the system state should be, computed from policy inputs. */
data class PolicyDecision(
    val allowed: Set<String>,
    val suspended: Set<String>
)

/**
 * Pure default-deny decision function: no Android APIs, no I/O, no clock reads. Every input
 * is a plain [Set] the caller already read, so this is trivially unit-testable.
 *
 * A package is allowed iff it's on the stored never-blocked list or has an active grant.
 * Everything else launchable is suspended. This is the single place default-deny is decided;
 * callers must not suspend/unsuspend anything the decision didn't name.
 */
object PolicyDecider {
    fun decide(
        launchablePackages: Set<String>,
        neverBlocked: Set<String>,
        activeGrantPackages: Set<String>
    ): PolicyDecision {
        val allowed = launchablePackages.filter { it in neverBlocked || it in activeGrantPackages }.toSet()
        val suspended = launchablePackages - allowed
        return PolicyDecision(allowed = allowed, suspended = suspended)
    }
}
