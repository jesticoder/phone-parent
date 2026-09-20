package com.phoneparent.policy

import org.junit.Assert.assertEquals
import org.junit.Test

class IntentHandlersTest {

    private val systemPackages = setOf(
        "com.example.camera",
        "com.example.othercamera",
        IntentHandlers.RESOLVER
    )

    private fun packagesFor(defaultPackage: String?, handlers: () -> List<String>) =
        IntentHandlers.packagesFor(defaultPackage, handlers) { it in systemPackages }

    @Test
    fun `single system handler is whitelisted`() {
        val packages = packagesFor("com.example.camera") {
            fail("queryIntentActivities must not be needed when a real default resolves")
        }

        assertEquals(setOf("com.example.camera"), packages)
    }

    @Test
    fun `resolver sentinel falls back to every system handler`() {
        val packages = packagesFor(IntentHandlers.RESOLVER) {
            listOf("com.example.camera", "com.example.othercamera")
        }

        assertEquals(setOf("com.example.camera", "com.example.othercamera"), packages)
    }

    @Test
    fun `resolver sentinel is never whitelisted itself`() {
        val packages = packagesFor(IntentHandlers.RESOLVER) {
            listOf(IntentHandlers.RESOLVER, "com.example.camera")
        }

        assertEquals(setOf("com.example.camera"), packages)
    }

    @Test
    fun `installed third-party handler does not whitelist itself`() {
        val packages = packagesFor(IntentHandlers.RESOLVER) {
            listOf("com.example.camera", "com.owner.sideloaded")
        }

        assertEquals(setOf("com.example.camera"), packages)
    }

    @Test
    fun `third-party package set as the default is not whitelisted`() {
        val packages = packagesFor("com.owner.sideloaded") { emptyList() }

        assertEquals(emptySet<String>(), packages)
    }

    @Test
    fun `no handler installed resolves to nothing`() {
        val packages = packagesFor(null) { emptyList() }

        assertEquals(emptySet<String>(), packages)
    }

    private fun fail(message: String): Nothing = throw AssertionError(message)
}
