package com.phoneparent.onboarding

import com.phoneparent.policy.OperatingMode
import com.phoneparent.policy.PolicySetup
import com.phoneparent.policy.PrefillEntry
import com.phoneparent.policy.SetupBootstrap
import java.time.Instant

/** Onboarding's steps, in order. */
enum class OnboardingStep { WELCOME, AI_KEY, GOALS, REVIEW, PERMISSIONS, FINISH }

/**
 * Everything onboarding has collected so far. Only [OnboardingFlow.buildSetup] turns it into a
 * [PolicySetup], through [SetupBootstrap.finalize], and only `PolicyEngine.completeSetup` stores
 * that; until then nothing here is persisted or enforced.
 */
data class OnboardingState(
    val isDeviceOwner: Boolean = false,
    /** The goals text the user explicitly confirmed; null until they do. What gets stored. */
    val confirmedGoals: String? = null,
    /** The user chose to go on without goals, which leaves only commitment mode open. */
    val skippedGoals: Boolean = false,
    /** The device-derived prefill, once loaded. */
    val prefill: List<PrefillEntry> = emptyList(),
    /** Unpinned prefill entries the user kept ticked. */
    val keptPrefill: Set<String> = emptySet(),
    /** The latest draft's never-blocked suggestions, shown unticked. */
    val suggestions: List<AppSuggestion> = emptyList(),
    /** App names from the latest draft that matched no single installed app; shown as unmatched, never added. */
    val unmatchedSuggestions: List<String> = emptyList(),
    /** Suggested packages the user ticked. Never pre-filled: only the user's tick adds one. */
    val acceptedSuggestions: Set<String> = emptySet(),
    /** Packages the user typed in. */
    val extraPackages: Set<String> = emptySet(),
    /** The agent's mode suggestion, shown next to the choice; never pre-selected. */
    val suggestedMode: OperatingMode? = null,
    val modeReason: String? = null,
    val mode: OperatingMode? = null
)

/**
 * The pure rules of onboarding's step order: what each step needs before the user may go on, and
 * how the confirmed choices become the [PolicySetup] to store. Kept free of Android so it is
 * exercised directly by unit tests.
 */
object OnboardingFlow {

    fun next(step: OnboardingStep): OnboardingStep? = OnboardingStep.entries.getOrNull(step.ordinal + 1)

    fun previous(step: OnboardingStep): OnboardingStep? = OnboardingStep.entries.getOrNull(step.ordinal - 1)

    /** Why the user can't leave [step] forward yet, or null if they can. */
    fun blocker(step: OnboardingStep, state: OnboardingState): String? = when (step) {
        OnboardingStep.WELCOME ->
            if (state.isDeviceOwner) null else "Phone Parent isn't the device owner yet; run the command above first."
        OnboardingStep.AI_KEY -> null
        OnboardingStep.GOALS ->
            if (state.confirmedGoals != null || state.skippedGoals) null else "Confirm your goals first, or skip them."
        OnboardingStep.REVIEW -> when {
            state.prefill.isEmpty() -> "The app list hasn't loaded."
            state.mode == null -> "Choose a mode."
            state.mode == OperatingMode.FLEXIBLE && state.confirmedGoals == null ->
                "Flexible mode steers by your goals; go back and confirm them, or choose commitment."
            else -> null
        }
        OnboardingStep.PERMISSIONS -> null
        OnboardingStep.FINISH -> null
    }

    /** Whether [text] is fit to confirm as goals: written, and not the untouched template. */
    fun goalsConfirmable(text: String): Boolean {
        val trimmed = text.trim()
        return trimmed.isNotEmpty() && trimmed != GoalsDocument.TEMPLATE.trim()
    }

    /**
     * The setup to store, built from the user's confirmed choices only: ticked prefill entries
     * (pinned ones regardless), ticked AI suggestions, typed packages, the chosen mode, and the
     * confirmed goals. Goes through [SetupBootstrap.finalize], so its never-brick rules apply.
     */
    fun buildSetup(state: OnboardingState, completedAt: Instant): PolicySetup {
        val mode = checkNotNull(state.mode) { "no mode chosen" }
        val suggested = state.suggestions.map { it.packageName }.toSet()
        return SetupBootstrap.finalize(
            prefill = state.prefill,
            kept = state.keptPrefill,
            extra = state.extraPackages + (state.acceptedSuggestions intersect suggested),
            mode = mode,
            goals = state.confirmedGoals,
            completedAt = completedAt
        )
    }
}
