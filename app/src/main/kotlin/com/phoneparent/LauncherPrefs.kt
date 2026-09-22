package com.phoneparent

import android.content.Context
import android.content.SharedPreferences

/** How the boring HOME renders the tiles from [LauncherTiles.tilePackages]. Default: [GRID]. */
enum class LauncherLayoutMode { GRID, LIST }

/**
 * Display-only preferences for [LauncherActivity]: layout mode (icon grid vs. plain text list)
 * and whether icons render in grayscale. These are non-sensitive UI toggles, not policy state —
 * they never change which packages [com.phoneparent.policy.PolicyEngine.accessiblePackages]
 * returns, only how the same set is drawn. That's why this is plain [SharedPreferences] rather
 * than the encrypted store `ApiKeyStore` uses, and a separate, much smaller surface than
 * `PolicySetupStore`.
 */
interface LauncherPrefs {
    fun layoutMode(): LauncherLayoutMode
    fun setLayoutMode(mode: LauncherLayoutMode)

    /** Default is OFF (full color); the owner opts into grayscale from [SettingsActivity]. */
    fun grayscale(): Boolean
    fun setGrayscale(enabled: Boolean)
}

class SharedPreferencesLauncherPrefs(context: Context) : LauncherPrefs {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)

    override fun layoutMode(): LauncherLayoutMode {
        val stored = prefs.getString(KEY_LAYOUT_MODE, null) ?: return LauncherLayoutMode.GRID
        return runCatching { LauncherLayoutMode.valueOf(stored) }.getOrDefault(LauncherLayoutMode.GRID)
    }

    override fun setLayoutMode(mode: LauncherLayoutMode) {
        prefs.edit().putString(KEY_LAYOUT_MODE, mode.name).apply()
    }

    override fun grayscale(): Boolean = prefs.getBoolean(KEY_GRAYSCALE, false)

    override fun setGrayscale(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_GRAYSCALE, enabled).apply()
    }

    private companion object {
        const val FILE_NAME = "launcher_prefs"
        const val KEY_LAYOUT_MODE = "layout_mode"
        const val KEY_GRAYSCALE = "grayscale"
    }
}
