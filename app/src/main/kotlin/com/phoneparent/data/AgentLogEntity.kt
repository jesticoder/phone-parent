package com.phoneparent.data

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * One entry of the agent's grant/claim log ([com.phoneparent.agent.GrantLog]). Append-only like
 * the `grants` table: rows are never updated or deleted, so the table is the audit trail.
 */
@Entity(tableName = "agent_log", indices = [Index("atEpochMs")])
data class AgentLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val atEpochMs: Long,
    /** The negotiation (one user message and everything the agent did about it) this belongs to. */
    val negotiationId: String,
    val kind: String,
    val text: String,
    /** The grant batch this entry is about, for GRANTED/REVOKED entries. */
    val batchId: String? = null
)

/**
 * A time-boxed "let this contact reach me" allowance made by the agent's allow_contact tool.
 * Phase 4 only records it (and widens DND priority senders where it can); phase 5's ContactGate
 * reads the live rows to filter notifications per contact.
 */
@Entity(tableName = "contact_allowances", indices = [Index("expiresAtEpochMs")])
data class ContactAllowanceEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val contactName: String,
    val reason: String,
    val grantedAtEpochMs: Long,
    val expiresAtEpochMs: Long
)
