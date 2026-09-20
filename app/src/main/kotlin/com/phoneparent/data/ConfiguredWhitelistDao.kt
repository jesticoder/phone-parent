package com.phoneparent.data

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

@Dao
interface ConfiguredWhitelistDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insert(entity: ConfiguredWhitelistEntity)

    @Delete
    fun delete(entity: ConfiguredWhitelistEntity)

    @Query("SELECT * FROM configured_whitelist")
    fun all(): List<ConfiguredWhitelistEntity>
}
