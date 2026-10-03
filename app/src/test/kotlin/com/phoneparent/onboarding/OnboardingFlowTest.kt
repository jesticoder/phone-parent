package com.phoneparent.onboarding

import com.phoneparent.policy.DefaultCategory
import com.phoneparent.policy.NeverBlockedEntry
import com.phoneparent.policy.OperatingMode
import com.phoneparent.policy.PrefillEntry
import com.phoneparent.policy.SetupRefusedException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class OnboardingFlowTest {

    private val now = Instant.parse("2026-10-03T10:00:00Z")
    private val prefill = listOf(
        PrefillEntry("com.phoneparent", DefaultCategory.SELF, pinned = true),
        PrefillEntry("com.example.dialer", DefaultCategory.DIALER, pinned = true),
        PrefillEntry("com.android.settings", DefaultCategory.SETTINGS, pinned = true),
        PrefillEntry("com.example.camera", DefaultCategory.CAMERA, pinned = false)
    )
    private val ready = OnboardingState(
        isDeviceOwner = true,
        confirmedGoals = "# My phone goals\n\n## Goals\n- Less scrolling",
        prefill = prefill,
        keptPrefill = setOf("com.example.camera"),
        mode = OperatingMode.FLEXIBLE
    )

    @Test
    fun `steps run in order and the welcome step needs Device Owner`() {
        assertEquals(OnboardingStep.AI_KEY, OnboardingFlow.next(OnboardingStep.WELCOME))
        assertNull(OnboardingFlow.next(OnboardingStep.FINISH))
        assertNull(OnboardingFlow.previous(OnboardingStep.WELCOME))
        assertNotNull(OnboardingFlow.blocker(OnboardingStep.WELCOME, OnboardingState()))
        assertNull(OnboardingFlow.blocker(OnboardingStep.WELCOME, ready))
    }

    @Test
    fun `the key step is optional but the goals step needs a confirmation or an explicit skip`() {
        assertNull(OnboardingFlow.blocker(OnboardingStep.AI_KEY, OnboardingState()))
        assertNotNull(OnboardingFlow.blocker(OnboardingStep.GOALS, OnboardingState()))
        assertNull(OnboardingFlow.blocker(OnboardingStep.GOALS, OnboardingState(skippedGoals = true)))
        assertNull(OnboardingFlow.blocker(OnboardingStep.GOALS, ready))
    }

    @Test
    fun `review needs a mode, and flexible needs confirmed goals`() {
        assertNotNull(OnboardingFlow.blocker(OnboardingStep.REVIEW, ready.copy(mode = null)))
        assertNotNull(OnboardingFlow.blocker(OnboardingStep.REVIEW, ready.copy(confirmedGoals = null)))
        assertNull(OnboardingFlow.blocker(OnboardingStep.REVIEW, ready.copy(confirmedGoals = null, mode = OperatingMode.COMMITMENT)))
        assertNotNull(OnboardingFlow.blocker(OnboardingStep.REVIEW, ready.copy(prefill = emptyList())))
    }

    @Test
    fun `the untouched template or an empty text can't be confirmed as goals`() {
        assertFalse(OnboardingFlow.goalsConfirmable(GoalsDocument.TEMPLATE))
        assertFalse(OnboardingFlow.goalsConfirmable("  \n"))
        assertTrue(OnboardingFlow.goalsConfirmable(GoalsDocument.TEMPLATE.replace("(what you want", "Less scrolling (what you want")))
    }

    @Test
    fun `flexible setup stores the confirmed goals text exactly, with pinned entries kept`() {
        val setup = OnboardingFlow.buildSetup(ready.copy(keptPrefill = emptySet()), now)

        assertEquals(OperatingMode.FLEXIBLE, setup.mode)
        assertEquals(ready.confirmedGoals, setup.goals)
        assertEquals(setOf("com.phoneparent", "com.example.dialer", "com.android.settings"), setup.neverBlocked)
        assertTrue(setup.entries.all { it.pinned })
    }

    @Test
    fun `an AI suggestion joins the list only when the user ticked it`() {
        val suggestions = listOf(
            AppSuggestion("com.example.bank", "banking"),
            AppSuggestion("com.example.authenticator", "2FA codes")
        )
        val state = ready.copy(suggestions = suggestions, acceptedSuggestions = setOf("com.example.bank"))

        val setup = OnboardingFlow.buildSetup(state, now)

        assertTrue(NeverBlockedEntry("com.example.bank", pinned = false) in setup.entries)
        assertFalse("com.example.authenticator" in setup.neverBlocked)
        assertTrue("com.example.camera" in setup.neverBlocked)
    }

    @Test
    fun `a ticked package that is no longer among the suggestions is not added`() {
        val state = ready.copy(suggestions = emptyList(), acceptedSuggestions = setOf("com.example.bank"))

        assertFalse("com.example.bank" in OnboardingFlow.buildSetup(state, now).neverBlocked)
    }

    @Test
    fun `commitment mode drops the goals, and flexible without goals is refused by the existing gate`() {
        assertNull(OnboardingFlow.buildSetup(ready.copy(mode = OperatingMode.COMMITMENT), now).goals)
        assertThrows(SetupRefusedException::class.java) {
            OnboardingFlow.buildSetup(ready.copy(confirmedGoals = null), now)
        }
    }

    @Test
    fun `typed packages are added alongside the ticked defaults`() {
        val setup = OnboardingFlow.buildSetup(ready.copy(extraPackages = setOf("com.example.tickets")), now)

        assertTrue("com.example.tickets" in setup.neverBlocked)
    }
}
