package com.phoneparent.webblock

import android.content.Context

/** The configurable blocklist (see [BlockList]), stored as plain [android.content.SharedPreferences]
 *  the same way [com.phoneparent.LauncherPrefs] stores its own non-policy-decision device state. */
interface WebBlockPrefs {
    fun blockedDomains(): Set<String>
    fun setBlockedDomains(domains: Set<String>)
}

class SharedPreferencesWebBlockPrefs(context: Context) : WebBlockPrefs {

    private val prefs = context.applicationContext.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)

    override fun blockedDomains(): Set<String> = prefs.getStringSet(KEY_DOMAINS, emptySet()) ?: emptySet()

    override fun setBlockedDomains(domains: Set<String>) {
        prefs.edit().putStringSet(KEY_DOMAINS, domains).apply()
    }

    private companion object {
        const val FILE_NAME = "webblock_prefs"
        const val KEY_DOMAINS = "blocked_domains"
    }
}
