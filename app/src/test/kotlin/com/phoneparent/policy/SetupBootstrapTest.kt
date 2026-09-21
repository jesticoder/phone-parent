package com.phoneparent.policy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class SetupBootstrapTest {

    private val now = Instant.parse("2026-01-01T00:00:00Z")

    private val defaults = DerivedDefaults(
        self = "com.phoneparent",
        dialer = "com.android.dialer",
        sms = "com.android.messaging",
        camera = setOf("com.android.camera"),
        maps = setOf("com.android.maps"),
        settings = setOf("com.android.settings")
    )

    private fun finalize(
        prefill: List<PrefillEntry> = SetupBootstrap.prefill(defaults),
        kept: Set<String> = prefill.map { it.packageName }.toSet(),
        extra: Set<String> = emptySet(),
        mode: OperatingMode = OperatingMode.COMMITMENT,
        goals: String? = null
    ) = SetupBootstrap.finalize(prefill, kept, extra, mode, goals, now)

    @Test
    fun `prefill suggests every default category`() {
        val prefill = SetupBootstrap.prefill(defaults)

        assertEquals(
            setOf(
                "com.phoneparent", "com.android.dialer", "com.android.settings",
                "com.android.messaging", "com.android.camera", "com.android.maps"
            ),
            prefill.map { it.packageName }.toSet()
        )
    }

    @Test
    fun `dialer, Settings, and self are pinned and the rest are not`() {
        val pinned = SetupBootstrap.prefill(defaults).filter { it.pinned }.map { it.packageName }.toSet()

        assertEquals(setOf("com.phoneparent", "com.android.dialer", "com.android.settings"), pinned)
    }

    @Test
    fun `setup is refused without a dialer, rather than storing a list that bricks the phone`() {
        assertThrows(SetupRefusedException::class.java) {
            SetupBootstrap.prefill(defaults.copy(dialer = null))
        }
    }

    @Test
    fun `setup is refused without Settings`() {
        assertThrows(SetupRefusedException::class.java) {
            SetupBootstrap.prefill(defaults.copy(settings = emptySet()))
        }
    }

    @Test
    fun `a package that fills two categories is listed once, pinned`() {
        val prefill = SetupBootstrap.prefill(defaults.copy(sms = "com.android.dialer"))

        val dialerEntries = prefill.filter { it.packageName == "com.android.dialer" }
        assertEquals(1, dialerEntries.size)
        assertTrue(dialerEntries.single().pinned)
    }

    @Test
    fun `deselecting everything still keeps the pinned entries`() {
        val setup = finalize(kept = emptySet())

        assertEquals(
            setOf(
                NeverBlockedEntry("com.phoneparent", pinned = true),
                NeverBlockedEntry("com.android.dialer", pinned = true),
                NeverBlockedEntry("com.android.settings", pinned = true)
            ),
            setup.entries
        )
    }

    @Test
    fun `deselected unpinned suggestions are dropped`() {
        val setup = finalize(kept = setOf("com.android.camera"))

        assertTrue("com.android.camera" in setup.neverBlocked)
        assertFalse("com.android.maps" in setup.neverBlocked)
        assertFalse("com.android.messaging" in setup.neverBlocked)
    }

    @Test
    fun `extra packages are added unpinned, blanks ignored`() {
        val setup = finalize(extra = setOf(" com.example.bank ", "", "  "))

        assertTrue(NeverBlockedEntry("com.example.bank", pinned = false) in setup.entries)
        assertFalse(setup.neverBlocked.any { it.isBlank() })
    }

    @Test
    fun `an extra that duplicates a pinned entry does not unpin it`() {
        val setup = finalize(extra = setOf("com.android.settings"))

        assertTrue(NeverBlockedEntry("com.android.settings", pinned = true) in setup.entries)
        assertFalse(NeverBlockedEntry("com.android.settings", pinned = false) in setup.entries)
    }

    @Test
    fun `commitment mode stores the mode and no goals`() {
        val setup = finalize(mode = OperatingMode.COMMITMENT, goals = "ignored")

        assertEquals(OperatingMode.COMMITMENT, setup.mode)
        assertNull(setup.goals)
    }

    @Test
    fun `flexible mode stores the mode and the stated goals`() {
        val setup = finalize(mode = OperatingMode.FLEXIBLE, goals = "  finish the thesis, less short video ")

        assertEquals(OperatingMode.FLEXIBLE, setup.mode)
        assertEquals("finish the thesis, less short video", setup.goals)
    }

    @Test
    fun `flexible mode without goals is refused`() {
        assertThrows(SetupRefusedException::class.java) {
            finalize(mode = OperatingMode.FLEXIBLE, goals = "   ")
        }
    }

    @Test
    fun `a prefill without a pinned dialer cannot be finalized`() {
        val noDialer = SetupBootstrap.prefill(defaults).filterNot { it.category == DefaultCategory.DIALER }

        assertThrows(IllegalArgumentException::class.java) { finalize(prefill = noDialer) }
    }

    @Test
    fun `the edit gate refuses additions in both modes and pinned removals always`() {
        for (mode in OperatingMode.values()) {
            val setup = finalize(mode = mode, goals = "goals")
            assertFalse(ListEditGate.canAdd(setup))
            assertFalse(ListEditGate.canRemove(setup, "com.android.dialer"))
            assertFalse(ListEditGate.canRemove(setup, "com.android.settings"))
            assertFalse(ListEditGate.canRemove(setup, "com.phoneparent"))
            assertTrue(ListEditGate.canRemove(setup, "com.android.camera"))
            assertFalse(ListEditGate.canRemove(setup, "com.not.on.list"))
        }
    }
}
