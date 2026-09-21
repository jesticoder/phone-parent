package com.phoneparent.agent

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/** Holds the Claude API key. */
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
 */
class EncryptedApiKeyStore(private val context: Context) : ApiKeyStore {

    private val prefs: SharedPreferences by lazy {
        EncryptedSharedPreferences.create(
            context,
            FILE_NAME,
            MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    override fun get(): String? = try {
        prefs.getString(KEY_API_KEY, null)?.takeIf { it.isNotBlank() }
    } catch (e: Exception) {
        Log.e(TAG, "API key store unreadable", e)
        null
    }

    override fun set(apiKey: String) {
        require(apiKey.isNotBlank()) { "API key must not be blank" }
        prefs.edit().putString(KEY_API_KEY, apiKey.trim()).apply()
    }

    override fun clear() {
        prefs.edit().remove(KEY_API_KEY).apply()
    }

    private companion object {
        const val TAG = "ApiKeyStore"
        const val FILE_NAME = "agent_secrets"
        const val KEY_API_KEY = "claude_api_key"
    }
}
