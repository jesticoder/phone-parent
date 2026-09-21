package com.phoneparent.policy

/**
 * Persists the [PolicySetup]: the operating mode, goals, and the stored never-blocked list.
 * Blocking calls, run off the main thread like [GrantStore]. See
 * [com.phoneparent.data.RoomPolicySetupStore].
 */
interface PolicySetupStore {
    /** The completed setup, or null if first-run setup hasn't been completed yet. */
    @Throws(PolicyStoreCorruptException::class)
    fun load(): PolicySetup?

    /** Persists a completed setup atomically: mode, goals, and every entry, or nothing. */
    fun save(setup: PolicySetup)

    /** Adds an unpinned entry. Callers go through [ListEditGate] first. */
    fun addEntry(packageName: String)

    /** Removes an unpinned entry; never removes a pinned one. Callers go through [ListEditGate] first. */
    fun removeEntry(packageName: String)
}
