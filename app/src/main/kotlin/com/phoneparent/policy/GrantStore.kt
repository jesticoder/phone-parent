package com.phoneparent.policy

import java.time.Instant

/** Thrown by a [GrantStore] when the backing store can't be read reliably (corruption, I/O error). */
class PolicyStoreCorruptException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Persists grants and doubles as the grant log: rows are never deleted, only transitioned
 * ACTIVE -> EXPIRED/REVOKED, so the full table is the history. Blocking calls — callers run
 * them off the main thread themselves (see PolicyEngine's executor).
 *
 * Must throw [PolicyStoreCorruptException] rather than crash or return a wrong answer when the
 * store can't be trusted, so PolicyEngine can fail shut to the static whitelist instead of
 * failing open.
 */
interface GrantStore {
    /** All rows with status ACTIVE, regardless of whether expiresAt has passed (caller decides). */
    @Throws(PolicyStoreCorruptException::class)
    fun activeGrants(): List<Grant>

    /** Full history, newest first, for the debug UI. */
    @Throws(PolicyStoreCorruptException::class)
    fun allGrants(): List<Grant>

    /** Adds one ACTIVE row per package, all sharing a freshly generated batchId. Returns it. */
    fun addGrant(packages: Set<String>, reason: String, grantedAt: Instant, expiresAt: Instant): String

    /** Transitions every row of [batchId] to EXPIRED. Idempotent. */
    fun markExpired(batchId: String, at: Instant)

    /** Transitions every ACTIVE row of [batchId] to REVOKED. Idempotent. */
    fun revoke(batchId: String, at: Instant)
}
