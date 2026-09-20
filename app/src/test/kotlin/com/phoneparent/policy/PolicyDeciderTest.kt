package com.phoneparent.policy

import org.junit.Assert.assertEquals
import org.junit.Test

class PolicyDeciderTest {

    @Test
    fun `app with no grant and not whitelisted is suspended`() {
        val decision = PolicyDecider.decide(
            launchablePackages = setOf("com.example.social"),
            dynamicWhitelist = emptySet(),
            configuredWhitelist = emptySet(),
            activeGrantPackages = emptySet()
        )

        assertEquals(setOf("com.example.social"), decision.suspended)
        assertEquals(emptySet<String>(), decision.allowed)
    }

    @Test
    fun `grant unsuspends exactly its packages and nothing else`() {
        val decision = PolicyDecider.decide(
            launchablePackages = setOf("com.example.a", "com.example.b", "com.example.c"),
            dynamicWhitelist = emptySet(),
            configuredWhitelist = emptySet(),
            activeGrantPackages = setOf("com.example.a")
        )

        assertEquals(setOf("com.example.a"), decision.allowed)
        assertEquals(setOf("com.example.b", "com.example.c"), decision.suspended)
    }

    @Test
    fun `dynamically whitelisted apps are never suspended even without a grant`() {
        val decision = PolicyDecider.decide(
            launchablePackages = setOf("com.example.dialer", "com.example.social"),
            dynamicWhitelist = setOf("com.example.dialer"),
            configuredWhitelist = emptySet(),
            activeGrantPackages = emptySet()
        )

        assertEquals(setOf("com.example.dialer"), decision.allowed)
        assertEquals(setOf("com.example.social"), decision.suspended)
    }

    @Test
    fun `configured whitelist (banking) apps are never suspended`() {
        val decision = PolicyDecider.decide(
            launchablePackages = setOf("com.example.bank", "com.example.social"),
            dynamicWhitelist = emptySet(),
            configuredWhitelist = setOf("com.example.bank"),
            activeGrantPackages = emptySet()
        )

        assertEquals(setOf("com.example.bank"), decision.allowed)
        assertEquals(setOf("com.example.social"), decision.suspended)
    }

    @Test
    fun `a package that is both whitelisted and granted is allowed once, not double counted`() {
        val decision = PolicyDecider.decide(
            launchablePackages = setOf("com.example.dialer"),
            dynamicWhitelist = setOf("com.example.dialer"),
            configuredWhitelist = emptySet(),
            activeGrantPackages = setOf("com.example.dialer")
        )

        assertEquals(setOf("com.example.dialer"), decision.allowed)
        assertEquals(emptySet<String>(), decision.suspended)
    }

    @Test
    fun `a granted package no longer launchable is not surfaced as allowed`() {
        // Guards against decide() ever suspending/unsuspending a package the caller didn't ask
        // about (e.g. one that was uninstalled since the grant was made).
        val decision = PolicyDecider.decide(
            launchablePackages = setOf("com.example.b"),
            dynamicWhitelist = emptySet(),
            configuredWhitelist = emptySet(),
            activeGrantPackages = setOf("com.example.a", "com.example.b")
        )

        assertEquals(setOf("com.example.b"), decision.allowed)
        assertEquals(emptySet<String>(), decision.suspended)
    }
}
