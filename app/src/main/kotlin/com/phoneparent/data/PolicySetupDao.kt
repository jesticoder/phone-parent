package com.phoneparent.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction

@Dao
interface PolicySetupDao {
    @Query("SELECT * FROM policy_setup WHERE id = ${PolicySetupEntity.SINGLETON_ID}")
    fun setup(): PolicySetupEntity?

    @Query("SELECT * FROM never_blocked")
    fun entries(): List<NeverBlockedEntity>

    @Insert
    fun insertSetup(entity: PolicySetupEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insertEntries(entities: List<NeverBlockedEntity>)

    /** Deletes only unpinned rows, so a pinned entry survives even a caller that skipped the gate. */
    @Query("DELETE FROM never_blocked WHERE packageName = :packageName AND pinned = 0")
    fun deleteUnpinned(packageName: String)

    @Transaction
    fun saveSetup(setup: PolicySetupEntity, entries: List<NeverBlockedEntity>) {
        insertSetup(setup)
        insertEntries(entries)
    }
}
