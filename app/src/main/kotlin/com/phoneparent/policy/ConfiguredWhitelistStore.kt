package com.phoneparent.policy

/**
 * The whitelist slice that has no role/default-app API to resolve against: banking/2FA apps.
 * PLAN.md names banking as a never-blocked category, but Android has no "default banking app"
 * concept to query, so this is explicit, user-entered configuration instead of a guessed
 * package name (phase 1 already learned not to guess: `com.android.calculator2` doesn't exist
 * on this project's emulator image). Entries persist the same way grants do; see
 * [com.phoneparent.data.RoomConfiguredWhitelistStore].
 */
interface ConfiguredWhitelistStore {
    @Throws(PolicyStoreCorruptException::class)
    fun get(): Set<String>

    fun add(packageName: String)

    fun remove(packageName: String)
}
