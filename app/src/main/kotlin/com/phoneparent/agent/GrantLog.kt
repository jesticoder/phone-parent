package com.phoneparent.agent

import java.time.Instant

/** What a [LogEntry] records. */
enum class LogKind {
    /** What the user typed: the request and whatever they claimed to justify it. */
    CLAIM,
    GRANTED,
    REVOKED,
    CONTACT_ALLOWED,
    DND_SET,
    /** The agent's final reply to a request. */
    REPLY,
    /** The negotiation could not finish (offline, API error, tool-loop cap); nothing was decided by it. */
    FAILED,
    /** Flexible mode's monitor flagged drift in a granted app and nudged the user (see `com.phoneparent.monitor`). */
    DRIFT,
    /** The monitor re-blocked a drifting app after its grace window, by revoking its grant. */
    REBLOCKED
}

data class LogEntry(
    val at: Instant,
    val negotiationId: String,
    val kind: LogKind,
    val text: String,
    val batchId: String? = null
)

/**
 * The agent's grant/claim log: its memory across negotiations (the recent part is sent with every
 * request, so a claim made yesterday can be held against today's) and the audit trail of every
 * grant it made. Append-only and local — see [com.phoneparent.data.RoomGrantLog]. The grant
 * rows themselves stay in [com.phoneparent.policy.GrantStore]; this log records why they exist.
 * Blocking calls, run off the main thread.
 */
interface GrantLog {
    fun append(entry: LogEntry)

    /** The newest [limit] entries at or after [from], oldest first. */
    fun since(from: Instant, limit: Int): List<LogEntry>
}
