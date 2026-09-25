package com.phoneparent.monitor

import com.phoneparent.agent.AgentHarness
import com.phoneparent.agent.DirectPolicyRunner
import com.phoneparent.agent.LogKind
import com.phoneparent.agent.fakeLabeler
import com.phoneparent.policy.OperatingMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration

/**
 * The monitor's reads and re-blocks go through the real PolicyEngine (over the agent harness's
 * fakes): a re-block is an ordinary revoke, so suspend state, the grants table, and the agent's log
 * all agree afterwards.
 */
class MonitorPolicyTest {

    private val h = AgentHarness(mode = OperatingMode.FLEXIBLE)
    private var unlocked = false
    private val policy = MonitorPolicy(
        policyEngine = h.engine,
        purposes = h.purposes,
        policy = DirectPolicyRunner,
        log = h.log,
        labeler = fakeLabeler,
        selfPackage = "com.phoneparent",
        isEmergencyUnlocked = { unlocked },
        clock = h.clock::get,
        zone = { h.zone }
    )

    @Test
    fun `the scope is read from live grants and their stored purpose`() {
        val batchId = h.engine.grant(setOf(TIKTOK), Duration.ofMinutes(20), "a recipe video")
        h.purposes.save(batchId, scrollingExpected = true)

        val app = policy.readScope().apps.getValue(TIKTOK)

        assertEquals(setOf(batchId), app.batchIds)
        assertTrue(app.scrollingExpected)
        unlocked = true
        assertTrue(policy.readScope().isEmpty)
    }

    @Test
    fun `an unreadable store monitors nothing rather than failing`() {
        h.engine.grant(setOf(TIKTOK), Duration.ofMinutes(20), "r")
        h.setupStore.throwOnLoad = true

        assertTrue(policy.readScope().isEmpty)
    }

    @Test
    fun `a nudge and a re-block are logged for the agent, and the re-block suspends the app again`() {
        val batchId = h.engine.grant(setOf(TIKTOK, SPOTIFY), Duration.ofMinutes(20), "message a friend")
        assertFalse(TIKTOK in h.suspendController.suspended)
        val drift = drift(policy.readScope().apps.getValue(TIKTOK))

        policy.recordNudge(drift)
        assertTrue(policy.reblock(drift))

        assertTrue(TIKTOK in h.suspendController.suspended)
        assertTrue("the whole negotiated batch ends", SPOTIFY in h.suspendController.suspended)
        assertTrue(h.engine.activeGrantsSnapshot().isEmpty())
        assertEquals(listOf(LogKind.DRIFT, LogKind.REBLOCKED), h.log.kinds())
        assertTrue(h.log.entries[0].text.contains("TikTok (grant_id=$batchId): sustained scrolling"))
        assertTrue(h.log.entries[0].text.contains("\"message a friend\""))
        assertEquals(batchId, h.log.entries[1].batchId)
    }

    @Test
    fun `re-blocking a grant that already ended does nothing and logs nothing`() {
        val batchId = h.engine.grant(setOf(TIKTOK), Duration.ofMinutes(20), "r")
        val drift = drift(policy.readScope().apps.getValue(TIKTOK))
        h.engine.revoke(batchId)

        assertFalse(policy.reblock(drift))
        assertTrue(h.log.entries.isEmpty())
    }

    @Test
    fun `the nudge and the appeal carry the drift context`() {
        h.engine.grant(setOf(TIKTOK), Duration.ofMinutes(20), "message a friend")
        val drift = drift(policy.readScope().apps.getValue(TIKTOK))

        assertTrue(policy.nudgeText(drift).contains("TikTok"))
        assertTrue(policy.nudgeText(drift).contains("17:31"))
        assertTrue(policy.appealPrompt(drift).startsWith("Appeal: you flagged TikTok for scrolling (grant for \"message a friend\")"))
    }

    private fun drift(app: MonitoredApp) =
        Drift(app, DriftCause.SCROLLING, h.clock.now, h.clock.now.plus(MonitorConfig.DEFAULT.nudgeGrace))

    private companion object {
        const val TIKTOK = "com.zhiliaoapp.musically"
        const val SPOTIFY = "com.spotify.music"
    }
}
