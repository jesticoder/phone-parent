package com.phoneparent.agent

import java.time.Instant

/** A time-boxed allowance for one contact to reach the user through the quiet. */
data class ContactAllowance(
    val contactName: String,
    val reason: String,
    val grantedAt: Instant,
    val expiresAt: Instant
)

/**
 * Persists [ContactAllowance]s made by the agent's `allow_contact` tool. This is the seam phase 5
 * builds on: its NotificationListenerService-backed ContactGate reads [active] to let exactly
 * these contacts through and hold back everything else. Phase 4 has no per-contact filter, so
 * an allowance is recorded (and logged) and [PriorityDnd.letContactsThrough] widens DND's
 * priority senders as far as the platform allows — categories, never single people.
 */
interface ContactAllowanceStore {
    fun add(allowance: ContactAllowance)

    /** Allowances whose window hasn't ended at [now], soonest-ending first. */
    fun active(now: Instant): List<ContactAllowance>
}
