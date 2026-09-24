package com.phoneparent.policy

import java.time.Instant
import java.util.UUID

/** In-memory test doubles for every PolicyEngine dependency — no Android framework, no device. */

class FakePackageEnumerator(private val launchable: Set<String>) : PackageEnumerator {
    override fun launchablePackages(): Set<String> = launchable
}

/** In-memory [PolicySetupStore]. Set [throwOnLoad] to simulate an unreadable store. */
class FakePolicySetupStore(
    private var setup: PolicySetup? = null,
    var throwOnLoad: Boolean = false
) : PolicySetupStore {
    override fun load(): PolicySetup? {
        if (throwOnLoad) throw PolicyStoreCorruptException("fake setup store corrupted")
        return setup
    }

    override fun save(setup: PolicySetup) {
        check(this.setup == null) { "setup already saved" }
        this.setup = setup
    }

    override fun addEntry(packageName: String) {
        val current = checkNotNull(setup)
        setup = current.copy(entries = current.entries + NeverBlockedEntry(packageName, pinned = false))
    }

    /** Mirrors the Room DAO: only ever deletes an unpinned row. */
    override fun removeEntry(packageName: String) {
        val current = checkNotNull(setup)
        setup = current.copy(entries = current.entries.filterNot { it.packageName == packageName && !it.pinned }.toSet())
    }
}

/**
 * In-memory [GrantStore]. Set [throwOnRead] to simulate a corrupt/unreadable store — mirrors
 * what [com.phoneparent.data.RoomGrantStore] does when the real SQLite file can't be read.
 */
class FakeGrantStore(var throwOnRead: Boolean = false) : GrantStore {
    private val rows = mutableListOf<Grant>()

    override fun activeGrants(): List<Grant> {
        if (throwOnRead) throw PolicyStoreCorruptException("fake grant store corrupted")
        return rows.filter { it.status == GrantStatus.ACTIVE }
    }

    override fun addGrant(packages: Set<String>, reason: String, grantedAt: Instant, expiresAt: Instant): String {
        val batchId = UUID.randomUUID().toString()
        packages.forEach { pkg ->
            rows += Grant(batchId, pkg, reason, grantedAt, expiresAt, GrantStatus.ACTIVE)
        }
        return batchId
    }

    override fun markExpired(batchId: String, at: Instant) = transition(batchId, GrantStatus.EXPIRED)

    override fun revoke(batchId: String, at: Instant) = transition(batchId, GrantStatus.REVOKED)

    /** Lets a test simulate a grant that was already past expiry when the store is first read
     *  (e.g. process was dead through the whole window) without going through [addGrant]. */
    fun seed(grant: Grant) {
        rows += grant
    }

    /** Test-only read of a batch's persisted status; production code has no such read path. */
    fun statusOf(batchId: String): GrantStatus = rows.first { it.batchId == batchId }.status

    private fun transition(batchId: String, status: GrantStatus) {
        for (i in rows.indices) {
            if (rows[i].batchId == batchId && rows[i].status == GrantStatus.ACTIVE) {
                rows[i] = rows[i].copy(status = status)
            }
        }
    }
}

class FakeSuspendController(initiallySuspended: Set<String> = emptySet()) : SuspendController {
    val suspended = initiallySuspended.toMutableSet()

    override fun suspend(packages: Set<String>) {
        suspended += packages
    }

    override fun unsuspend(packages: Set<String>) {
        suspended -= packages
    }
}

class FakeExpiryScheduler : ExpiryScheduler {
    val armed = mutableMapOf<String, Instant>()
    val cancelled = mutableListOf<String>()
    override fun arm(batchId: String, expiresAt: Instant) {
        armed[batchId] = expiresAt
    }

    override fun cancel(batchId: String) {
        armed.remove(batchId)
        cancelled += batchId
    }
}

/** A mutable clock so tests can move time forward without sleeping. */
class MutableClock(var now: Instant) {
    fun get(): Instant = now
}

/** In-memory [ClockAnchorStore]. */
class InMemoryClockAnchorStore(private var anchor: ClockAnchor? = null) : ClockAnchorStore {
    override fun load(): ClockAnchor? = anchor
    override fun save(anchor: ClockAnchor) {
        this.anchor = anchor
    }
}
