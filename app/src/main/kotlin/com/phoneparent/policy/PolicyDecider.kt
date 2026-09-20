package com.phoneparent.policy

/** What the system state should be, computed from policy inputs. Never suspends the app itself. */
data class PolicyDecision(
    val allowed: Set<String>,
    val suspended: Set<String>
)

/**
 * Pure default-deny decision function: no Android APIs, no I/O, no clock reads. Every input
 * is a plain [Set]/[String] the caller already resolved, so this is trivially unit-testable.
 *
 * A package is allowed iff it's in the whitelist (dynamic + configured) or has an active grant.
 * Everything else launchable is suspended. This is the single place default-deny is decided;
 * callers must not suspend/unsuspend anything the decision didn't name.
 */
object PolicyDecider {
    fun decide(
        launchablePackages: Set<String>,
        dynamicWhitelist: Set<String>,
        configuredWhitelist: Set<String>,
        activeGrantPackages: Set<String>
    ): PolicyDecision {
        val whitelist = dynamicWhitelist + configuredWhitelist
        val allowed = launchablePackages.filter { it in whitelist || it in activeGrantPackages }.toSet()
        val suspended = launchablePackages - allowed
        return PolicyDecision(allowed = allowed, suspended = suspended)
    }
}
