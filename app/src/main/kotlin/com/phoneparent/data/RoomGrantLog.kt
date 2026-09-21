package com.phoneparent.data

import com.phoneparent.agent.ContactAllowance
import com.phoneparent.agent.ContactAllowanceStore
import com.phoneparent.agent.GrantLog
import com.phoneparent.agent.LogEntry
import com.phoneparent.agent.LogKind
import java.time.Instant

class RoomGrantLog(private val dao: AgentLogDao) : GrantLog {

    override fun append(entry: LogEntry) {
        dao.insert(
            AgentLogEntity(
                atEpochMs = entry.at.toEpochMilli(),
                negotiationId = entry.negotiationId,
                kind = entry.kind.name,
                text = entry.text,
                batchId = entry.batchId
            )
        )
    }

    override fun since(from: Instant, limit: Int): List<LogEntry> =
        dao.since(from.toEpochMilli(), limit).map {
            LogEntry(Instant.ofEpochMilli(it.atEpochMs), it.negotiationId, LogKind.valueOf(it.kind), it.text, it.batchId)
        }
}

class RoomContactAllowanceStore(private val dao: ContactAllowanceDao) : ContactAllowanceStore {

    override fun add(allowance: ContactAllowance) {
        dao.insert(
            ContactAllowanceEntity(
                contactName = allowance.contactName,
                reason = allowance.reason,
                grantedAtEpochMs = allowance.grantedAt.toEpochMilli(),
                expiresAtEpochMs = allowance.expiresAt.toEpochMilli()
            )
        )
    }

    override fun active(now: Instant): List<ContactAllowance> =
        dao.activeAt(now.toEpochMilli()).map {
            ContactAllowance(
                it.contactName,
                it.reason,
                Instant.ofEpochMilli(it.grantedAtEpochMs),
                Instant.ofEpochMilli(it.expiresAtEpochMs)
            )
        }
}
