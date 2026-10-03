package com.phoneparent.onboarding

/** One app the user may ask for later, and what for. [app] is how the user named it. */
data class AllowedUse(val app: String, val purpose: String)

/**
 * The user's goals, worked out in onboarding's goals chat ([OnboardingAgent]) and stored, once
 * confirmed, as the plain markdown of [render] in `PolicySetup.goals`. The negotiator and the
 * monitor's vision judge read that text as written, so the sections are what they need to decide
 * on a request in a weak moment: what the user wants, why, which apps they may ask for and for
 * what, what is never granted, and when.
 *
 * The stored form is just text: the user may edit the rendered document by hand before
 * confirming, and an offline setup writes it from [TEMPLATE] without the AI at all.
 */
data class GoalsDocument(
    val goals: List<String>,
    val why: String,
    val allowedApps: List<AllowedUse>,
    val hardLimits: List<String>,
    val timesOfDay: List<String>
) {
    fun render(): String = buildString {
        append("# $TITLE\n")
        section(HEADING_GOALS, goals)
        append("\n## $HEADING_WHY\n${why.trim().ifEmpty { NONE }}\n")
        section(HEADING_APPS, allowedApps.map { "${it.app}: ${it.purpose}" })
        section(HEADING_LIMITS, hardLimits)
        section(HEADING_TIMES, timesOfDay)
    }.trimEnd()

    private fun StringBuilder.section(heading: String, items: List<String>) {
        append("\n## $heading\n")
        if (items.isEmpty()) append("- $NONE\n")
        items.forEach { append("- $it\n") }
    }

    companion object {
        const val TITLE = "My phone goals"
        const val HEADING_GOALS = "Goals"
        const val HEADING_WHY = "Why this matters to me"
        const val HEADING_APPS = "Apps I may ask for, and what for"
        const val HEADING_LIMITS = "Hard limits"
        const val HEADING_TIMES = "Times of day"
        private const val NONE = "(none)"

        /** The starting point for writing the document by hand (no API key, or the user's choice). */
        val TEMPLATE: String = """
            # $TITLE

            ## $HEADING_GOALS
            - (what you want your phone time to look like, e.g. "less than an hour a day outside calls and maps")

            ## $HEADING_WHY
            (what you want that time back for)

            ## $HEADING_APPS
            - (app: what it is fine for, e.g. "Spotify: music while running or with friends")

            ## $HEADING_LIMITS
            - (what must never be opened, whatever you say in the moment, e.g. "no short-video feeds")

            ## $HEADING_TIMES
            - (rules for parts of the day, e.g. "after 22:00 only music and messages")
        """.trimIndent()
    }
}
