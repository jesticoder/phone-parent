package com.phoneparent.agent

import com.phoneparent.policy.MutableClock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.Instant

/** The stateful gate: batching, releasing a batch, and never stranding a held notification. */
class NotificationGateTest {

    private val self = "com.phoneparent"
    private val clock = MutableClock(Instant.parse("2026-09-21T17:30:00Z"))
    private val interval = Duration.ofMinutes(15)
    private val contacts = FakeContactAllowanceStore()

    private fun gate(onError: (String, Throwable) -> Unit = { _, _ -> }) =
        NotificationGate(contacts, self, clock::get, interval, onError)

    private fun allow(name: String, minutes: Long = 60) {
        contacts.add(ContactAllowance(name, "r", clock.now, clock.now.plus(Duration.ofMinutes(minutes))))
    }

    private fun notification(key: String, names: List<String> = listOf("Some App")) =
        PostedNotification(key, "com.whatsapp", isOngoing = false, category = null, candidateNames = names)

    @Test
    fun `with no allowance nothing is held`() {
        assertEquals(GateOutcome.LetThrough, gate().evaluate(notification("a")))
    }

    @Test
    fun `an allowed contact is let through, a stranger is held for the batch interval`() {
        allow("Anna")
        val g = gate()
        assertEquals(GateOutcome.LetThrough, g.evaluate(notification("a", names = listOf("Anna"))))
        assertEquals(GateOutcome.Hold(interval.toMillis()), g.evaluate(notification("b")))
    }

    @Test
    fun `everything held during one stretch is snoozed to the same release, then batched`() {
        allow("Anna")
        val g = gate()

        val first = g.evaluate(notification("a")) as GateOutcome.Hold
        assertEquals(interval.toMillis(), first.delayMs)

        // Five minutes later a second stranger arrives; it joins the same batch, so a shorter wait.
        clock.now = clock.now.plus(Duration.ofMinutes(5))
        val second = g.evaluate(notification("b")) as GateOutcome.Hold
        assertEquals(Duration.ofMinutes(10).toMillis(), second.delayMs)

        // At release the snoozed notifications re-post; each is now let through, not re-held.
        clock.now = clock.now.plus(Duration.ofMinutes(10))
        assertEquals(GateOutcome.LetThrough, g.evaluate(notification("a")))
        assertEquals(GateOutcome.LetThrough, g.evaluate(notification("b")))

        // The batch drained, so the next stranger opens a fresh full window.
        val third = g.evaluate(notification("c")) as GateOutcome.Hold
        assertEquals(interval.toMillis(), third.delayMs)
    }

    @Test
    fun `an allowance expiring mid-hold still delivers what was already held`() {
        allow("Anna", minutes = 10)
        val g = gate()
        g.evaluate(notification("a")) // held now, released in 15 min — after the allowance ends

        clock.now = clock.now.plus(interval) // allowance long gone
        assertTrue(contacts.active(clock.now).isEmpty())
        assertEquals(GateOutcome.LetThrough, g.evaluate(notification("a"))) // its re-post still delivered

        // With no allowance left, new notifications are no longer held.
        assertEquals(GateOutcome.LetThrough, g.evaluate(notification("z")))
    }

    @Test
    fun `forget clears a real removal but a snooze removal must be ignored`() {
        allow("Anna")
        val g = gate()
        g.evaluate(notification("a"))
        g.forget("a") // user dismissed it; tracking cleared, so its next post is treated as fresh
        assertTrue(g.evaluate(notification("a")) is GateOutcome.Hold)
    }

    @Test
    fun `a held key cancelled while snoozed can't let a fresh post of the same key through`() {
        allow("Anna")
        val g = gate()
        g.evaluate(notification("k")) // held; the app then cancels it while snoozed, unseen by the listener

        // A fresh post reusing the key before the batch release is gated, not taken for the re-post.
        clock.now = clock.now.plus(Duration.ofMinutes(5))
        assertTrue(g.evaluate(notification("k")) is GateOutcome.Hold)
    }

    @Test
    fun `a stale held key is not taken for the re-post long after its release`() {
        allow("Anna")
        val g = gate()
        g.evaluate(notification("k")) // cancelled while snoozed, so it never re-posts at release

        clock.now = clock.now.plus(interval).plus(Duration.ofMinutes(20))
        assertTrue(g.evaluate(notification("k")) is GateOutcome.Hold)
    }

    @Test
    fun `an unreadable allowance store fails open instead of silencing`() {
        val throwing = object : ContactAllowanceStore {
            override fun add(allowance: ContactAllowance) = Unit
            override fun active(now: Instant): List<ContactAllowance> = throw RuntimeException("db down")
        }
        val errors = mutableListOf<String>()
        val g = NotificationGate(throwing, self, clock::get, interval) { m, _ -> errors += m }

        assertEquals(GateOutcome.LetThrough, g.evaluate(notification("a")))
        assertFalse(errors.isEmpty())
    }
}
