package com.phoneparent.onboarding

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GoalsDocumentTest {

    @Test
    fun `renders every section as markdown, in a fixed order`() {
        val document = GoalsDocument(
            goals = listOf("Under an hour a day outside calls and maps"),
            why = "I want my evenings back for reading.",
            allowedApps = listOf(AllowedUse("Spotify", "music while running")),
            hardLimits = listOf("No short-video feeds"),
            timesOfDay = listOf("After 22:00 only music")
        )

        assertEquals(
            """
            # My phone goals

            ## Goals
            - Under an hour a day outside calls and maps

            ## Why this matters to me
            I want my evenings back for reading.

            ## Apps I may ask for, and what for
            - Spotify: music while running

            ## Hard limits
            - No short-video feeds

            ## Times of day
            - After 22:00 only music
            """.trimIndent(),
            document.render()
        )
    }

    @Test
    fun `empty sections say so rather than vanishing, so the reader sees nothing was agreed`() {
        val rendered = GoalsDocument(listOf("Less scrolling"), "", emptyList(), emptyList(), emptyList()).render()

        assertTrue(rendered.contains("## Hard limits\n- (none)"))
        assertTrue(rendered.contains("## Why this matters to me\n(none)"))
    }

    @Test
    fun `the hand-writing template carries the same headings as a drafted document`() {
        listOf(
            GoalsDocument.HEADING_GOALS, GoalsDocument.HEADING_WHY, GoalsDocument.HEADING_APPS,
            GoalsDocument.HEADING_LIMITS, GoalsDocument.HEADING_TIMES
        ).forEach { assertTrue(it, GoalsDocument.TEMPLATE.contains("## $it\n")) }
    }
}
