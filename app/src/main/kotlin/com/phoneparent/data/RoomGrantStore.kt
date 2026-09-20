package com.phoneparent.data

import com.phoneparent.policy.Grant
import com.phoneparent.policy.GrantStatus
import com.phoneparent.policy.GrantStore
import com.phoneparent.policy.PolicyStoreCorruptException
import java.time.Instant
import java.util.UUID

class RoomGrantStore(private val dao: GrantDao) : GrantStore {

    override fun activeGrants(): List<Grant> = readOrFailShut { dao.activeGrants().map(::toDomain) }

    override fun allGrants(): List<Grant> = readOrFailShut { dao.allGrants().map(::toDomain) }

    override fun addGrant(packages: Set<String>, reason: String, grantedAt: Instant, expiresAt: Instant): String {
        val batchId = UUID.randomUUID().toString()
        val entities = packages.map { pkg ->
            GrantEntity(
                batchId = batchId,
                packageName = pkg,
                reason = reason,
                grantedAtEpochMs = grantedAt.toEpochMilli(),
                expiresAtEpochMs = expiresAt.toEpochMilli(),
                status = GrantStatus.ACTIVE.name
            )
        }
        dao.insertAll(entities)
        return batchId
    }

    override fun markExpired(batchId: String, at: Instant) {
        dao.updateStatusForBatch(batchId, GrantStatus.EXPIRED.name, at.toEpochMilli())
    }

    override fun revoke(batchId: String, at: Instant) {
        dao.updateStatusForBatch(batchId, GrantStatus.REVOKED.name, at.toEpochMilli())
    }

    private fun <T> readOrFailShut(block: () -> T): T = try {
        block()
    } catch (e: Exception) {
        throw PolicyStoreCorruptException("Grant store unreadable", e)
    }

    private fun toDomain(entity: GrantEntity): Grant = Grant(
        batchId = entity.batchId,
        packageName = entity.packageName,
        reason = entity.reason,
        grantedAt = Instant.ofEpochMilli(entity.grantedAtEpochMs),
        expiresAt = Instant.ofEpochMilli(entity.expiresAtEpochMs),
        status = GrantStatus.valueOf(entity.status)
    )
}
