package com.phoneparent.data

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import com.phoneparent.monitor.GrantPurposeStore

/**
 * What the agent said about a grant batch's purpose that flexible mode's monitor needs (see
 * [GrantPurposeStore]). Kept beside the `grants` table rather than in it, so the policy engine's
 * own rows stay free of monitoring concerns.
 */
@Entity(tableName = "grant_purposes")
data class GrantPurposeEntity(
    @PrimaryKey val batchId: String,
    val scrollingExpected: Boolean
)

@Dao
interface GrantPurposeDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun save(entity: GrantPurposeEntity)

    @Query("SELECT batchId FROM grant_purposes WHERE scrollingExpected = 1 AND batchId IN (:batchIds)")
    fun scrollingExpected(batchIds: List<String>): List<String>
}

class RoomGrantPurposeStore(private val dao: GrantPurposeDao) : GrantPurposeStore {
    override fun save(batchId: String, scrollingExpected: Boolean) {
        dao.save(GrantPurposeEntity(batchId, scrollingExpected))
    }

    override fun scrollingExpected(batchIds: Collection<String>): Set<String> =
        if (batchIds.isEmpty()) emptySet() else dao.scrollingExpected(batchIds.toList()).toSet()
}
