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
 * Persists [ContactAllowance]s made by the agent's `allow_contact` tool. This is the seam the
 * phase-5 ContactGate builds on: [ContactGateService]'s NotificationListenerService reads [active]
 * to let exactly these contacts through and hold everything else back for batch delivery. Phase 4
 * only records the allowance (and logs it) and [PriorityDnd.letContactsThrough] widens DND's
 * priority senders as far as the platform allows — categories, never single people; the per-person
 * filtering the platform can't do is what the ContactGate adds.
 */
interface ContactAllowanceStore {
    fun add(allowance: ContactAllowance)

    /** Allowances whose window hasn't ended at [now], soonest-ending first. */
    fun active(now: Instant): List<ContactAllowance>
}

/** What the gate does with one posted notification. Held ones are batched, not dropped. */
enum class GateAction { LET_THROUGH, HOLD }

/**
 * The parts of a posted notification the gate decides on, extracted on-device by
 * [ContactGateService]. Nothing here ever leaves the phone (PLAN.md privacy table): the contact
 * names it carries are matched locally against the on-device allowance list.
 */
data class PostedNotification(
    val key: String,
    val packageName: String,
    /** Media/foreground-service and other persistent notifications are never held. */
    val isOngoing: Boolean,
    /** The platform `Notification.category` string, or null. */
    val category: String?,
    /** Names/handles pulled locally from the notification (title, conversation title, people). */
    val candidateNames: List<String>,
    /**
     * A group summary is never held: snoozing it snoozes its whole group, allowed children included.
     * Its children are gated one by one, and the platform hides the summary with its last child.
     */
    val isGroupSummary: Boolean = false
)

/**
 * The pure "hold vs let through" rule, with no Android or clock dependency so the JUnit tests
 * drive it directly. "Quiet" is active exactly when the agent has a live contact allowance in
 * effect: [decide] holds back everything the user hasn't asked to keep hearing from, and lets an
 * allowed contact — plus calls, alarms, ongoing notifications, group summaries, and this app
 * itself — through.
 * With no active allowance the gate does nothing, so DND alone governs silencing.
 */
object ContactGateDecider {

    /**
     * Categories never held: only a real-time demand — an incoming call or an alarm — may pierce
     * the quiet, because it must ring the instant it happens. Everything else, including calendar
     * events and reminders, is held and delivered in the batch, not dropped, so nothing is lost:
     * anything that genuinely cannot be missed should be an alarm. Literals rather than
     * `Notification.CATEGORY_*` so this stays free of the framework and runs under plain JUnit;
     * they mirror those platform constants exactly.
     */
    private val ALWAYS_THROUGH = setOf("call", "alarm")

    private val NON_WORD = Regex("[^\\p{L}\\p{N}]+")

    fun decide(notification: PostedNotification, allowances: List<ContactAllowance>, selfPackage: String): GateAction {
        if (allowances.isEmpty()) return GateAction.LET_THROUGH
        if (notification.packageName == selfPackage) return GateAction.LET_THROUGH
        if (notification.isOngoing) return GateAction.LET_THROUGH
        if (notification.isGroupSummary) return GateAction.LET_THROUGH
        if (notification.category in ALWAYS_THROUGH) return GateAction.LET_THROUGH
        if (matchesAllowedContact(notification, allowances)) return GateAction.LET_THROUGH
        return GateAction.HOLD
    }

    /**
     * A whole-word name match: an allowance for "Anna" lets through a notification whose title is
     * "Anna" or "Anna Smith", but not "Hannah" or "Joanna". Names are compared as lowercase words
     * split on anything that isn't a letter or digit, and the allowance's words must appear
     * consecutively in one candidate name. A held notification only delays — a false hold costs a
     * batch interval, while a false let-through defeats the gate — so this leans toward holding.
     */
    private fun matchesAllowedContact(notification: PostedNotification, allowances: List<ContactAllowance>): Boolean {
        val names = notification.candidateNames.map(::words).filter { it.isNotEmpty() }
        if (names.isEmpty()) return false
        return allowances.any { allowance ->
            val target = words(allowance.contactName)
            target.isNotEmpty() && names.any { name -> name.windowed(target.size).any { it == target } }
        }
    }

    private fun words(name: String): List<String> =
        name.lowercase().split(NON_WORD).filter { it.isNotEmpty() }
}

/**
 * Whether Phone Parent holds notification-listener access — the one-time Settings grant the
 * ContactGate needs. Mirrors how usage- and DND-access absence is handled: when it is not granted
 * the agent is told the gate is unavailable rather than the app crashing or silently doing nothing.
 */
interface NotificationGateStatus {
    fun available(): Boolean

    companion object {
        /** Reports unavailable — the default before wiring and in tests that don't exercise the gate. */
        val UNAVAILABLE: NotificationGateStatus = object : NotificationGateStatus {
            override fun available(): Boolean = false
        }
    }
}
