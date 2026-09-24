package com.phoneparent.data

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * The single row recording the phase-6 emergency unlock code's salted hash and rate-limit
 * state. Its absence means no code has been generated yet (setup not completed). See
 * [com.phoneparent.policy.EmergencyUnlockRecord].
 */
@Entity(tableName = "emergency_unlock")
data class EmergencyUnlockEntity(
    @PrimaryKey val id: Int = SINGLETON_ID,
    val salt: ByteArray,
    val hash: ByteArray,
    val createdAtEpochMs: Long,
    val failedAttempts: Int,
    val lockedUntilEpochMs: Long?,
    val unlockedAtEpochMs: Long?,
    val acknowledgedAtEpochMs: Long?
) {
    companion object {
        const val SINGLETON_ID = 0
    }
}
