package com.phoneparent.webblock

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EncryptedDnsResolversTest {

    private val list = EncryptedDnsResolvers.blockListFor(setOf("tiktok.com"))

    @Test
    fun `the user's own domains stay blocked`() {
        assertTrue(list.isBlocked("www.tiktok.com"))
    }

    @Test
    fun `Firefox's built-in secure DNS providers are blocked`() {
        assertTrue(list.isBlocked("mozilla.cloudflare-dns.com"))
        assertTrue(list.isBlocked("firefox.dns.nextdns.io"))
    }

    @Test
    fun `Chromium's built-in secure DNS providers are blocked`() {
        assertTrue(list.isBlocked("dns.google"))
        assertTrue(list.isBlocked("chrome.cloudflare-dns.com"))
        assertTrue(list.isBlocked("dns11.quad9.net"))
        assertTrue(list.isBlocked("chromium.dns.nextdns.io"))
        assertTrue(list.isBlocked("doh.opendns.com"))
        assertTrue(list.isBlocked("doh.cleanbrowsing.org"))
    }

    @Test
    fun `Firefox's default-DoH canary is blocked`() {
        assertTrue(list.isBlocked("use-application-dns.net"))
    }

    @Test
    fun `the providers' own sites and ordinary domains are not blocked`() {
        assertFalse(list.isBlocked("google.com"))
        assertFalse(list.isBlocked("www.cloudflare.com"))
        assertFalse(list.isBlocked("quad9.net"))
        assertFalse(list.isBlocked("nextdns.io"))
        assertFalse(list.isBlocked("cleanbrowsing.org"))
        assertFalse(list.isBlocked("example.org"))
    }

    @Test
    fun `every routed resolver address is a dotted IPv4 literal`() {
        // VpnService.Builder.addRoute throws on anything else, and establish() never runs then.
        val octet = "(25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])"
        val ipv4 = Regex("$octet\\.$octet\\.$octet\\.$octet")
        for (address in EncryptedDnsResolvers.ADDRESSES) {
            assertTrue(address, ipv4.matches(address))
        }
    }

}
