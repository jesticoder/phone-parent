package com.phoneparent.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

@Dao
interface EmergencyUnlockDao {
    @Query("SELECT * FROM emergency_unlock WHERE id = ${EmergencyUnlockEntity.SINGLETON_ID}")
    fun load(): EmergencyUnlockEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun save(entity: EmergencyUnlockEntity)
}
