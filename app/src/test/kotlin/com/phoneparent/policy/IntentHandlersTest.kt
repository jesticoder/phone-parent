package com.phoneparent.policy

import org.junit.Assert.assertEquals
import org.junit.Test

class IntentHandlersTest {

    private val systemPackages = setOf("com.android.camera", "com.android.camera2")

    private fun whitelisted(vararg handlers: String) =
        IntentHandlers.systemHandlers(handlers.toList()) { it in systemPackages }

    @Test
    fun `the only system handler is whitelisted`() {
        assertEquals(setOf("com.android.camera"), whitelisted("com.android.camera"))
    }

    @Test
    fun `every system handler is whitelisted when no default is set`() {
        assertEquals(
            setOf("com.android.camera", "com.android.camera2"),
            whitelisted("com.android.camera", "com.android.camera2")
        )
    }

    @Test
    fun `a system handler survives a third-party handler set as the user default`() {
        assertEquals(
            setOf("com.android.camera"),
            whitelisted("com.owner.cam", "com.android.camera")
        )
    }

    @Test
    fun `a third-party handler alone whitelists nothing`() {
        assertEquals(emptySet<String>(), whitelisted("com.owner.cam"))
    }

    @Test
    fun `no handler installed resolves to nothing`() {
        assertEquals(emptySet<String>(), whitelisted())
    }
}
