package com.phoneparent.agent

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/** Real SharedPreferences: an install with nothing stored behaves exactly as before, and a choice survives a reload. */
@RunWith(RobolectricTestRunner::class)
class SharedPrefsAgentSettingsStoreTest {

    private val context: Context = RuntimeEnvironment.getApplication()

    @Test
    fun `nothing stored is Anthropic direct on today's models`() {
        assertEquals(AgentSettings(), SharedPrefsAgentSettingsStore(context).load())
    }

    @Test
    fun `a saved choice reads back in a fresh store, with blank models stored as unset`() {
        SharedPrefsAgentSettingsStore(context).save(
            AgentSettings(AgentProvider.OPENROUTER, negotiationModel = " google/gemini-2.5-flash-lite ", visionModel = "  ")
        )

        val loaded = SharedPrefsAgentSettingsStore(context).load()

        assertEquals(AgentSettings(AgentProvider.OPENROUTER, "google/gemini-2.5-flash-lite", null), loaded)
        assertEquals("anthropic/claude-haiku-4.5", loaded.resolvedVisionModel)
    }

    @Test
    fun `an unknown stored provider falls back to Anthropic direct`() {
        context.getSharedPreferences("agent_settings", Context.MODE_PRIVATE).edit().putString("provider", "NOPE").commit()

        assertEquals(AgentProvider.ANTHROPIC, SharedPrefsAgentSettingsStore(context).load().provider)
    }
}
