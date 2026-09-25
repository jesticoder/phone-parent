package com.phoneparent.monitor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Duration
import java.time.Instant

/**
 * The on-device interaction signal, against event patterns like the ones the monitoring prototype
 * recorded on the emulator: 25 scroll events and no text changes in 5 s of Chrome scrolling, and 26
 * text changes with one stray scroll while typing a YouTube search.
 */
class InteractionClassifierTest {

    private val t0 = Instant.parse("2026-09-25T10:00:00Z")
    private val classifier = InteractionClassifier()

    @Test
    fun `nothing is classified before the first event`() {
        assertNull(classifier.classify(t0))
    }

    @Test
    fun `a burst of scrolling is active scrolling`() {
        repeat(25) { i -> record(ms = i * 200L, kind = InteractionKind.SCROLL) }

        assertEquals(InteractionState.ACTIVE_SCROLLING, classifier.classify(t0.plusMillis(5_000)))
    }

    @Test
    fun `typing with a stray scroll is composing`() {
        repeat(26) { i -> record(ms = i * 180L, kind = InteractionKind.TEXT_CHANGE) }
        record(ms = 2_000, kind = InteractionKind.SCROLL)

        assertEquals(InteractionState.COMPOSING, classifier.classify(t0.plusMillis(5_000)))
    }

    @Test
    fun `composing wins even when typing scrolls a lot`() {
        repeat(10) { i -> record(ms = i * 300L, kind = InteractionKind.SCROLL) }
        repeat(4) { i -> record(ms = 3_000 + i * 300L, kind = InteractionKind.TEXT_CHANGE) }

        assertEquals(InteractionState.COMPOSING, classifier.classify(t0.plusMillis(4_500)))
    }

    @Test
    fun `a flick or two is light interaction, not scrolling`() {
        repeat(3) { i -> record(ms = i * 250L, kind = InteractionKind.SCROLL) }
        record(ms = 4_000, kind = InteractionKind.TAP)

        assertEquals(InteractionState.INTERACTING, classifier.classify(t0.plusMillis(5_000)))
    }

    @Test
    fun `no activity for the dwell threshold is passive dwell, and any activity ends it`() {
        record(ms = 0, kind = InteractionKind.WINDOW_CHANGE)
        val dwell = MonitorConfig.DEFAULT.passiveDwellAfter

        assertEquals(InteractionState.INTERACTING, classifier.classify(t0.plus(dwell).minusMillis(1)))
        assertEquals(InteractionState.PASSIVE_DWELL, classifier.classify(t0.plus(dwell)))

        record(ms = dwell.toMillis() + 1_000, kind = InteractionKind.TAP)
        assertEquals(InteractionState.INTERACTING, classifier.classify(t0.plus(dwell).plusMillis(2_000)))
    }

    @Test
    fun `scrolling fades out of the window once it stops`() {
        repeat(20) { i -> record(ms = i * 250L, kind = InteractionKind.SCROLL) }
        val window = MonitorConfig.DEFAULT.classifierWindow

        assertEquals(InteractionState.INTERACTING, classifier.classify(t0.plusMillis(5_000).plus(window)))
    }

    @Test
    fun `switching apps starts over`() {
        repeat(25) { i -> record(ms = i * 200L, kind = InteractionKind.SCROLL) }
        record(ms = 5_000, kind = InteractionKind.WINDOW_CHANGE, pkg = "com.example.other")

        assertEquals("com.example.other", classifier.packageName)
        assertEquals(InteractionState.INTERACTING, classifier.classify(t0.plusMillis(5_100)))
    }

    @Test
    fun `reset forgets the app`() {
        record(ms = 0, kind = InteractionKind.SCROLL)
        classifier.reset()

        assertNull(classifier.packageName)
        assertNull(classifier.classify(t0.plus(Duration.ofMinutes(5))))
    }

    private fun record(ms: Long, kind: InteractionKind, pkg: String = "com.instagram.android") {
        classifier.record(InteractionEvent(t0.plusMillis(ms), pkg, kind))
    }
}
