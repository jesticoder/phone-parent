package com.phoneparent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class LauncherTilesTest {

    @Test
    fun `own package is never a tile even though it is always accessible`() {
        val accessible = setOf("com.phoneparent", "com.android.dialer", "com.example.bank")

        val tiles = LauncherTiles.tilePackages(accessible, ownPackage = "com.phoneparent")

        assertFalse(
            "the boring HOME must never surface a tap-path back into the hand-grant/revoke screen",
            "com.phoneparent" in tiles
        )
        assertEquals(setOf("com.android.dialer", "com.example.bank"), tiles)
    }

    @Test
    fun `every accessible non-self package is offered as a tile`() {
        val accessible = setOf("com.android.dialer", "com.example.bank")

        assertEquals(
            accessible,
            LauncherTiles.tilePackages(accessible, ownPackage = "com.phoneparent")
        )
    }
}
