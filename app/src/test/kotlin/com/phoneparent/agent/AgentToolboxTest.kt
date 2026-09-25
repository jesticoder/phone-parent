package com.phoneparent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration

/** Tool dispatch and input validation, straight through the toolbox (no model in the loop). */
class AgentToolboxTest {

    private val h = AgentHarness()

    @Test
    fun `grant_apps grants several apps as one time-boxed batch`() {
        val outcome = h.call(
            AgentTools.GRANT_APPS,
            mapOf("packages" to listOf("com.spotify.music", "com.google.android.apps.maps"), "minutes" to 120, "reason" to "out with friends")
        )

        assertFalse(outcome.content, outcome.isError)
        val grants = h.engine.activeGrantsSnapshot()
        assertEquals(setOf("com.spotify.music", "com.google.android.apps.maps"), grants.map { it.packageName }.toSet())
        assertEquals(1, grants.map { it.batchId }.distinct().size)
        assertTrue(outcome.content.contains("grant_id=${grants.first().batchId}"))
        assertTrue(h.expiryScheduler.armed.containsKey(grants.first().batchId))
    }

    @Test
    fun `grant_apps refuses windows over the cap, zero, and fractions`() {
        listOf(AgentConfig.MAX_GRANT_MINUTES + 1, 0, 2.5, "30").forEach { minutes ->
            val outcome = h.call(
                AgentTools.GRANT_APPS,
                mapOf("packages" to listOf("com.spotify.music"), "minutes" to minutes, "reason" to "r")
            )
            assertTrue("minutes=$minutes", outcome.isError)
        }
        assertTrue(h.engine.activeGrantsSnapshot().isEmpty())
    }

    @Test
    fun `grant_apps refuses unknown and never-blocked packages without granting any of the batch`() {
        val unknown = h.call(
            AgentTools.GRANT_APPS,
            mapOf("packages" to listOf("com.spotify.music", "com.evil.fake"), "minutes" to 10, "reason" to "r")
        )
        val alwaysOn = h.call(
            AgentTools.GRANT_APPS,
            mapOf("packages" to listOf("com.android.settings"), "minutes" to 10, "reason" to "r")
        )

        assertTrue(unknown.isError)
        assertTrue(unknown.content.contains("com.evil.fake"))
        assertTrue(alwaysOn.isError)
        assertTrue(h.engine.activeGrantsSnapshot().isEmpty())
        assertTrue("com.spotify.music" in h.suspendController.suspended)
    }

    @Test
    fun `grant_apps refuses missing or malformed fields`() {
        listOf(
            mapOf("minutes" to 10, "reason" to "r"),
            mapOf("packages" to "com.spotify.music", "minutes" to 10, "reason" to "r"),
            mapOf("packages" to emptyList<String>(), "minutes" to 10, "reason" to "r"),
            mapOf("packages" to listOf("com.spotify.music"), "minutes" to 10, "reason" to "  ")
        ).forEach { input -> assertTrue(input.toString(), h.call(AgentTools.GRANT_APPS, input).isError) }
        assertTrue(h.call(AgentTools.GRANT_APPS, null).isError)
    }

    @Test
    fun `revoke ends an active grant early and re-suspends it`() {
        h.call(AgentTools.GRANT_APPS, mapOf("packages" to listOf("com.spotify.music"), "minutes" to 60, "reason" to "r"))
        val batchId = h.engine.activeGrantsSnapshot().single().batchId

        val outcome = h.call(AgentTools.REVOKE, mapOf("grant_id" to batchId))

        assertFalse(outcome.isError)
        assertTrue(h.engine.activeGrantsSnapshot().isEmpty())
        assertTrue("com.spotify.music" in h.suspendController.suspended)
        assertEquals(LogKind.REVOKED, h.log.kinds().last())
        assertEquals(batchId, h.log.entries.last().batchId)
    }

    @Test
    fun `revoke refuses an id that isn't an active grant`() {
        assertTrue(h.call(AgentTools.REVOKE, mapOf("grant_id" to "nope")).isError)
    }

    @Test
    fun `allow_contact records a time-boxed allowance and widens priority DND to contacts`() {
        h.dnd.set(DndMode.PRIORITY, PrioritySenders.STARRED)

        val outcome = h.call(AgentTools.ALLOW_CONTACT, mapOf("contact_name" to "Anna", "minutes" to 60, "reason" to "waiting for a text"))

        assertFalse(outcome.isError)
        val allowance = h.contacts.active(h.clock.now).single()
        assertEquals("Anna", allowance.contactName)
        assertEquals(h.clock.now.plus(Duration.ofMinutes(60)), allowance.expiresAt)
        assertEquals(PrioritySenders.CONTACTS, h.dnd.senders)
        assertEquals(LogKind.CONTACT_ALLOWED, h.log.kinds().last())
        assertTrue(h.contacts.active(h.clock.now.plus(Duration.ofMinutes(61))).isEmpty())
    }

    @Test
    fun `allow_contact refuses windows over its cap`() {
        val outcome = h.call(
            AgentTools.ALLOW_CONTACT,
            mapOf("contact_name" to "Anna", "minutes" to AgentConfig.MAX_CONTACT_MINUTES + 1, "reason" to "r")
        )
        assertTrue(outcome.isError)
        assertTrue(h.contacts.allowances.isEmpty())
    }

    @Test
    fun `set_dnd sets the mode, defaulting priority senders to starred`() {
        val outcome = h.call(AgentTools.SET_DND, mapOf("mode" to "priority"))

        assertFalse(outcome.isError)
        assertEquals(DndMode.PRIORITY, h.dnd.mode)
        assertEquals(PrioritySenders.STARRED, h.dnd.senders)
        assertEquals(LogKind.DND_SET, h.log.kinds().last())
    }

    @Test
    fun `set_dnd reports missing DND access and unknown modes as errors`() {
        assertTrue(h.call(AgentTools.SET_DND, mapOf("mode" to "party")).isError)
        h.dnd.accessGranted = false
        val outcome = h.call(AgentTools.SET_DND, mapOf("mode" to "off"))
        assertTrue(outcome.isError)
        assertTrue(outcome.content.contains("access"))
        assertFalse(LogKind.DND_SET in h.log.kinds())
    }

    @Test
    fun `get_context returns the fresh situation including its own grants`() {
        h.call(AgentTools.GRANT_APPS, mapOf("packages" to listOf("com.spotify.music"), "minutes" to 30, "reason" to "gym"))

        val outcome = h.call(AgentTools.GET_CONTEXT, emptyMap())

        assertFalse(outcome.isError)
        assertTrue(outcome.content.contains("Spotify = com.spotify.music, 30 min left"))
    }

    @Test
    fun `an unknown tool is an error result, not a crash`() {
        assertTrue(h.call("format_phone", emptyMap()).isError)
    }

    @Test
    fun `grant_apps records scrolling_expected for the monitor, defaulting to false`() {
        h.call(
            AgentTools.GRANT_APPS,
            mapOf("packages" to listOf("com.spotify.music"), "minutes" to 20, "reason" to "run")
        )
        val browse = h.call(
            AgentTools.GRANT_APPS,
            mapOf(
                "packages" to listOf("com.google.android.apps.maps"), "minutes" to 20,
                "reason" to "browse cafes nearby", "scrolling_expected" to true
            )
        )

        assertFalse(browse.content, browse.isError)
        val batches = h.engine.activeGrantsSnapshot().associate { it.packageName to it.batchId }
        assertEquals(false, h.purposes.scrolling[batches.getValue("com.spotify.music")])
        assertEquals(true, h.purposes.scrolling[batches.getValue("com.google.android.apps.maps")])
        assertTrue(h.log.entries.last().text.contains("scrolling expected"))
    }

    @Test
    fun `grant_apps refuses a scrolling_expected that isn't a boolean`() {
        val outcome = h.call(
            AgentTools.GRANT_APPS,
            mapOf("packages" to listOf("com.spotify.music"), "minutes" to 20, "reason" to "r", "scrolling_expected" to "yes")
        )

        assertTrue(outcome.isError)
        assertTrue(h.engine.activeGrantsSnapshot().isEmpty())
    }
}
