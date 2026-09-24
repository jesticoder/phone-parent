package com.phoneparent.data

import com.phoneparent.policy.EmergencyUnlockRecord
import com.phoneparent.policy.EmergencyUnlockStore
import java.time.Instant

class RoomEmergencyUnlockStore(private val dao: EmergencyUnlockDao) : EmergencyUnlockStore {

    override fun load(): EmergencyUnlockRecord? = dao.load()?.let { entity ->
        EmergencyUnlockRecord(
            salt = entity.salt,
            hash = entity.hash,
            createdAt = Instant.ofEpochMilli(entity.createdAtEpochMs),
            failedAttempts = entity.failedAttempts,
            lockedUntil = entity.lockedUntilEpochMs?.let(Instant::ofEpochMilli),
            unlockedAt = entity.unlockedAtEpochMs?.let(Instant::ofEpochMilli),
            acknowledgedAt = entity.acknowledgedAtEpochMs?.let(Instant::ofEpochMilli)
        )
    }

    override fun save(record: EmergencyUnlockRecord) {
        dao.save(
            EmergencyUnlockEntity(
                salt = record.salt,
                hash = record.hash,
                createdAtEpochMs = record.createdAt.toEpochMilli(),
                failedAttempts = record.failedAttempts,
                lockedUntilEpochMs = record.lockedUntil?.toEpochMilli(),
                unlockedAtEpochMs = record.unlockedAt?.toEpochMilli(),
                acknowledgedAtEpochMs = record.acknowledgedAt?.toEpochMilli()
            )
        )
    }
}
