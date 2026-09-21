package com.phoneparent.policy

import java.time.Instant

/** Why a prefilled entry is on the list; shown to the user during setup. */
enum class DefaultCategory { SELF, DIALER, SETTINGS, SMS, CAMERA, MAPS }

/** A suggested never-blocked entry presented at setup for the user to keep or drop. */
data class PrefillEntry(
    val packageName: String,
    val category: DefaultCategory,
    val pinned: Boolean
)

/** Thrown when setup can't produce a list that is safe to enforce. */
class SetupRefusedException(message: String) : Exception(message)

/**
 * First-run bootstrap: turns the one-time [DerivedDefaults] into a prefill, then turns the
 * user's confirmed choices into the [PolicySetup] that gets persisted. Pure, no Android.
 *
 * The one thing this must get right is never bricking the phone. A list without a dialer or
 * without Settings is refused outright rather than stored, and the dialer, Settings, and this
 * app are pinned: they stay on the list whatever the user deselects, and can never be removed
 * afterwards (see [ListEditGate]).
 */
object SetupBootstrap {

    fun prefill(defaults: DerivedDefaults): List<PrefillEntry> {
        val dialer = defaults.dialer
            ?: throw SetupRefusedException("No default dialer found; refusing to set up a list without one")
        if (defaults.settings.isEmpty()) {
            throw SetupRefusedException("No system Settings app found; refusing to set up a list without one")
        }

        val entries = mutableListOf<PrefillEntry>()
        fun add(pkg: String, category: DefaultCategory, pinned: Boolean) {
            if (entries.none { it.packageName == pkg }) entries += PrefillEntry(pkg, category, pinned)
        }
        // Pinned first, so a package that is both (say) the dialer and the SMS app is pinned.
        add(defaults.self, DefaultCategory.SELF, pinned = true)
        add(dialer, DefaultCategory.DIALER, pinned = true)
        defaults.settings.sorted().forEach { add(it, DefaultCategory.SETTINGS, pinned = true) }
        defaults.sms?.let { add(it, DefaultCategory.SMS, pinned = false) }
        defaults.camera.sorted().forEach { add(it, DefaultCategory.CAMERA, pinned = false) }
        defaults.maps.sorted().forEach { add(it, DefaultCategory.MAPS, pinned = false) }
        return entries
    }

    /**
     * Builds the setup to persist from the user's edits of [prefill]: [kept] is which unpinned
     * prefilled packages they kept, [extra] any packages they typed in (e.g. banking/2FA).
     * Pinned entries are included regardless of [kept].
     */
    fun finalize(
        prefill: List<PrefillEntry>,
        kept: Set<String>,
        extra: Set<String>,
        mode: OperatingMode,
        goals: String?,
        completedAt: Instant
    ): PolicySetup {
        require(prefill.any { it.category == DefaultCategory.DIALER && it.pinned }) {
            "prefill has no pinned dialer; build it with prefill()"
        }
        val trimmedGoals = goals?.trim().orEmpty()
        if (mode == OperatingMode.FLEXIBLE && trimmedGoals.isEmpty()) {
            throw SetupRefusedException("Flexible mode needs your goals so the agent can steer by them")
        }

        val entries = mutableMapOf<String, NeverBlockedEntry>()
        prefill.filter { it.pinned || it.packageName in kept }.forEach {
            entries[it.packageName] = NeverBlockedEntry(it.packageName, it.pinned)
        }
        extra.map(String::trim).filter(String::isNotEmpty).forEach { pkg ->
            entries.getOrPut(pkg) { NeverBlockedEntry(pkg, pinned = false) }
        }

        return PolicySetup(
            mode = mode,
            goals = if (mode == OperatingMode.FLEXIBLE) trimmedGoals else null,
            entries = entries.values.toSet(),
            completedAt = completedAt
        )
    }
}
