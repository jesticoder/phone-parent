package com.phoneparent.monitor

import com.phoneparent.policy.Grant
import com.phoneparent.policy.GrantStatus
import com.phoneparent.policy.NeverBlockedEntry
import com.phoneparent.policy.OperatingMode
import com.phoneparent.policy.PolicySetup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.Instant

/** Who may be watched: only live grants, only in flexible mode, never the never-blocked list or this app. */
class MonitorScopeTest {

    private val now = Instant.parse("2026-09-25T10:00:00Z")

    private fun setup(mode: OperatingMode) = PolicySetup(
        mode = mode,
        goals = if (mode == OperatingMode.FLEXIBLE) "Less short video." else null,
        entries = setOf(
            NeverBlockedEntry(SELF, pinned = true),
            NeverBlockedEntry("com.example.dialer", pinned = true),
            NeverBlockedEntry("com.example.sms", pinned = false)
        ),
        completedAt = now
    )

    private fun grant(batch: String, pkg: String, reason: String = "r", grantedMinutesAgo: Long = 5, minutesLeft: Long = 20) = Grant(
        batchId = batch,
        packageName = pkg,
        reason = reason,
        grantedAt = now.minus(Duration.ofMinutes(grantedMinutesAgo)),
        expiresAt = now.plus(Duration.ofMinutes(minutesLeft)),
        status = GrantStatus.ACTIVE
    )

    @Test
    fun `flexible mode watches exactly the apps under a live grant`() {
        val scope = compute(
            OperatingMode.FLEXIBLE,
            listOf(grant("b1", INSTAGRAM, "DMs"), grant("b2", "com.spotify.music"), grant("old", "com.example.game", minutesLeft = -1))
        )

        assertEquals(setOf(INSTAGRAM, "com.spotify.music"), scope.apps.keys)
        assertEquals("Less short video.", scope.goals)
        assertEquals("DMs", scope.apps.getValue(INSTAGRAM).reason)
    }

    @Test
    fun `commitment mode, no setup, or an emergency unlock watch nothing`() {
        val grants = listOf(grant("b1", INSTAGRAM))

        assertTrue(compute(OperatingMode.COMMITMENT, grants).isEmpty)
        assertTrue(MonitorScope.compute(null, grants, emptySet(), SELF, false, now).isEmpty)
        assertTrue(compute(OperatingMode.FLEXIBLE, grants, unlocked = true).isEmpty)
    }

    @Test
    fun `never-blocked packages and this app are never watched, even with a grant row`() {
        val scope = compute(OperatingMode.FLEXIBLE, listOf(grant("b1", "com.example.sms"), grant("b2", SELF)))

        assertTrue(scope.isEmpty)
    }

    @Test
    fun `several grants for one app merge, and any that expected scrolling counts`() {
        val scope = compute(
            OperatingMode.FLEXIBLE,
            listOf(
                grant("b1", INSTAGRAM, "DMs", grantedMinutesAgo = 20, minutesLeft = 40),
                grant("b2", INSTAGRAM, "browse a shop", grantedMinutesAgo = 2, minutesLeft = 10)
            ),
            scrolling = setOf("b2")
        )

        val app = scope.apps.getValue(INSTAGRAM)
        assertEquals(setOf("b1", "b2"), app.batchIds)
        assertEquals("browse a shop", app.reason)
        assertTrue(app.scrollingExpected)
        assertEquals(now.plus(Duration.ofMinutes(40)), app.expiresAt)
    }

    private fun compute(
        mode: OperatingMode,
        grants: List<Grant>,
        scrolling: Set<String> = emptySet(),
        unlocked: Boolean = false
    ) = MonitorScope.compute(setup(mode), grants, scrolling, SELF, unlocked, now)

    private companion object {
        const val SELF = "com.phoneparent"
        const val INSTAGRAM = "com.instagram.android"
    }
}
