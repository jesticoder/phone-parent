package com.phoneparent.policy

import java.time.Duration
import java.time.Instant

/**
 * Owns the whole policy: default-deny over every launchable package, time-boxed grants on top
 * of the stored never-blocked list ([PolicySetup]), and expiry that re-suspends. All methods
 * are blocking and expected to run off the main thread (callers serialize through a single
 * background executor — see PhoneParentApplication) since grant/suspend operations must not
 * interleave.
 *
 * The one invariant everything else here serves: whatever the stores say is true right now
 * must be made true of actual suspend state before this call returns. A crash between "decided"
 * and "applied" is recovered by the next [reconcile] call (app start, boot, or alarm fire)
 * re-deriving the same decision from persisted state — there is no separate transition log to
 * get out of sync.
 */
class PolicyEngine(
    private val packageEnumerator: PackageEnumerator,
    private val setupStore: PolicySetupStore,
    private val grantStore: GrantStore,
    private val suspendController: SuspendController,
    private val expiryScheduler: ExpiryScheduler,
    private val clock: () -> Instant = { Instant.now() },
    /** True once the emergency unlock code (phase 6) has been entered successfully. A one-way
     *  escape hatch: while true, [reconcile] and [accessiblePackages] stop enforcing the stored
     *  list entirely and leave every launchable package unsuspended, the same "removes all
     *  restrictions" guarantee PLAN.md's verification names. The Android-side restriction clear
     *  (`UserRestrictions.clear`) lives outside this class, alongside the code verification and
     *  rate-limiting (see `EmergencyUnlockGate`) — this seam only needs the resulting boolean. */
    private val isEmergencyUnlocked: () -> Boolean = { false },
    /** Kept as an injectable callback (rather than calling android.util.Log directly) so this
     *  class has no Android framework dependency and stays testable with plain JUnit. */
    private val onError: (String, Throwable) -> Unit = { _, _ -> }
) {

    /**
     * Makes actual suspend state match policy: expires anything past its window, computes the
     * default-deny decision over the stored never-blocked list plus active grants, applies it,
     * and re-arms alarms for everything still active. Safe to call repeatedly (app start,
     * BOOT_COMPLETED, after grant/revoke/setup, after an alarm fires).
     *
     * Before first-run setup completes there is no list to enforce, so nothing beyond ending
     * access is applied — suspending against an empty list would suspend the dialer.
     *
     * Re-suspending the packages whose access just ended (a grant that expired, or one [revoke]
     * just ended early) needs nothing but the grant rows involved, so it always runs first:
     * access must never outlive its window. If the grant store is unreadable, no grants are
     * honoured (fail shut to the stored list). If the stored list itself is unreadable, the rest
     * of the applied policy is left as it is rather than decided from nothing.
     */
    fun reconcile() = reconcile(emptySet())

    private fun reconcile(justRevoked: Set<String>) {
        val now = clock()
        val grants = consumeExpiries(now)
        val stillGranted = grants.active.map { it.packageName }.toSet()
        suspendController.suspend(grants.expiredPackages + (justRevoked - stillGranted))

        val setup = try {
            setupStore.load()
        } catch (e: PolicyStoreCorruptException) {
            onError("Never-blocked list unreadable, leaving applied policy in place", e)
            return
        } ?: return

        if (isEmergencyUnlocked()) {
            suspendController.unsuspend(packageEnumerator.launchablePackages())
            return
        }

        val decision = PolicyDecider.decide(
            launchablePackages = packageEnumerator.launchablePackages(),
            neverBlocked = setup.neverBlocked,
            activeGrantPackages = stillGranted
        )

        suspendController.suspend(decision.suspended)
        suspendController.unsuspend(decision.allowed)

        grants.active.groupBy({ it.batchId }, { it.expiresAt }).forEach { (batchId, expiries) ->
            expiryScheduler.arm(batchId, expiries.first())
        }
    }

    private class GrantState(
        val active: List<Grant>,
        val expiredPackages: Set<String>
    )

    private fun consumeExpiries(now: Instant): GrantState {
        val grants = try {
            grantStore.activeGrants()
        } catch (e: PolicyStoreCorruptException) {
            onError("Policy store unreadable, failing shut to the stored list only", e)
            return GrantState(emptyList(), emptySet())
        }

        val stillActive = grants.filter { it.isActiveAt(now) }
        val justExpired = grants.filter { it.status == GrantStatus.ACTIVE && !it.isActiveAt(now) }
        val expiredPackages =
            justExpired.map { it.packageName }.toSet() - stillActive.map { it.packageName }.toSet()

        justExpired.map { it.batchId }.distinct().forEach { batchId ->
            grantStore.markExpired(batchId, now)
            expiryScheduler.cancel(batchId)
        }

        return GrantState(stillActive, expiredPackages)
    }

    /** True once first-run setup has been completed and stored. Throws rather than reporting
     *  "not set up" when the store is unreadable, so a corrupt store never re-opens setup. */
    @Throws(PolicyStoreCorruptException::class)
    fun isSetUp(): Boolean = setupStore.load() != null

    /**
     * Persists the result of first-run setup (built by [SetupBootstrap.finalize]) and enforces
     * it. Setup happens once: a second call is refused, since re-running it would be a way
     * around [OperatingMode.COMMITMENT].
     */
    fun completeSetup(setup: PolicySetup) {
        if (setupStore.load() != null) throw ListEditRefusedException("Setup has already been completed")
        setupStore.save(setup)
        reconcile()
    }

    /** Adds [packageName] to the never-blocked list, if [ListEditGate] allows it. */
    fun addNeverBlocked(packageName: String) {
        require(packageName.isNotBlank()) { "package name must not be blank" }
        val setup = requireSetup()
        if (packageName in setup.neverBlocked) return
        if (!ListEditGate.canAdd(setup)) {
            throw ListEditRefusedException("The never-blocked list is fixed in ${setup.mode} mode")
        }
        setupStore.addEntry(packageName)
        reconcile()
    }

    /** Removes an unpinned package from the never-blocked list; reconciliation re-suspends it. */
    fun removeNeverBlocked(packageName: String) {
        require(packageName.isNotBlank()) { "package name must not be blank" }
        val setup = requireSetup()
        if (!ListEditGate.canRemove(setup, packageName)) {
            throw ListEditRefusedException("$packageName is pinned or not on the never-blocked list")
        }
        setupStore.removeEntry(packageName)
        reconcile()
    }

    /** Read-only snapshot of the stored setup (mode, goals, list), or null before setup. Throws
     *  on an unreadable store for the same reason as [isSetUp]. */
    @Throws(PolicyStoreCorruptException::class)
    fun setupSnapshot(): PolicySetup? = setupStore.load()

    private fun requireSetup(): PolicySetup =
        setupStore.load() ?: throw IllegalStateException("First-run setup has not been completed")

    /** Grants [packages] for [duration] with [reason] recorded, then reconciles suspend state. */
    fun grant(packages: Set<String>, duration: Duration, reason: String): String {
        requireSetup()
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

    /** Read-only snapshot of grants active right now, for display (e.g. the debug screen). */
    fun activeGrantsSnapshot(): List<Grant> = try {
        val now = clock()
        grantStore.activeGrants().filter { it.isActiveAt(now) }
    } catch (e: PolicyStoreCorruptException) {
        onError("Policy store unreadable while reading grants snapshot", e)
        emptyList()
    }

    /**
     * Read-only snapshot of every package currently accessible (for the launcher, phase 3):
     * the stored never-blocked list plus packages with a live grant, restricted to what's
     * actually launchable right now. The same [PolicyDecider] decision [reconcile] applies,
     * just not applied to suspend state here — nothing is re-derived or duplicated. Empty
     * before first-run setup, same as [reconcile] enforcing nothing until then.
     */
    fun accessiblePackages(): Set<String> {
        val setup = try {
            setupStore.load()
        } catch (e: PolicyStoreCorruptException) {
            onError("Never-blocked list unreadable while reading accessible packages", e)
            return emptySet()
        } ?: return emptySet()

        if (isEmergencyUnlocked()) return packageEnumerator.launchablePackages()

        val activeGrantPackages = try {
            val now = clock()
            grantStore.activeGrants().filter { it.isActiveAt(now) }.map { it.packageName }.toSet()
        } catch (e: PolicyStoreCorruptException) {
            onError("Policy store unreadable while reading accessible packages", e)
            emptySet()
        }

        return PolicyDecider.decide(
            launchablePackages = packageEnumerator.launchablePackages(),
            neverBlocked = setup.neverBlocked,
            activeGrantPackages = activeGrantPackages
        ).allowed
    }
}
