package com.phoneparent.data

import android.content.Context
import androidx.room.Room
import com.phoneparent.policy.EmergencyUnlockCode
import com.phoneparent.policy.EmergencyUnlockRecord
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.time.Instant

/** Runs the real Room DAO and schema for the phase-6 emergency unlock record. */
@RunWith(RobolectricTestRunner::class)
class RoomEmergencyUnlockStoreTest {

    private lateinit var db: PolicyDatabase
    private lateinit var store: RoomEmergencyUnlockStore

    @Before
    fun setUp() {
        val context: Context = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(context, PolicyDatabase::class.java).allowMainThreadQueries().build()
        store = RoomEmergencyUnlockStore(db.emergencyUnlockDao())
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun `nothing is stored before setup generates a code`() {
        assertNull(store.load())
    }

    @Test
    fun `salt, hash, and rate-limit state round-trip`() {
        val salt = EmergencyUnlockCode.newSalt()
        val hash = EmergencyUnlockCode.hash("1234-5678-9012", salt)
        val record = EmergencyUnlockRecord(
            salt = salt,
            hash = hash,
            createdAt = Instant.parse("2026-01-01T00:00:00Z"),
            failedAttempts = 2,
            lockedUntil = Instant.parse("2026-01-01T00:05:00Z"),
            unlockedAt = null,
            acknowledgedAt = Instant.parse("2026-01-01T00:01:00Z")
        )

        store.save(record)
        val loaded = store.load()!!

        assertTrue(salt.contentEquals(loaded.salt))
        assertTrue(hash.contentEquals(loaded.hash))
        assertEquals(record.createdAt, loaded.createdAt)
        assertEquals(2, loaded.failedAttempts)
        assertEquals(record.lockedUntil, loaded.lockedUntil)
        assertNull(loaded.unlockedAt)
        assertEquals(record.acknowledgedAt, loaded.acknowledgedAt)
    }

    @Test
    fun `saving again replaces the single row rather than adding another`() {
        val salt = EmergencyUnlockCode.newSalt()
        val hash = EmergencyUnlockCode.hash("1234-5678-9012", salt)
        store.save(EmergencyUnlockRecord(salt, hash, Instant.EPOCH))

        store.save(EmergencyUnlockRecord(salt, hash, Instant.EPOCH, failedAttempts = 3))

        assertEquals(3, store.load()?.failedAttempts)
    }
}
