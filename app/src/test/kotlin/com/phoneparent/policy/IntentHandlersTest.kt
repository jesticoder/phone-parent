package com.phoneparent.policy

import org.junit.Assert.assertEquals
import org.junit.Test

class IntentHandlersTest {

    @Test
    fun `single handler is whitelisted`() {
        val packages = IntentHandlers.packagesFor("com.example.camera") {
            fail("queryIntentActivities must not be needed when a real default resolves")
        }

        assertEquals(setOf("com.example.camera"), packages)
    }

    @Test
    fun `resolver sentinel falls back to every handler`() {
        val packages = IntentHandlers.packagesFor(IntentHandlers.RESOLVER) {
            listOf("com.example.camera", "com.example.othercamera")
        }

        assertEquals(setOf("com.example.camera", "com.example.othercamera"), packages)
    }

    @Test
    fun `resolver sentinel is never whitelisted itself`() {
        val packages = IntentHandlers.packagesFor(IntentHandlers.RESOLVER) {
            listOf(IntentHandlers.RESOLVER, "com.example.camera")
        }

        assertEquals(setOf("com.example.camera"), packages)
    }

    @Test
    fun `no handler installed resolves to nothing`() {
        val packages = IntentHandlers.packagesFor(null) { emptyList() }

        assertEquals(emptySet<String>(), packages)
    }

    private fun fail(message: String): Nothing = throw AssertionError(message)
}
