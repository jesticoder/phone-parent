package com.phoneparent.agent

import android.app.NotificationManager

/** The Do Not Disturb states the `set_dnd` tool can put the phone in. */
enum class DndMode(val toolValue: String) {
    OFF("off"),
    PRIORITY("priority"),
    ALARMS_ONLY("alarms_only"),
    TOTAL_SILENCE("total_silence");

    companion object {
        fun fromTool(value: String): DndMode? = entries.firstOrNull { it.toolValue == value }
    }
}

/** Who counts as a priority sender (calls and messages) while DND is in [DndMode.PRIORITY]. */
enum class PrioritySenders(val toolValue: String) {
    NONE("none"),
    STARRED("starred"),
    CONTACTS("contacts"),
    ANYONE("anyone");

    companion object {
        fun fromTool(value: String): PrioritySenders? = entries.firstOrNull { it.toolValue == value }
    }
}

/** Thrown when the app hasn't been given Do Not Disturb access, so DND can't be changed. */
class DndAccessException(message: String) : Exception(message)

/** Seam over [NotificationManager]'s DND controls so the agent's tools are unit-testable. */
interface PriorityDnd {
    @Throws(DndAccessException::class)
    fun set(mode: DndMode, senders: PrioritySenders)

    /** A one-line description of the current DND state, for the agent's context. */
    fun describe(): String

    /**
     * While DND is in priority mode, widens calls and messages to at least [PrioritySenders.CONTACTS]
     * so an allowed contact can get through; the platform has no per-person priority list. Returns
     * what it did, for the tool result. Leaves every other mode alone.
     */
    fun letContactsThrough(): String
}

class NotificationManagerDnd(private val notificationManager: NotificationManager) : PriorityDnd {

    override fun set(mode: DndMode, senders: PrioritySenders) {
        requireAccess()
        if (mode == DndMode.PRIORITY) applyPrioritySenders(senders)
        notificationManager.setInterruptionFilter(
            when (mode) {
                DndMode.OFF -> NotificationManager.INTERRUPTION_FILTER_ALL
                DndMode.PRIORITY -> NotificationManager.INTERRUPTION_FILTER_PRIORITY
                DndMode.ALARMS_ONLY -> NotificationManager.INTERRUPTION_FILTER_ALARMS
                DndMode.TOTAL_SILENCE -> NotificationManager.INTERRUPTION_FILTER_NONE
            }
        )
    }

    override fun describe(): String {
        val filter = when (notificationManager.currentInterruptionFilter) {
            NotificationManager.INTERRUPTION_FILTER_ALL -> return "off"
            NotificationManager.INTERRUPTION_FILTER_PRIORITY -> "priority"
            NotificationManager.INTERRUPTION_FILTER_ALARMS -> return "alarms only"
            NotificationManager.INTERRUPTION_FILTER_NONE -> return "total silence"
            else -> return "unknown"
        }
        return "$filter (calls/messages from: ${currentSenders().toolValue})"
    }

    override fun letContactsThrough(): String {
        if (notificationManager.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_PRIORITY) {
            return "Do Not Disturb is not in priority mode, so nothing is silenced for this contact."
        }
        if (!notificationManager.isNotificationPolicyAccessGranted) {
            return "Do Not Disturb access is not granted, so priority senders could not be widened."
        }
        val current = currentSenders()
        if (current >= PrioritySenders.CONTACTS) return "Priority senders already include this contact."
        applyPrioritySenders(PrioritySenders.CONTACTS)
        return "Priority senders widened from ${current.toolValue} to all contacts (Android has no per-person list)."
    }

    private fun requireAccess() {
        if (!notificationManager.isNotificationPolicyAccessGranted) {
            throw DndAccessException(
                "Do Not Disturb access is not granted to Phone Parent; it must be enabled once in Settings"
            )
        }
    }

    private fun currentSenders(): PrioritySenders {
        val policy = notificationManager.notificationPolicy
        if (policy.priorityCategories and NotificationManager.Policy.PRIORITY_CATEGORY_MESSAGES == 0) {
            return PrioritySenders.NONE
        }
        return when (policy.priorityMessageSenders) {
            NotificationManager.Policy.PRIORITY_SENDERS_ANY -> PrioritySenders.ANYONE
            NotificationManager.Policy.PRIORITY_SENDERS_CONTACTS -> PrioritySenders.CONTACTS
            else -> PrioritySenders.STARRED
        }
    }

    private fun applyPrioritySenders(senders: PrioritySenders) {
        val current = notificationManager.notificationPolicy
        val messagingCategories =
            NotificationManager.Policy.PRIORITY_CATEGORY_CALLS or NotificationManager.Policy.PRIORITY_CATEGORY_MESSAGES
        val platformSenders = when (senders) {
            PrioritySenders.ANYONE -> NotificationManager.Policy.PRIORITY_SENDERS_ANY
            PrioritySenders.CONTACTS -> NotificationManager.Policy.PRIORITY_SENDERS_CONTACTS
            PrioritySenders.STARRED, PrioritySenders.NONE -> NotificationManager.Policy.PRIORITY_SENDERS_STARRED
        }
        val categories = if (senders == PrioritySenders.NONE) {
            current.priorityCategories and messagingCategories.inv()
        } else {
            current.priorityCategories or messagingCategories
        }
        notificationManager.notificationPolicy = NotificationManager.Policy(
            categories,
            platformSenders,
            platformSenders,
            current.suppressedVisualEffects
        )
    }
}
