package com.phoneparent.agent

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.phoneparent.monitor.MonitorConfig

/**
 * Where the agent's Messages API requests go. Both speak the same Anthropic Messages format
 * through the same Anthropic SDK; OpenRouter's Anthropic-compatible endpoint just lets any model
 * it routes to (Gemini, Claude, ...) be tried with no other code path.
 */
enum class AgentProvider(
    /** The SDK appends `/v1/messages`, so OpenRouter's `/api/v1/messages` needs the `/api` here. */
    val baseUrl: String,
    /** Shown to the user in errors and on the debug screen. */
    val displayName: String,
    /** Model ids used when none is set, so an unset provider behaves exactly as before. */
    val defaultNegotiationModel: String,
    val defaultVisionModel: String
) {
    ANTHROPIC("https://api.anthropic.com", "Claude", AgentConfig.MODEL, MonitorConfig.VISION_MODEL),

    /** The same Claude models by their OpenRouter ids; the key goes as a bearer token, not `x-api-key`. */
    OPENROUTER("https://openrouter.ai/api", "OpenRouter", "anthropic/claude-sonnet-5", "anthropic/claude-haiku-4.5");

    val keyLabel: String get() = "$displayName API key"
}

/**
 * The owner's runtime choice of provider and models, set on the adb-only [com.phoneparent.MainActivity]
 * (never from the supervised HOME: switching the negotiation to a weaker model would be an escape
 * hatch). A null model means "the provider's default".
 */
data class AgentSettings(
    val provider: AgentProvider = AgentProvider.ANTHROPIC,
    val negotiationModel: String? = null,
    val visionModel: String? = null
) {
    val resolvedNegotiationModel: String get() = negotiationModel?.takeIf { it.isNotBlank() } ?: provider.defaultNegotiationModel
    val resolvedVisionModel: String get() = visionModel?.takeIf { it.isNotBlank() } ?: provider.defaultVisionModel
}

/** Persists [AgentSettings]; read on every negotiation and vision call so a change applies at once. */
interface AgentSettingsStore {
    /** The stored settings, or the defaults if none are stored or they can't be read. */
    fun load(): AgentSettings
    fun save(settings: AgentSettings)
}

/** [AgentSettingsStore] over plain SharedPreferences: nothing here is secret (keys live in [ApiKeyStore]). */
class SharedPrefsAgentSettingsStore(context: Context) : AgentSettingsStore {

    private val prefs: SharedPreferences = context.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)

    override fun load(): AgentSettings = try {
        AgentSettings(
            provider = prefs.getString(KEY_PROVIDER, null)
                ?.let { name -> AgentProvider.entries.firstOrNull { it.name == name } }
                ?: AgentProvider.ANTHROPIC,
            negotiationModel = prefs.getString(KEY_NEGOTIATION_MODEL, null)?.takeIf { it.isNotBlank() },
            visionModel = prefs.getString(KEY_VISION_MODEL, null)?.takeIf { it.isNotBlank() }
        )
    } catch (e: Exception) {
        Log.e(TAG, "agent settings unreadable; using defaults", e)
        AgentSettings()
    }

    override fun save(settings: AgentSettings) {
        prefs.edit()
            .putString(KEY_PROVIDER, settings.provider.name)
            .putString(KEY_NEGOTIATION_MODEL, settings.negotiationModel?.trim()?.takeIf { it.isNotEmpty() })
            .putString(KEY_VISION_MODEL, settings.visionModel?.trim()?.takeIf { it.isNotEmpty() })
            .apply()
    }

    private companion object {
        const val TAG = "AgentSettings"
        const val FILE_NAME = "agent_settings"
        const val KEY_PROVIDER = "provider"
        const val KEY_NEGOTIATION_MODEL = "negotiation_model"
        const val KEY_VISION_MODEL = "vision_model"
    }
}

/** The settings in force for one request, plus the active provider's key (null if none is set). */
data class AgentEndpoint(val settings: AgentSettings, val apiKey: String?) {
    val provider: AgentProvider get() = settings.provider
}

/**
 * Resolves the current [AgentEndpoint] from the stored settings and the active provider's own key
 * slot. Called once per negotiation and per vision check, so a changed setting or key applies at once.
 */
class AgentEndpoints(
    private val settings: AgentSettingsStore,
    private val keys: Map<AgentProvider, ApiKeyStore>
) {
    fun current(): AgentEndpoint {
        val current = settings.load()
        return AgentEndpoint(current, keys[current.provider]?.get())
    }
}
