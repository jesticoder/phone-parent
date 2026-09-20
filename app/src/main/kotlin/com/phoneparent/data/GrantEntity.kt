package com.phoneparent.data

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * One package's slice of a grant. Rows are append-only: a grant's lifecycle is tracked by
 * [status] transitions (ACTIVE -> EXPIRED or ACTIVE -> REVOKED), never by deleting rows, so this
 * table is simultaneously "current grants" (status=ACTIVE) and the grant log (everything).
 */
@Entity(tableName = "grants")
data class GrantEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val batchId: String,
    val packageName: String,
    val reason: String,
    val grantedAtEpochMs: Long,
    val expiresAtEpochMs: Long,
    val status: String,
    /** When [status] transitioned away from ACTIVE (expired or revoked); null while still active. */
    val resolvedAtEpochMs: Long? = null
)
