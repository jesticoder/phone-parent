package com.phoneparent.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query

@Dao
interface GrantDao {
    @Insert
    fun insertAll(entities: List<GrantEntity>)

    @Query("SELECT * FROM grants WHERE status = 'ACTIVE'")
    fun activeGrants(): List<GrantEntity>

    @Query("SELECT * FROM grants ORDER BY id DESC")
    fun allGrants(): List<GrantEntity>

    @Query(
        "UPDATE grants SET status = :status, resolvedAtEpochMs = :resolvedAtEpochMs " +
            "WHERE batchId = :batchId AND status = 'ACTIVE'"
    )
    fun updateStatusForBatch(batchId: String, status: String, resolvedAtEpochMs: Long)
}
