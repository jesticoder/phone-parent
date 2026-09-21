package com.phoneparent.agent

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Duration
import java.time.Instant

class UsageAggregatorTest {

    private val start = Instant.parse("2026-09-21T00:00:00Z")
    private val now = start.plus(Duration.ofHours(10))

    private fun at(minutes: Long) = start.plus(Duration.ofMinutes(minutes))

    @Test
    fun `foreground time sums resumed-to-paused spans per package`() {
        val summary = UsageAggregator.aggregate(
            listOf(
                UsageEvent(at(10), UsageEvent.Type.RESUMED, "a"),
                UsageEvent(at(25), UsageEvent.Type.PAUSED, "a"),
                UsageEvent(at(30), UsageEvent.Type.RESUMED, "a"),
                UsageEvent(at(35), UsageEvent.Type.PAUSED, "a"),
                UsageEvent(at(40), UsageEvent.Type.RESUMED, "b"),
                UsageEvent(at(41), UsageEvent.Type.PAUSED, "b")
            ),
            start, now
        )

        assertEquals(Duration.ofMinutes(20), summary.foregroundByPackage["a"])
        assertEquals(Duration.ofMinutes(1), summary.foregroundByPackage["b"])
    }

    @Test
    fun `an app still in the foreground counts up to now, and time before the window is clipped`() {
        val summary = UsageAggregator.aggregate(
            listOf(
                UsageEvent(start.minus(Duration.ofMinutes(30)), UsageEvent.Type.RESUMED, "a"),
                UsageEvent(at(15), UsageEvent.Type.PAUSED, "a"),
                UsageEvent(now.minus(Duration.ofMinutes(5)), UsageEvent.Type.RESUMED, "b")
            ),
            start, now
        )

        assertEquals(Duration.ofMinutes(15), summary.foregroundByPackage["a"])
        assertEquals(Duration.ofMinutes(5), summary.foregroundByPackage["b"])
    }

    @Test
    fun `unlocks are counted for the day and the last hour`() {
        val summary = UsageAggregator.aggregate(
            listOf(
                UsageEvent(at(60), UsageEvent.Type.UNLOCKED, "android"),
                UsageEvent(now.minus(Duration.ofMinutes(50)), UsageEvent.Type.UNLOCKED, "android"),
                UsageEvent(now.minus(Duration.ofMinutes(5)), UsageEvent.Type.UNLOCKED, "android")
            ),
            start, now
        )

        assertEquals(3, summary.unlocksToday)
        assertEquals(2, summary.unlocksLastHour)
    }
}
