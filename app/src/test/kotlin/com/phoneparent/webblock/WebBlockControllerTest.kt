package com.phoneparent.webblock

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebBlockControllerTest {

    private class FakePrefs(var domains: Set<String> = emptySet()) : WebBlockPrefs {
        override fun blockedDomains(): Set<String> = domains
        override fun setBlockedDomains(domains: Set<String>) {
            this.domains = domains
        }
    }

    private class FakeVpn : AlwaysOnVpn {
        var enabled = false
        var enableCalls = 0
        override fun enable() {
            enabled = true
            enableCalls++
        }
        override fun disable() {
            enabled = false
        }
    }

    private val prefs = FakePrefs(setOf("tiktok.com"))
    private val vpn = FakeVpn()
    private val controller = WebBlockController(prefs, vpn)

    @Test
    fun `a configured blocklist activates the always-on VPN`() {
        controller.activateIfConfigured(unlocked = false)

        assertTrue(vpn.enabled)
    }

    @Test
    fun `an empty blocklist does not activate the VPN`() {
        prefs.domains = emptySet()

        controller.activateIfConfigured(unlocked = false)

        assertEquals(0, vpn.enableCalls)
    }

    @Test
    fun `the emergency unlock turns WebBlock off and later starts do not turn it back on`() {
        controller.activateIfConfigured(unlocked = false)

        controller.lift()
        controller.activateIfConfigured(unlocked = true)

        assertFalse(vpn.enabled)
        assertEquals(1, vpn.enableCalls)
    }

    @Test
    fun `after setup removing a domain is refused and nothing is saved`() {
        val saved = controller.updateBlocklist("instagram.com", isSetUp = true, unlocked = false)

        assertFalse(saved)
        assertEquals(setOf("tiktok.com"), prefs.domains)
        assertEquals(0, vpn.enableCalls)
    }

    @Test
    fun `after setup adding a domain is saved and activates WebBlock immediately`() {
        val saved = controller.updateBlocklist("tiktok.com\ninstagram.com", isSetUp = true, unlocked = false)

        assertTrue(saved)
        assertEquals(setOf("tiktok.com", "instagram.com"), prefs.domains)
        assertTrue(vpn.enabled)
    }

    @Test
    fun `re-saving the same domains with different case or separators is not a removal`() {
        val saved = controller.updateBlocklist("TikTok.com. , instagram.com", isSetUp = true, unlocked = false)

        assertTrue(saved)
        assertEquals(setOf("tiktok.com", "instagram.com"), prefs.domains)
    }

    @Test
    fun `before setup the blocklist can be edited freely`() {
        val saved = controller.updateBlocklist("", isSetUp = false, unlocked = false)

        assertTrue(saved)
        assertEquals(emptySet<String>(), prefs.domains)
    }

    @Test
    fun `after the emergency unlock removals are allowed but WebBlock stays off`() {
        val saved = controller.updateBlocklist("instagram.com", isSetUp = true, unlocked = true)

        assertTrue(saved)
        assertEquals(setOf("instagram.com"), prefs.domains)
        assertEquals(0, vpn.enableCalls)
    }
}
