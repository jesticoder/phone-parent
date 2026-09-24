package com.phoneparent.policy

import java.time.Duration
import java.time.Instant

/**
 * Persisted emergency-unlock state: the salted [hash] of the code (never the plaintext — see
 * [EmergencyUnlockCode]), plus the rate-limit counters [EmergencyUnlockGate] reads and updates.
 * [acknowledgedAt] set means the owner confirmed having seen the code (on
 * `EmergencyCodeRevealActivity`); until then no restriction applies. [unlockedAt] set means the
 * code has already been used; the escape hatch is one-way, matching
 * PLAN.md's verification ("the emergency unlock code removes all restrictions") rather than a
 * temporary grant.
 *
 * A plain class, not a data class: [salt] and [hash] are `ByteArray`, whose structural equality
 * a data class would get wrong (reference equality per Kotlin's own warning on array properties).
 */
class EmergencyUnlockRecord(
    val salt: ByteArray,
    val hash: ByteArray,
    val createdAt: Instant,
    val failedAttempts: Int = 0,
    val lockedUntil: Instant? = null,
    val unlockedAt: Instant? = null,
    val acknowledgedAt: Instant? = null
) {
    fun copy(
        failedAttempts: Int = this.failedAttempts,
        lockedUntil: Instant? = this.lockedUntil,
        unlockedAt: Instant? = this.unlockedAt,
        acknowledgedAt: Instant? = this.acknowledgedAt
    ) = EmergencyUnlockRecord(salt, hash, createdAt, failedAttempts, lockedUntil, unlockedAt, acknowledgedAt)
}

interface EmergencyUnlockStore {
    fun load(): EmergencyUnlockRecord?
    fun save(record: EmergencyUnlockRecord)
}

/** The outcome of one code attempt, for [EmergencyUnlockActivity] to render. */
sealed class EmergencyUnlockResult {
    object Success : EmergencyUnlockResult()
    data class WrongCode(val attemptsRemaining: Int) : EmergencyUnlockResult()
    data class LockedOut(val until: Instant) : EmergencyUnlockResult()
    object NotConfigured : EmergencyUnlockResult()
    object AlreadyUnlocked : EmergencyUnlockResult()
}

/**
 * Pure decision and rate limiting over one submitted code, exercised directly by unit tests the
 * same way [PolicyDecider] is: the caller (`EmergencyUnlockActivity`) only calls [attempt] and
 * persists whatever record it returns via [EmergencyUnlockStore] — it never touches hashing or
 * lockout math itself.
 *
 * After [MAX_ATTEMPTS_BEFORE_LOCKOUT] consecutive wrong codes, further attempts are refused for
 * [LOCKOUT_DURATION]; a lockout that has passed resets the counter rather than accumulating
 * toward a longer one, so a single spent lockout is the whole cost of a wrong guess, not a
 * ratchet.
 */
object EmergencyUnlockGate {
    const val MAX_ATTEMPTS_BEFORE_LOCKOUT = 5
    val LOCKOUT_DURATION: Duration = Duration.ofMinutes(5)

    /** Whether the phase-6 user restrictions should be in force: only once setup is complete
     *  *and* the owner has confirmed seeing an unlock code that can lift them again, and never
     *  after that code has been used. Restricting any earlier (debugging off, no factory reset)
     *  could leave no way out at all. */
    fun restrictionsApply(isSetUp: Boolean, record: EmergencyUnlockRecord?): Boolean =
        isSetUp && record?.acknowledgedAt != null && record.unlockedAt == null

    /** Whether hardening setup is still unfinished: setup is complete but no code has been
     *  confirmed as seen (and none used), so a code must be revealed. */
    fun needsReveal(isSetUp: Boolean, record: EmergencyUnlockRecord?): Boolean =
        isSetUp && record?.acknowledgedAt == null && record?.unlockedAt == null

    /** [inMemoryCode] (the plaintext issued earlier in this process, never persisted) iff it is
     *  still the code [record] stores, so a pending reveal re-shows that same code instead of
     *  replacing it; null means a fresh code has to be issued. */
    fun reusableCode(record: EmergencyUnlockRecord?, inMemoryCode: String?): String? =
        inMemoryCode?.takeIf { record != null && EmergencyUnlockCode.verify(it, record.salt, record.hash) }

    /** Marks [record] acknowledged iff [shownCode] is the code it stores, so confirming a
     *  stale reveal (one whose code was since replaced) acknowledges nothing. */
    fun acknowledge(record: EmergencyUnlockRecord?, shownCode: String, now: Instant): EmergencyUnlockRecord? {
        if (record == null || !EmergencyUnlockCode.verify(shownCode, record.salt, record.hash)) return null
        return record.copy(acknowledgedAt = now)
    }

    fun attempt(
        record: EmergencyUnlockRecord?,
        submittedCode: String,
        now: Instant
    ): Pair<EmergencyUnlockResult, EmergencyUnlockRecord?> {
        if (record == null) return EmergencyUnlockResult.NotConfigured to null
        if (record.unlockedAt != null) return EmergencyUnlockResult.AlreadyUnlocked to record

        val lockedUntil = record.lockedUntil
        if (lockedUntil != null && now.isBefore(lockedUntil)) {
            return EmergencyUnlockResult.LockedOut(lockedUntil) to record
        }
        val priorFailedAttempts = if (lockedUntil != null) 0 else record.failedAttempts

        if (EmergencyUnlockCode.verify(submittedCode, record.salt, record.hash)) {
            val unlocked = record.copy(failedAttempts = 0, lockedUntil = null, unlockedAt = now)
            return EmergencyUnlockResult.Success to unlocked
        }

        val failedAttempts = priorFailedAttempts + 1
        return if (failedAttempts >= MAX_ATTEMPTS_BEFORE_LOCKOUT) {
            val until = now.plus(LOCKOUT_DURATION)
            val locked = record.copy(failedAttempts = failedAttempts, lockedUntil = until)
            EmergencyUnlockResult.LockedOut(until) to locked
        } else {
            val remaining = MAX_ATTEMPTS_BEFORE_LOCKOUT - failedAttempts
            val updated = record.copy(failedAttempts = failedAttempts, lockedUntil = null)
            EmergencyUnlockResult.WrongCode(remaining) to updated
        }
    }
}
