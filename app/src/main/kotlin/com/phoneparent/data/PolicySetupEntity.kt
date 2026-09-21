package com.phoneparent.data

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * The single row recording that first-run setup completed, and with which operating mode and
 * goals. Its absence means setup hasn't happened yet. See [com.phoneparent.policy.PolicySetup].
 */
@Entity(tableName = "policy_setup")
data class PolicySetupEntity(
    @PrimaryKey val id: Int = SINGLETON_ID,
    val mode: String,
    val goals: String?,
    val completedAtEpochMs: Long
) {
    companion object {
        const val SINGLETON_ID = 0
    }
}

/** One package on the stored never-blocked list. [pinned] rows are never deleted. */
@Entity(tableName = "never_blocked", primaryKeys = ["packageName"])
data class NeverBlockedEntity(
    val packageName: String,
    val pinned: Boolean
)
