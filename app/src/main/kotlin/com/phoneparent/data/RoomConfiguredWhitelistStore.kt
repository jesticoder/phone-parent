package com.phoneparent.data

import com.phoneparent.policy.ConfiguredWhitelistStore
import com.phoneparent.policy.PolicyStoreCorruptException

class RoomConfiguredWhitelistStore(private val dao: ConfiguredWhitelistDao) : ConfiguredWhitelistStore {

    override fun get(): Set<String> = try {
        dao.all().map { it.packageName }.toSet()
    } catch (e: Exception) {
        throw PolicyStoreCorruptException("Configured whitelist unreadable", e)
    }

    override fun add(packageName: String) {
        dao.insert(ConfiguredWhitelistEntity(packageName))
    }

    override fun remove(packageName: String) {
        dao.delete(ConfiguredWhitelistEntity(packageName))
    }
}
