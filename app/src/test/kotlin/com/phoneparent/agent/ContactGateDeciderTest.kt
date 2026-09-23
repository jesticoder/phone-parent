package com.phoneparent.agent

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant

/** The pure hold-vs-let-through rule, with no device or clock in the loop. */
class ContactGateDeciderTest {

    private val self = "com.phoneparent"
    private val now = Instant.parse("2026-09-21T17:30:00Z")

    private fun allowance(name: String) = ContactAllowance(name, "r", now, now.plusSeconds(3600))

    private fun notification(
        pkg: String = "com.whatsapp",
        ongoing: Boolean = false,
        category: String? = null,
        names: List<String> = emptyList(),
        key: String = "0|$pkg|1|null|42",
        groupSummary: Boolean = false
    ) = PostedNotification(key, pkg, ongoing, category, names, groupSummary)

    private fun decide(n: PostedNotification, allowances: List<ContactAllowance>) =
        ContactGateDecider.decide(n, allowances, self)

    @Test
    fun `with no active allowance the gate is inert and holds nothing`() {
        assertEquals(GateAction.LET_THROUGH, decide(notification(names = listOf("Spam")), emptyList()))
    }

    @Test
    fun `a non-allowed notification is held while quiet is active`() {
        assertEquals(GateAction.HOLD, decide(notification(names = listOf("Some App")), listOf(allowance("Anna"))))
    }

    @Test
    fun `an allowed contact comes through even while quiet, by any of its name fields`() {
        assertEquals(GateAction.LET_THROUGH, decide(notification(names = listOf("Anna")), listOf(allowance("Anna"))))
        assertEquals(GateAction.LET_THROUGH, decide(notification(names = listOf("Anna Smith")), listOf(allowance("anna"))))
        assertEquals(GateAction.LET_THROUGH, decide(notification(names = listOf("Work", "Anna Smith")), listOf(allowance("Anna"))))
    }

    @Test
    fun `calls, alarms, ongoing notifications, and this app itself are never held`() {
        val allowances = listOf(allowance("Anna"))
        assertEquals(GateAction.LET_THROUGH, decide(notification(category = "call", names = listOf("Unknown")), allowances))
        assertEquals(GateAction.LET_THROUGH, decide(notification(category = "alarm"), allowances))
        assertEquals(GateAction.LET_THROUGH, decide(notification(ongoing = true, names = listOf("Spotify")), allowances))
        assertEquals(GateAction.LET_THROUGH, decide(notification(pkg = self, names = listOf("Phone Parent")), allowances))
    }

    @Test
    fun `a group summary is never held, so snoozing it can't take an allowed contact's child with it`() {
        val allowances = listOf(allowance("Anna"))
        assertEquals(GateAction.LET_THROUGH, decide(notification(groupSummary = true, names = listOf("3 new messages")), allowances))
        assertEquals(GateAction.HOLD, decide(notification(names = listOf("3 new messages")), allowances))
    }

    @Test
    fun `calendar events and reminders are held while quiet is active, not piercing it`() {
        val allowances = listOf(allowance("Anna"))
        assertEquals(GateAction.HOLD, decide(notification(category = "event", names = listOf("Dentist")), allowances))
        assertEquals(GateAction.HOLD, decide(notification(category = "reminder", names = listOf("Buy milk")), allowances))
    }

    @Test
    fun `a notification with no recognisable name is held while quiet is active`() {
        assertEquals(GateAction.HOLD, decide(notification(names = listOf("  ", "")), listOf(allowance("Anna"))))
    }

    @Test
    fun `an allowance matches whole words only, not a name that merely contains it`() {
        val allowances = listOf(allowance("Anna"))
        assertEquals(GateAction.HOLD, decide(notification(names = listOf("Hannah")), allowances))
        assertEquals(GateAction.HOLD, decide(notification(names = listOf("Joanna")), allowances))
        assertEquals(GateAction.HOLD, decide(notification(names = listOf("Moments you missed")), listOf(allowance("Mom"))))
        assertEquals(GateAction.LET_THROUGH, decide(notification(names = listOf("Smith, Anna")), allowances))
    }

    @Test
    fun `a multi-word allowance must appear as consecutive whole words in one name`() {
        val allowances = listOf(allowance("Anna Smith"))
        assertEquals(GateAction.LET_THROUGH, decide(notification(names = listOf("anna  smith (work)")), allowances))
        assertEquals(GateAction.HOLD, decide(notification(names = listOf("Anna Jones Smith")), allowances))
        assertEquals(GateAction.HOLD, decide(notification(names = listOf("Anna", "Smith")), allowances))
    }
}
