package com.phoneparent.data

import com.phoneparent.policy.NeverBlockedEntry
import com.phoneparent.policy.OperatingMode
import com.phoneparent.policy.PolicySetup
import com.phoneparent.policy.PolicySetupStore
import com.phoneparent.policy.PolicyStoreCorruptException
import java.time.Instant

class RoomPolicySetupStore(private val dao: PolicySetupDao) : PolicySetupStore {

    override fun load(): PolicySetup? = try {
        dao.setup()?.let { setup ->
            PolicySetup(
                mode = OperatingMode.valueOf(setup.mode),
                goals = setup.goals,
                entries = dao.entries().mapTo(mutableSetOf()) { NeverBlockedEntry(it.packageName, it.pinned) },
                completedAt = Instant.ofEpochMilli(setup.completedAtEpochMs)
            )
        }
    } catch (e: Exception) {
        throw PolicyStoreCorruptException("Policy setup unreadable", e)
    }

    override fun save(setup: PolicySetup) {
        dao.saveSetup(
            PolicySetupEntity(
                mode = setup.mode.name,
                goals = setup.goals,
                completedAtEpochMs = setup.completedAt.toEpochMilli()
            ),
            setup.entries.map { NeverBlockedEntity(it.packageName, it.pinned) }
        )
    }

    override fun addEntry(packageName: String) {
        dao.insertEntries(listOf(NeverBlockedEntity(packageName, pinned = false)))
    }

    override fun removeEntry(packageName: String) {
        dao.deleteUnpinned(packageName)
    }
}
