package com.phoneparent.onboarding

/** One line of the goals chat as shown on screen. */
data class ChatLine(val fromUser: Boolean, val text: String)

/**
 * Onboarding's in-memory progress, held by the application so it outlives the activity being
 * recreated (rotation, a trip into Android's settings) while setup is running. Never persisted:
 * if the process dies, onboarding starts over from the welcome step (a saved key stays saved).
 * Only touched on the main thread.
 */
class OnboardingSession(val agent: OnboardingAgent) {
    var step: OnboardingStep = OnboardingStep.WELCOME
    var state: OnboardingState = OnboardingState()
    val chat: MutableList<ChatLine> = mutableListOf(ChatLine(fromUser = false, text = OnboardingAgent.OPENING))

    /** The goals text in the editor: the agent's latest draft, the template, or the user's edits of either. */
    var draftText: String? = null

    /** Whether the editor (rather than the chat) is showing. */
    var showingDraft: Boolean = false

    /** The user chose to write the goals without the chat. */
    var writingManually: Boolean = false

    /** A chat message is waiting for the agent's reply. */
    var awaitingReply: Boolean = false

    /** Set by the activity showing this session, to re-render when a reply lands. */
    var onChanged: (() -> Unit)? = null

    /** Records the agent's reply; applied to the session, so it lands even if the activity was recreated meanwhile. */
    fun applyReply(reply: OnboardingReply) {
        awaitingReply = false
        when (reply) {
            is OnboardingReply.Reply -> {
                chat += ChatLine(fromUser = false, text = reply.text)
                reply.draft?.let { draft ->
                    draftText = draft.text
                    showingDraft = true
                    state = state.copy(
                        confirmedGoals = null,
                        suggestions = draft.suggestions,
                        unmatchedSuggestions = draft.unmatchedApps,
                        acceptedSuggestions = state.acceptedSuggestions intersect draft.suggestions.map { it.packageName }.toSet(),
                        suggestedMode = draft.suggestedMode,
                        modeReason = draft.modeReason
                    )
                }
            }
            is OnboardingReply.Failed -> chat += ChatLine(fromUser = false, text = reply.message)
        }
        onChanged?.invoke()
    }
}
