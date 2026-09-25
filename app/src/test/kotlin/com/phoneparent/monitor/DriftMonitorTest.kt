package com.phoneparent.monitor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.Instant

/** The drift state machine end to end, off-device: signals in, nudge / re-block / vision requests out. */
class DriftMonitorTest {

    private val config = MonitorConfig.DEFAULT
    private var now = Instant.parse("2026-09-25T10:00:00Z")
    private val monitor = DriftMonitor(config)

    private val instagram = MonitoredApp(
        packageName = INSTAGRAM,
        batchIds = setOf("b1"),
        reason = "reply to Sam's DMs",
        expiresAt = now.plus(Duration.ofMinutes(30))
    )

    init {
        monitor.updateScope(MonitorScope(mapOf(INSTAGRAM to instagram), "Less short video."))
    }

    @Test
    fun `sustained scrolling in a granted app is nudged, then re-blocked after the grace window`() {
        val actions = scroll(Duration.ofSeconds(20))

        val nudge = actions.filterIsInstance<MonitorAction.Nudge>().single()
        assertEquals(DriftCause.SCROLLING, nudge.drift.cause)
        assertEquals(nudge.drift.detectedAt.plus(config.nudgeGrace), nudge.drift.reblockAt)
        assertTrue("the nudge comes within the drift threshold, not at the vision cadence",
            Duration.between(START, nudge.drift.detectedAt) <= config.scrollingDriftAfter.plusSeconds(3))

        assertTrue(tickAt(nudge.drift.reblockAt.minusMillis(1)).isEmpty())
        val reblock = tickAt(nudge.drift.reblockAt).filterIsInstance<MonitorAction.Reblock>().single()
        assertEquals(nudge.drift, reblock.drift)
        assertTrue("nothing further once re-blocked", tickAt(now.plusSeconds(30)).none { it is MonitorAction.Reblock })
    }

    @Test
    fun `typing in a granted app is never drift, however long`() {
        val actions = type(Duration.ofMinutes(3))

        assertTrue(actions.none { it is MonitorAction.Nudge })
        assertTrue(tickAt(now.plus(Duration.ofMinutes(2))).none { it is MonitorAction.Reblock })
    }

    @Test
    fun `a short scroll is not drift`() {
        val actions = scroll(config.scrollingDriftAfter.minusSeconds(5))

        assertTrue(actions.isEmpty())
    }

    @Test
    fun `apps outside the monitored set are never watched`() {
        val actions = scroll(Duration.ofMinutes(1), pkg = "com.android.chrome") +
            tickAt(now.plus(Duration.ofMinutes(5)))

        assertTrue(actions.isEmpty())
    }

    @Test
    fun `events from transient packages don't move the foreground`() {
        monitor.setTransientPackages(setOf(KEYBOARD))
        event(InteractionKind.WINDOW_CHANGE)
        event(InteractionKind.WINDOW_CHANGE, pkg = KEYBOARD)

        assertEquals(INSTAGRAM, monitor.foregroundPackage())
    }

    @Test
    fun `the notification shade covers the app, so no screenshot until the app sends an event again`() {
        monitor.setTransientPackages(setOf(KEYBOARD), overlays = setOf(SYSTEM_UI))
        event(InteractionKind.WINDOW_CHANGE)
        event(InteractionKind.WINDOW_CHANGE, pkg = SYSTEM_UI)

        assertTrue(tickAt(now.plus(Duration.ofMinutes(10))).none { it is MonitorAction.CheckVision })
        assertFalse(monitor.isDwellingIn(INSTAGRAM, now))
    }

    @Test
    fun `an app event after the shade lets vision resume`() {
        monitor.setTransientPackages(setOf(KEYBOARD), overlays = setOf(SYSTEM_UI))
        event(InteractionKind.WINDOW_CHANGE)
        event(InteractionKind.WINDOW_CHANGE, pkg = SYSTEM_UI)
        tickAt(now.plus(Duration.ofMinutes(5)))

        event(InteractionKind.TAP)

        assertEquals(1, tickAt(now.plus(config.passiveDwellAfter)).filterIsInstance<MonitorAction.CheckVision>().size)
        assertTrue(monitor.isDwellingIn(INSTAGRAM, now))
    }

    @Test
    fun `a shade pulled down after a screenshot was asked for voids that frame`() {
        monitor.setTransientPackages(emptySet(), overlays = setOf(SYSTEM_UI))
        event(InteractionKind.WINDOW_CHANGE)
        assertEquals(1, tickAt(now.plus(config.passiveDwellAfter)).filterIsInstance<MonitorAction.CheckVision>().size)

        event(InteractionKind.WINDOW_CHANGE, pkg = SYSTEM_UI)

        assertFalse(monitor.isDwellingIn(INSTAGRAM, now))
    }

    @Test
    fun `an appeal counts only while its drift is held`() {
        val drift = nudgeByScrolling()
        assertFalse(monitor.isHeldForAppeal(INSTAGRAM, now))

        monitor.holdForAppeal(INSTAGRAM, drift.detectedAt)
        assertTrue(monitor.isHeldForAppeal(INSTAGRAM, drift.detectedAt.plusSeconds(10)))

        tickAt(drift.detectedAt.plus(config.appealHold))
        assertFalse(monitor.isHeldForAppeal(INSTAGRAM, now))
    }

    @Test
    fun `a vision check lost to the service shutting down doesn't block later checks`() {
        event(InteractionKind.WINDOW_CHANGE)
        assertEquals(1, tickAt(now.plus(config.passiveDwellAfter)).filterIsInstance<MonitorAction.CheckVision>().size)

        monitor.updateScope(MonitorScope.EMPTY)
        monitor.leaveForeground()
        monitor.updateScope(MonitorScope(mapOf(INSTAGRAM to instagram), null))
        event(InteractionKind.WINDOW_CHANGE)

        assertEquals(1, tickAt(now.plus(config.passiveDwellAfter)).filterIsInstance<MonitorAction.CheckVision>().size)
    }

    @Test
    fun `an answer to a drift nobody appealed settles nothing`() {
        val drift = nudgeByScrolling()

        monitor.resolveAppeal(INSTAGRAM, agentAnswered = true)

        assertEquals(1, tickAt(drift.reblockAt).filterIsInstance<MonitorAction.Reblock>().size)
    }

    @Test
    fun `passive dwell asks for a vision check, then again only after the cadence`() {
        event(InteractionKind.WINDOW_CHANGE)
        val first = tickAt(now.plus(config.passiveDwellAfter))
        val check = first.filterIsInstance<MonitorAction.CheckVision>().single()
        assertEquals(instagram, check.app)
        assertEquals("Less short video.", check.goals)

        assertTrue("one in flight at a time", tickAt(now.plusSeconds(5)).isEmpty())
        assertTrue(monitor.onVisionResult(INSTAGRAM, VisionResult(VisionVerdict.ON_GOAL, "messaging"), now).isEmpty())

        assertTrue("not before the cadence", tickAt(now.plus(config.visionCadence).minusSeconds(10)).isEmpty())
        val second = tickAt(START.plus(config.passiveDwellAfter).plus(config.visionCadence))
        assertEquals(1, second.filterIsInstance<MonitorAction.CheckVision>().size)
    }

    @Test
    fun `scrolling never asks for a vision check`() {
        assertTrue(scroll(Duration.ofMinutes(3)).none { it is MonitorAction.CheckVision })
    }

    @Test
    fun `an off-goal verdict is drift, nudged and re-blocked like scrolling`() {
        event(InteractionKind.WINDOW_CHANGE)
        tickAt(now.plus(config.passiveDwellAfter))

        val nudge = monitor.onVisionResult(INSTAGRAM, VisionResult(VisionVerdict.OFF_GOAL, "short_video"), now)
            .filterIsInstance<MonitorAction.Nudge>().single()
        assertEquals(DriftCause.OFF_GOAL, nudge.drift.cause)
        assertEquals("short_video", nudge.drift.activity)
        assertEquals(1, tickAt(nudge.drift.reblockAt).filterIsInstance<MonitorAction.Reblock>().size)
    }

    @Test
    fun `unsure and failed vision checks never flag drift`() {
        event(InteractionKind.WINDOW_CHANGE)
        tickAt(now.plus(config.passiveDwellAfter))
        assertTrue(monitor.onVisionResult(INSTAGRAM, VisionResult(VisionVerdict.UNSURE), now).isEmpty())

        tickAt(now.plus(config.visionCadence))
        monitor.onVisionFailed(INSTAGRAM)
        assertTrue(tickAt(now.plus(config.nudgeGrace).plusSeconds(1)).none { it is MonitorAction.Reblock })
    }

    @Test
    fun `an appeal holds the re-block, and an answered appeal settles it for good`() {
        val drift = nudgeByScrolling()
        now = drift.detectedAt.plusSeconds(10)
        assertEquals(drift, monitor.holdForAppeal(INSTAGRAM, now))

        assertTrue("held past the grace window", tickAt(drift.reblockAt.plusSeconds(30)).isEmpty())
        monitor.resolveAppeal(INSTAGRAM, agentAnswered = true)

        assertTrue(tickAt(now.plus(Duration.ofMinutes(5))).none { it is MonitorAction.Reblock })
        assertTrue("that cause isn't flagged again for this grant", scroll(Duration.ofMinutes(1)).isEmpty())
    }

    @Test
    fun `an appeal the agent couldn't answer lets the re-block go ahead`() {
        val drift = nudgeByScrolling()
        monitor.holdForAppeal(INSTAGRAM, drift.detectedAt.plusSeconds(5))
        monitor.resolveAppeal(INSTAGRAM, agentAnswered = false)

        assertEquals(1, tickAt(drift.reblockAt).filterIsInstance<MonitorAction.Reblock>().size)
    }

    @Test
    fun `an appeal that is never sent only holds the re-block for the appeal window`() {
        val drift = nudgeByScrolling()
        monitor.holdForAppeal(INSTAGRAM, drift.detectedAt)

        assertTrue(tickAt(drift.reblockAt).isEmpty())
        val late = tickAt(drift.detectedAt.plus(config.appealHold))
        assertEquals(1, late.filterIsInstance<MonitorAction.Reblock>().size)
    }

    @Test
    fun `leaving the app doesn't cancel a pending re-block`() {
        val drift = nudgeByScrolling()
        event(InteractionKind.WINDOW_CHANGE, pkg = "com.phoneparent")

        assertTrue(monitor.needsTicking())
        assertEquals(1, tickAt(drift.reblockAt).filterIsInstance<MonitorAction.Reblock>().size)
    }

    @Test
    fun `a grant that ends on its own during the grace window takes the nudge down instead`() {
        nudgeByScrolling()

        val actions = monitor.updateScope(MonitorScope.EMPTY)

        assertEquals(listOf(MonitorAction.Dismiss(INSTAGRAM)), actions)
        assertTrue(tickAt(now.plus(Duration.ofMinutes(5))).isEmpty())
        assertFalse(monitor.needsTicking())
    }

    @Test
    fun `a fresh grant for the same app replaces a pending drift from the old one`() {
        nudgeByScrolling()

        val actions = monitor.updateScope(MonitorScope(mapOf(INSTAGRAM to instagram.copy(batchIds = setOf("b2"))), null))

        assertEquals(listOf(MonitorAction.Dismiss(INSTAGRAM)), actions)
    }

    @Test
    fun `drainPending hands over every pending drift once`() {
        val drift = nudgeByScrolling()

        assertEquals(listOf(drift), monitor.drainPending())
        assertTrue(monitor.drainPending().isEmpty())
        assertTrue(tickAt(drift.reblockAt).none { it is MonitorAction.Reblock })
    }

    @Test
    fun `the screen going off leaves no foreground app to screenshot`() {
        event(InteractionKind.WINDOW_CHANGE)
        monitor.leaveForeground()

        assertNull(monitor.foregroundPackage())
        assertTrue(tickAt(now.plus(Duration.ofMinutes(5))).isEmpty())
    }

    @Test
    fun `nothing needs ticking with nothing monitored`() {
        monitor.updateScope(MonitorScope.EMPTY)

        assertFalse(monitor.needsTicking())
    }

    private fun nudgeByScrolling(): Drift {
        return scroll(Duration.ofSeconds(20)).filterIsInstance<MonitorAction.Nudge>().single().drift
    }

    /** One event every [STEP_MS] for [duration] (a view sends at most one scroll event per 100 ms). */
    private fun scroll(duration: Duration, pkg: String = INSTAGRAM): List<MonitorAction> =
        stream(duration, InteractionKind.SCROLL, pkg)

    private fun type(duration: Duration): List<MonitorAction> = stream(duration, InteractionKind.TEXT_CHANGE, INSTAGRAM)

    private fun stream(duration: Duration, kind: InteractionKind, pkg: String): List<MonitorAction> {
        val end = now.plus(duration)
        val actions = mutableListOf<MonitorAction>()
        while (now.isBefore(end)) {
            actions += monitor.onEvent(InteractionEvent(now, pkg, kind))
            now = now.plusMillis(STEP_MS)
        }
        return actions
    }

    private fun event(kind: InteractionKind, pkg: String = INSTAGRAM): List<MonitorAction> =
        monitor.onEvent(InteractionEvent(now, pkg, kind))

    private fun tickAt(at: Instant): List<MonitorAction> {
        now = at
        return monitor.tick(at)
    }

    private companion object {
        const val INSTAGRAM = "com.instagram.android"
        const val KEYBOARD = "com.google.android.inputmethod.latin"
        const val SYSTEM_UI = "com.android.systemui"
        const val STEP_MS = 200L
        val START: Instant = Instant.parse("2026-09-25T10:00:00Z")
    }
}
