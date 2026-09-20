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
     *
     * The two halves fail independently. Re-suspending the packages whose access just ended —
     * a grant that expired, or one [revoke] just ended early — needs no whitelist at all, since
     * those packages are known exactly from the rows involved, so it always runs to completion
     * first: access must never outlive its window while the product reports otherwise.
     * Deciding what stays *allowed* does need the whitelist, and acting on a partial
     * never-blocked set could suspend Settings and lock the owner out, so an unresolvable
     * whitelist skips that half, leaves the rest of the applied policy alone, and arms a bounded
     * retry so the full pass isn't deferred until some unrelated trigger.
     */
    fun reconcile() = reconcile(emptySet())

    private fun reconcile(justRevoked: Set<String>) {
        val now = clock()
        val state = consumeExpiries(now)
        val stillGranted = state.activeGrants.map { it.packageName }.toSet()
        suspendController.suspend(state.expiredPackages + (justRevoked - stillGranted))

        val dynamicWhitelist = try {
            whitelistResolver.resolve()
        } catch (e: WhitelistUnresolvableException) {
            expiryScheduler.armRetry(now.plus(RECONCILE_RETRY_DELAY))
            onError("Whitelist unresolvable, expiries applied and retry armed", e)
            return
        }

        val decision = PolicyDecider.decide(
            launchablePackages = packageEnumerator.launchablePackages(),
            dynamicWhitelist = dynamicWhitelist,
            configuredWhitelist = state.configuredWhitelist,
            activeGrantPackages = stillGranted
        )

        suspendController.suspend(decision.suspended)
        suspendController.unsuspend(decision.allowed)

        state.activeGrants.groupBy({ it.batchId }, { it.expiresAt }).forEach { (batchId, expiries) ->
            expiryScheduler.arm(batchId, expiries.first())
        }
    }

    private class GrantState(
        val configuredWhitelist: Set<String>,
        val activeGrants: List<Grant>,
        val expiredPackages: Set<String>
    )

    private fun consumeExpiries(now: Instant): GrantState {
        val grants = try {
            grantStore.activeGrants()
        } catch (e: PolicyStoreCorruptException) {
            onError("Policy store unreadable, failing shut to static whitelist only", e)
            return GrantState(emptySet(), emptyList(), emptySet())
        }

        val stillActive = grants.filter { it.isActiveAt(now) }
        val justExpired = grants.filter { it.status == GrantStatus.ACTIVE && !it.isActiveAt(now) }
        val expiredPackages =
            justExpired.map { it.packageName }.toSet() - stillActive.map { it.packageName }.toSet()

        justExpired.map { it.batchId }.distinct().forEach { batchId ->
            grantStore.markExpired(batchId, now)
            expiryScheduler.cancel(batchId)
        }

        val configuredWhitelist = try {
            configuredWhitelistStore.get()
        } catch (e: PolicyStoreCorruptException) {
            onError("Configured whitelist unreadable, failing shut to dynamic whitelist only", e)
            return GrantState(emptySet(), emptyList(), expiredPackages)
        }

        return GrantState(configuredWhitelist, stillActive, expiredPackages)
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
        val now = clock()
        val revokedPackages = try {
            grantStore.activeGrants().filter { it.batchId == batchId }.map { it.packageName }.toSet()
        } catch (e: PolicyStoreCorruptException) {
            onError("Policy store unreadable while revoking", e)
            emptySet()
        }
        grantStore.revoke(batchId, now)
        expiryScheduler.cancel(batchId)
        reconcile(revokedPackages)
    }

    /**
     * Adds a package to the banking/2FA whitelist and reconciles so it stops being suspended.
     * PLAN.md names banking/2FA as never-blocked, but there's no default-app API to resolve it
     * against, so it's entered by hand (debug screen today, parent UI later).
     */
    fun addConfiguredWhitelistPackage(packageName: String) {
        require(packageName.isNotBlank()) { "package name must not be blank" }
        configuredWhitelistStore.add(packageName)
        reconcile()
    }

    /** Removes a package from the banking/2FA whitelist; reconciliation re-suspends it. */
    fun removeConfiguredWhitelistPackage(packageName: String) {
        require(packageName.isNotBlank()) { "package name must not be blank" }
        configuredWhitelistStore.remove(packageName)
        reconcile()
    }

    /** Read-only snapshot of the configured whitelist, for display. */
    fun configuredWhitelistSnapshot(): Set<String> = try {
        configuredWhitelistStore.get()
    } catch (e: PolicyStoreCorruptException) {
        onError("Configured whitelist unreadable while reading snapshot", e)
        emptySet()
    }

    /** Read-only snapshot of grants active right now, for display (e.g. the debug screen). */
    fun activeGrantsSnapshot(): List<Grant> = try {
        val now = clock()
        grantStore.activeGrants().filter { it.isActiveAt(now) }
    } catch (e: PolicyStoreCorruptException) {
        onError("Policy store unreadable while reading grants snapshot", e)
        emptyList()
    }

    private companion object {
        val RECONCILE_RETRY_DELAY: Duration = Duration.ofMinutes(5)
    }
}
