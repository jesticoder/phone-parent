package com.phoneparent.agent

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/** Holds one provider's API key. */
interface ApiKeyStore {
    /** The key, or null if none is set or it can't be read. */
    fun get(): String?
    fun set(apiKey: String)
    fun clear()
}

/**
 * [ApiKeyStore] over [EncryptedSharedPreferences]: the key is encrypted at rest with an
 * Android Keystore-backed master key, never written in plain text. (PLAN.md: later behind a
 * small proxy if this is ever shared with others.) Opened on first use, so a Keystore failure
 * fails a negotiation ("no key") rather than app start.
 *
 * One file, one entry per [Slot]: the Claude key keeps its original entry name, so an install from
 * before OpenRouter support keeps its key.
 */
class EncryptedApiKeyStore(
    private val context: Context,
    private val slot: Slot = Slot.CLAUDE
) : ApiKeyStore {

    enum class Slot(val prefKey: String) {
        CLAUDE("claude_api_key"),
        OPENROUTER("openrouter_api_key")
    }

    private val prefs: SharedPreferences by lazy { open(context) }

    override fun get(): String? = try {
        prefs.getString(slot.prefKey, null)?.takeIf { it.isNotBlank() }
    } catch (e: Exception) {
        Log.e(TAG, "API key store unreadable", e)
        null
    }

    override fun set(apiKey: String) {
        require(apiKey.isNotBlank()) { "API key must not be blank" }
        prefs.edit().putString(slot.prefKey, apiKey.trim()).apply()
    }

    override fun clear() {
        prefs.edit().remove(slot.prefKey).apply()
    }

    private companion object {
        const val TAG = "ApiKeyStore"
        const val FILE_NAME = "agent_secrets"

        private var shared: SharedPreferences? = null

        /**
         * One instance per process for every slot: two stores creating the file concurrently on
         * first use could each generate a keyset, and the loser's writes would become unreadable.
         */
        @Synchronized
        fun open(context: Context): SharedPreferences = shared ?: EncryptedSharedPreferences.create(
            context,
            FILE_NAME,
            MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        ).also { shared = it }
    }
}
