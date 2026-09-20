package com.phoneparent.policy

import java.time.Instant
import java.util.UUID

/** In-memory test doubles for every PolicyEngine dependency — no Android framework, no device. */

class FakePackageEnumerator(private val launchable: Set<String>) : PackageEnumerator {
    override fun launchablePackages(): Set<String> = launchable
}

class FakeWhitelistResolver(private val whitelist: Set<String>) : WhitelistResolver {
    override fun resolve(): Set<String> = whitelist
}

class FakeConfiguredWhitelistStore(
    initial: Set<String> = emptySet(),
    var throwOnGet: Boolean = false
) : ConfiguredWhitelistStore {
    private val entries = initial.toMutableSet()

    override fun get(): Set<String> {
        if (throwOnGet) throw PolicyStoreCorruptException("fake configured whitelist corrupted")
        return entries.toSet()
    }

    override fun add(packageName: String) {
        entries += packageName
    }

    override fun remove(packageName: String) {
        entries -= packageName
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

    override fun allGrants(): List<Grant> {
        if (throwOnRead) throw PolicyStoreCorruptException("fake grant store corrupted")
        return rows.toList()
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

    override fun isSuspended(packageName: String): Boolean = packageName in suspended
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
