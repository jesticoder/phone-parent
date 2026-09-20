package com.phoneparent.policy

import java.time.Duration
import java.time.Instant

/**
 * Owns the whole policy: default-deny over every launchable package, time-boxed grants on top
 * of a whitelist, and expiry that re-suspends. All methods are blocking and expected to run off
 * the main thread (callers serialize through a single background executor — see
 * PhoneParentApplication) since grant/suspend operations must not interleave.
 *
 * The one invariant everything else here serves: whatever [GrantStore] says is true right now
 * must be made true of actual suspend state before this call returns. A crash between "decided"
 * and "applied" is recovered by the next [reconcile] call (app start, boot, or alarm fire)
 * re-deriving the same decision from persisted state — there is no separate transition log to
 * get out of sync.
 */
class PolicyEngine(
    private val packageEnumerator: PackageEnumerator,
    private val whitelistResolver: WhitelistResolver,
    private val configuredWhitelistStore: ConfiguredWhitelistStore,
    private val grantStore: GrantStore,
    private val suspendController: SuspendController,
    private val expiryScheduler: ExpiryScheduler,
    private val clock: () -> Instant = { Instant.now() },
    /** Kept as an injectable callback (rather than calling android.util.Log directly) so this
     *  class has no Android framework dependency and stays testable with plain JUnit. */
    private val onError: (String, Throwable) -> Unit = { _, _ -> }
) {

    /**
     * Makes actual suspend state match policy: expires anything past its window, computes the
     * default-deny decision, applies it, and re-arms alarms for everything still active. Safe
     * to call repeatedly (app start, BOOT_COMPLETED, after grant/revoke, after an alarm fires).
     *
     * Fails shut: if the grant store or configured whitelist can't be read, this falls back to
     * the dynamic whitelist only (no grants honored) rather than leaving the previous, possibly
     * wrong, suspend state in place.
     */
    fun reconcile() {
        val now = clock()
        val launchable = packageEnumerator.launchablePackages()
        val dynamicWhitelist = whitelistResolver.resolve()

        val (configuredWhitelist, activeGrants) = try {
            val grants = grantStore.activeGrants()
            val stillActive = grants.filter { it.isActiveAt(now) }
            val justExpired = grants.filter { it.status == GrantStatus.ACTIVE && !it.isActiveAt(now) }
            justExpired.map { it.batchId }.distinct().forEach { batchId ->
                grantStore.markExpired(batchId, now)
                expiryScheduler.cancel(batchId)
            }
            configuredWhitelistStore.get() to stillActive
        } catch (e: PolicyStoreCorruptException) {
            onError("Policy store unreadable, failing shut to static whitelist only", e)
            emptySet<String>() to emptyList()
        }

        val decision = PolicyDecider.decide(
            launchablePackages = launchable,
            dynamicWhitelist = dynamicWhitelist,
            configuredWhitelist = configuredWhitelist,
            activeGrantPackages = activeGrants.map { it.packageName }.toSet()
        )

        suspendController.suspend(decision.suspended)
        suspendController.unsuspend(decision.allowed)

        activeGrants.groupBy({ it.batchId }, { it.expiresAt }).forEach { (batchId, expiries) ->
            expiryScheduler.arm(batchId, expiries.first())
        }
    }

    /** Grants [packages] for [duration] with [reason] recorded, then reconciles suspend state. */
    fun grant(packages: Set<String>, duration: Duration, reason: String): String {
        require(packages.isNotEmpty()) { "grant requires at least one package" }
        require(!duration.isNegative && !duration.isZero) { "grant duration must be positive" }
        val now = clock()
        val batchId = grantStore.addGrant(packages, reason, now, now.plus(duration))
        reconcile()
        return batchId
    }

    /** Ends a grant early. Reconciliation re-suspends its packages unless another grant covers them. */
    fun revoke(batchId: String) {
        grantStore.revoke(batchId, clock())
        expiryScheduler.cancel(batchId)
        reconcile()
    }

    /** Called by [com.phoneparent.receivers.ExpiryReceiver] when an alarm fires. */
    fun onExpiry(batchId: String) {
        grantStore.markExpired(batchId, clock())
        reconcile()
    }

    /** Read-only snapshot of grants active right now, for display (e.g. the debug screen). */
    fun activeGrantsSnapshot(): List<Grant> = try {
        val now = clock()
        grantStore.activeGrants().filter { it.isActiveAt(now) }
    } catch (e: PolicyStoreCorruptException) {
        onError("Policy store unreadable while reading grants snapshot", e)
        emptyList()
    }
}
