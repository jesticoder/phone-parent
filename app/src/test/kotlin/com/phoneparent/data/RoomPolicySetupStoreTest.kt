package com.phoneparent.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import com.phoneparent.agent.LogEntry
import com.phoneparent.agent.LogKind
import com.phoneparent.policy.NeverBlockedEntry
import com.phoneparent.policy.OperatingMode
import com.phoneparent.policy.PolicySetup
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.time.Instant

/** Runs the real Room DAO and schema, so persistence of mode, goals, and pins is actually exercised. */
@RunWith(RobolectricTestRunner::class)
class RoomPolicySetupStoreTest {

    private lateinit var context: Context
    private lateinit var db: PolicyDatabase
    private lateinit var store: RoomPolicySetupStore

    private val setup = PolicySetup(
        mode = OperatingMode.FLEXIBLE,
        goals = "less short video",
        entries = setOf(
            NeverBlockedEntry("com.phoneparent", pinned = true),
            NeverBlockedEntry("com.android.settings", pinned = true),
            NeverBlockedEntry("com.example.bank", pinned = false)
        ),
        completedAt = Instant.parse("2026-01-01T00:00:00Z")
    )

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(context, PolicyDatabase::class.java).allowMainThreadQueries().build()
        store = RoomPolicySetupStore(db.policySetupDao())
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `nothing is stored before setup`() {
        assertNull(store.load())
    }

    @Test
    fun `mode, goals, and pinned entries round-trip`() {
        store.save(setup)

        assertEquals(setup, store.load())
    }

    @Test
    fun `a second setup is rejected by the store itself`() {
        store.save(setup)

        assertThrows(Exception::class.java) { store.save(setup.copy(mode = OperatingMode.COMMITMENT)) }
        assertEquals(OperatingMode.FLEXIBLE, store.load()?.mode)
    }

    @Test
    fun `removeEntry deletes an unpinned row but never a pinned one`() {
        store.save(setup)

        store.removeEntry("com.example.bank")
        store.removeEntry("com.android.settings")

        assertEquals(setOf("com.phoneparent", "com.android.settings"), store.load()?.neverBlocked)
    }

    @Test
    fun `addEntry adds unpinned and never downgrades a pinned row`() {
        store.save(setup)

        store.addEntry("com.example.maps")
        store.addEntry("com.android.settings")

        val entries = store.load()!!.entries
        assertTrue(NeverBlockedEntry("com.example.maps", pinned = false) in entries)
        assertTrue(NeverBlockedEntry("com.android.settings", pinned = true) in entries)
    }

    @Test
    fun `a v1 database migrates through v6, keeping grants, leaving setup to run, adding the agent log`() {
        val name = "migration-test.db"
        context.deleteDatabase(name)
        SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath(name).apply { parentFile?.mkdirs() }, null).use { v1 ->
            v1.execSQL(V1_GRANTS_SQL)
            v1.execSQL("CREATE TABLE IF NOT EXISTS `configured_whitelist` (`packageName` TEXT NOT NULL, PRIMARY KEY(`packageName`))")
            v1.execSQL("INSERT INTO configured_whitelist VALUES ('com.example.bank')")
            v1.execSQL(
                "INSERT INTO grants (batchId, packageName, reason, grantedAtEpochMs, expiresAtEpochMs, status) " +
                    "VALUES ('b', 'com.example.a', 'r', 0, 1, 'ACTIVE')"
            )
            v1.version = 1
        }

        val migrated = Room.databaseBuilder(context, PolicyDatabase::class.java, name)
            .addMigrations(
                PolicyDatabase.MIGRATION_1_2, PolicyDatabase.MIGRATION_2_3,
                PolicyDatabase.MIGRATION_3_4, PolicyDatabase.MIGRATION_4_5, PolicyDatabase.MIGRATION_5_6
            )
            .allowMainThreadQueries()
            .build()
        try {
            // Opening validates the migrated schema against the entities, so a v2->v3 ... v5->v6
            // CREATE that drifted from AgentLogEntity/ContactAllowanceEntity/EmergencyUnlockEntity/
            // GrantPurposeEntity fails here.
            assertEquals(1, RoomGrantStore(migrated.grantDao()).activeGrants().size)
            assertNull(RoomPolicySetupStore(migrated.policySetupDao()).load())
            assertNull(RoomEmergencyUnlockStore(migrated.emergencyUnlockDao()).load())
            val log = RoomGrantLog(migrated.agentLogDao())
            log.append(LogEntry(Instant.EPOCH, "n", LogKind.CLAIM, "hi"))
            assertEquals(1, log.since(Instant.EPOCH, 10).size)
            val purposes = RoomGrantPurposeStore(migrated.grantPurposeDao())
            purposes.save("b", scrollingExpected = true)
            assertEquals(setOf("b"), purposes.scrollingExpected(listOf("b", "other")))
        } finally {
            migrated.close()
            context.deleteDatabase(name)
        }
    }

    private companion object {
        /** The v1 `grants` table exactly as Room created it (unchanged in v2). */
        const val V1_GRANTS_SQL =
            "CREATE TABLE IF NOT EXISTS `grants` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                "`batchId` TEXT NOT NULL, `packageName` TEXT NOT NULL, `reason` TEXT NOT NULL, " +
                "`grantedAtEpochMs` INTEGER NOT NULL, `expiresAtEpochMs` INTEGER NOT NULL, " +
                "`status` TEXT NOT NULL, `resolvedAtEpochMs` INTEGER)"
    }
}
