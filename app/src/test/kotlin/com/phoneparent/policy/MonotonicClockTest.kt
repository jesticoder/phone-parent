package com.phoneparent.policy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.Instant

class MonotonicClockTest {

    private var wallNow = Instant.parse("2026-01-01T00:00:00Z")
    private var elapsedRealtimeMs = 1_000_000L
    private val store = InMemoryClockAnchorStore()
    private val clock = MonotonicClock(
        wallClock = { wallNow },
        elapsedRealtimeMillis = { elapsedRealtimeMs },
        anchorStore = store
    )

    @Test
    fun `first call trusts the raw wall clock`() {
        assertEquals(wallNow, clock.now())
    }

    @Test
    fun `normal forward advance passes the raw wall clock through`() {
        clock.now()

        wallNow = wallNow.plus(Duration.ofMinutes(5))
        elapsedRealtimeMs += Duration.ofMinutes(5).toMillis()

        assertEquals(wallNow, clock.now())
    }

    @Test
    fun `a backward wall-clock jump never moves the effective clock backward`() {
        val first = clock.now()

        // Real time passes (elapsed-realtime advances 5 minutes)...
        elapsedRealtimeMs += Duration.ofMinutes(5).toMillis()
        // ...but the wall clock is wound back below its previous reading.
        wallNow = wallNow.minus(Duration.ofDays(1))

        val effective = clock.now()

        assertTrue("effective time must not regress", !effective.isBefore(first))
        assertEquals(first.plus(Duration.ofMinutes(5)), effective)
    }

    @Test
    fun `a rolled-back grant is expired rather than extended`() {
        // Establishes the anchor at the moment of grant, exactly as PolicyEngine.grant() stamps
        // grantedAt from the same clock() it later checks expiry against.
        val grantedAt = clock.now()
        val expiresAt = grantedAt.plus(Duration.ofMinutes(10))

        // Almost the full duration passes for real...
        elapsedRealtimeMs += Duration.ofMinutes(9).toMillis()
        // ...then the wall clock is wound back to just after the grant was made, which would
        // otherwise make the grant look like it has 10 fresh minutes left.
        wallNow = grantedAt.plus(Duration.ofMinutes(1))
        clock.now()

        // A bit more real time passes, enough to cross the original 10-minute deadline (11 real
        // minutes total since the grant).
        elapsedRealtimeMs += Duration.ofMinutes(2).toMillis()
        wallNow = grantedAt.plus(Duration.ofMinutes(2)) // still "before" expiresAt on the raw wall clock

        val effective = clock.now()

        assertTrue("11 real minutes have passed since the grant; it must read as expired", effective.isAfter(expiresAt))
    }

    @Test
    fun `a reboot freezes the effective clock instead of trusting a reset elapsed-realtime`() {
        val first = clock.now()

        // Reboot: elapsedRealtime resets to a small value, far less than the stored anchor.
        elapsedRealtimeMs = 5_000L
        // The wall clock, read right after boot, momentarily looks unchanged.
        val effective = clock.now()

        assertEquals("held at the last known-good reading across the boot gap", first, effective)
    }

    @Test
    fun `after a reboot, forward progress resumes from the frozen reading`() {
        clock.now()
        elapsedRealtimeMs = 5_000L
        val afterBoot = clock.now()

        elapsedRealtimeMs += Duration.ofMinutes(3).toMillis()
        wallNow = wallNow.plus(Duration.ofMinutes(3))

        assertEquals(afterBoot.plus(Duration.ofMinutes(3)), clock.now())
    }

    @Test
    fun `a forward jump later corrected back down never regresses the effective clock`() {
        val first = clock.now()

        // Wall clock erroneously set far into the future.
        wallNow = wallNow.plus(Duration.ofDays(10))
        elapsedRealtimeMs += 1_000
        val afterForwardJump = clock.now()
        assertTrue(afterForwardJump.isAfter(first))

        // User corrects it back to the real, accurate time (barely any real time has passed).
        wallNow = first.plus(Duration.ofSeconds(1))
        elapsedRealtimeMs += 1_000

        val effective = clock.now()

        assertTrue("must not regress even to a now-accurate wall clock", !effective.isBefore(afterForwardJump))
    }
}
