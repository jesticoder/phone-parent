package com.phoneparent.agent

import com.phoneparent.policy.FakePolicySetupStore
import com.phoneparent.policy.OperatingMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.Instant

class ContextBuilderTest {

    @Test
    fun `the profile is identical whatever the clock, grants, usage, or log say`() {
        val h = AgentHarness()
        val before = h.contextBuilder.build()

        h.engine.grant(setOf("com.spotify.music"), Duration.ofMinutes(20), "run")
        h.log.append(LogEntry(h.clock.now, "n", LogKind.CLAIM, "\"need Spotify\""))
        h.usage.summary = UsageSummary(mapOf("com.zhiliaoapp.musically" to Duration.ofMinutes(95)), 40, 6)
        h.clock.now = h.clock.now.plus(Duration.ofHours(5))
        val after = h.contextBuilder.build()

        assertEquals(before.profile, after.profile)
        assertTrue(before.situation != after.situation)
    }

    @Test
    fun `flexible mode puts the user's goals in the profile`() {
        val profile = AgentHarness(mode = OperatingMode.FLEXIBLE).contextBuilder.build().profile

        assertTrue(profile.contains("<user_goals>\nLess short video."))
        assertTrue(profile.contains("Mode: AI-steered flexible"))
        assertTrue("the goals document's hard limits are held", profile.contains("hard limits are what they decided never to be granted"))
        assertTrue(profile.contains("Settings = com.android.settings"))
    }

    @Test
    fun `the situation summarises time, grants, usage, unlocks, DND, contacts, grantable apps, and the log`() {
        val h = AgentHarness()
        val batchId = h.engine.grant(setOf("com.spotify.music"), Duration.ofMinutes(20), "run")
        h.usage.summary = UsageSummary(
            mapOf(
                "com.zhiliaoapp.musically" to Duration.ofMinutes(95),
                "com.google.android.apps.maps" to Duration.ofMinutes(12)
            ),
            unlocksToday = 40,
            unlocksLastHour = 6
        )
        h.contacts.add(ContactAllowance("Anna", "text", h.clock.now, h.clock.now.plus(Duration.ofMinutes(30))))
        h.log.append(LogEntry(h.clock.now.minus(Duration.ofMinutes(10)), "n", LogKind.CLAIM, "\"just 10 minutes\""))
        h.log.append(LogEntry(h.clock.now.minus(Duration.ofMinutes(10)), "n", LogKind.GRANTED, "Spotify for 20 min", batchId))

        val situation = h.contextBuilder.situation()

        assertTrue(situation.contains("Local time: Monday 2026-09-21 17:30 (evening)"))
        assertTrue(situation.contains("grant_id=$batchId: Spotify = com.spotify.music, 20 min left, reason: \"run\""))
        assertTrue(situation.contains("1h 47m in apps; most: TikTok 1h 35m, Maps 12m"))
        assertTrue(situation.contains("Unlocks: 40 today, 6 in the last hour"))
        assertTrue(situation.contains("Requests to you: 1 in the last hour (1 granted)"))
        assertTrue(situation.contains("Do Not Disturb: off"))
        assertTrue(situation.contains("Contacts allowed through: Anna until 18:00"))
        assertTrue(situation.contains("- TikTok = com.zhiliaoapp.musically"))
        assertFalse("never-blocked apps are not grantable", situation.contains("- Settings = com.android.settings"))
        assertTrue(situation.contains("Mon 17:20 user said: \"just 10 minutes\""))
    }

    @Test
    fun `the notification gate is reported idle, active, or unavailable`() {
        val h = AgentHarness()

        assertTrue(h.contextBuilder.situation().contains("Notification gate: idle"))

        h.contacts.add(ContactAllowance("Anna", "text", h.clock.now, h.clock.now.plus(Duration.ofMinutes(30))))
        assertTrue(h.contextBuilder.situation().contains("Notification gate: holding non-priority notifications"))

        h.gateStatus.available = false
        assertTrue(h.contextBuilder.situation().contains("Notification gate: unavailable (notification access not granted"))
    }

    @Test
    fun `usage without usage access is reported unknown, not zero`() {
        val situation = AgentHarness().contextBuilder.situation()

        assertTrue(situation.contains("Usage today: unknown (usage access not granted)"))
        assertTrue(situation.contains("Unlocks: unknown"))
    }

    @Test
    fun `log entries outside the window are not sent`() {
        val h = AgentHarness()
        h.log.append(LogEntry(h.clock.now.minus(AgentConfig.LOG_WINDOW).minusSeconds(1), "n", LogKind.CLAIM, "\"ancient\""))

        assertFalse(h.contextBuilder.situation().contains("ancient"))
    }

    @Test
    fun `before setup there is no prompt to build`() {
        val h = AgentHarness()
        val builder = ContextBuilder(
            policyEngine = com.phoneparent.policy.PolicyEngine(
                h.packageEnumerator, FakePolicySetupStore(), h.grantStore, h.suspendController, h.expiryScheduler
            ),
            packageEnumerator = h.packageEnumerator,
            labeler = fakeLabeler,
            usageSource = h.usage,
            dnd = h.dnd,
            contacts = h.contacts,
            log = h.log,
            policy = DirectPolicyRunner
        )

        assertThrows(SetupIncompleteException::class.java) { builder.build() }
    }

    @Test
    fun `flexible mode tells the agent whether behaviour monitoring is on, commitment mode says nothing`() {
        val h = AgentHarness(mode = OperatingMode.FLEXIBLE)
        assertTrue(h.contextBuilder.situation().contains("Behaviour monitoring: off (the accessibility service isn't enabled"))
        h.monitoringStatus.enabled = true
        assertTrue(h.contextBuilder.situation().contains("Behaviour monitoring: on"))

        val commitment = AgentHarness(mode = OperatingMode.COMMITMENT)
        commitment.monitoringStatus.enabled = true
        assertFalse(commitment.contextBuilder.situation().contains("Behaviour monitoring"))
    }

    @Test
    fun `drift events show in the log, and the flexible profile explains drift and appeals`() {
        val h = AgentHarness(mode = OperatingMode.FLEXIBLE)
        h.log.append(LogEntry(h.clock.now, "monitor-1", LogKind.DRIFT, "Instagram (grant_id=b1): sustained scrolling", "b1"))
        h.log.append(LogEntry(h.clock.now, "monitor-2", LogKind.REBLOCKED, "Instagram re-blocked after drift (scrolling)", "b1"))

        val prompt = h.contextBuilder.build()

        assertTrue(prompt.situation.contains("monitor flagged drift: Instagram (grant_id=b1): sustained scrolling"))
        assertTrue(prompt.situation.contains("monitor re-blocked: Instagram re-blocked after drift (scrolling)"))
        assertTrue(prompt.profile.contains("\"Appeal:\""))
        assertFalse(AgentHarness(mode = OperatingMode.COMMITMENT).contextBuilder.build().profile.contains("Appeal:"))
    }
}
