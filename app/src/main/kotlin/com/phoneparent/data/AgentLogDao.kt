package com.phoneparent.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query

@Dao
interface AgentLogDao {
    @Insert
    fun insert(entity: AgentLogEntity)

    /** The newest [limit] entries at or after [sinceEpochMs], returned oldest first. */
    @Query(
        "SELECT * FROM (SELECT * FROM agent_log WHERE atEpochMs >= :sinceEpochMs " +
            "ORDER BY atEpochMs DESC, id DESC LIMIT :limit) ORDER BY atEpochMs ASC, id ASC"
    )
    fun since(sinceEpochMs: Long, limit: Int): List<AgentLogEntity>
}

@Dao
interface ContactAllowanceDao {
    @Insert
    fun insert(entity: ContactAllowanceEntity)

    @Query("SELECT * FROM contact_allowances WHERE expiresAtEpochMs > :nowEpochMs ORDER BY expiresAtEpochMs")
    fun activeAt(nowEpochMs: Long): List<ContactAllowanceEntity>
}
