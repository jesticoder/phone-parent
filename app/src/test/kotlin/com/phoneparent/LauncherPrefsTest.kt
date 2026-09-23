package com.phoneparent

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/** Runs against a real (Robolectric) SharedPreferences, since [SharedPreferencesLauncherPrefs] needs a Context. */
@RunWith(RobolectricTestRunner::class)
class LauncherPrefsTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Test
    fun `defaults are icon grid and grayscale off`() {
        val prefs = SharedPreferencesLauncherPrefs(context)

        assertEquals(LauncherLayoutMode.GRID, prefs.layoutMode())
        assertFalse("grayscale must default OFF (full color)", prefs.grayscale())
    }

    @Test
    fun `layout mode and grayscale persist across store instances`() {
        val prefs = SharedPreferencesLauncherPrefs(context)

        prefs.setLayoutMode(LauncherLayoutMode.LIST)
        prefs.setGrayscale(true)

        val reopened = SharedPreferencesLauncherPrefs(context)
        assertEquals(LauncherLayoutMode.LIST, reopened.layoutMode())
        assertTrue(reopened.grayscale())
    }

    @Test
    fun `switching back to grid and grayscale off persists too`() {
        val prefs = SharedPreferencesLauncherPrefs(context)
        prefs.setLayoutMode(LauncherLayoutMode.LIST)
        prefs.setGrayscale(true)

        prefs.setLayoutMode(LauncherLayoutMode.GRID)
        prefs.setGrayscale(false)

        assertEquals(LauncherLayoutMode.GRID, prefs.layoutMode())
        assertFalse(prefs.grayscale())
    }
}
