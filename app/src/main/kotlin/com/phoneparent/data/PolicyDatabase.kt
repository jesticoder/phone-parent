package com.phoneparent.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        GrantEntity::class, PolicySetupEntity::class, NeverBlockedEntity::class,
        AgentLogEntity::class, ContactAllowanceEntity::class, EmergencyUnlockEntity::class,
        GrantPurposeEntity::class
    ],
    version = 6,
    exportSchema = false
)
abstract class PolicyDatabase : RoomDatabase() {
    abstract fun grantDao(): GrantDao
    abstract fun policySetupDao(): PolicySetupDao
    abstract fun agentLogDao(): AgentLogDao
    abstract fun contactAllowanceDao(): ContactAllowanceDao
    abstract fun emergencyUnlockDao(): EmergencyUnlockDao
    abstract fun grantPurposeDao(): GrantPurposeDao

    companion object {
        @Volatile private var instance: PolicyDatabase? = null

        /**
         * v1 -> v2 replaces the phase-2 banking/2FA `configured_whitelist` with the stored
         * never-blocked list. Its rows are not carried over: a v1 install has no completed
         * setup, so first-run setup runs and the user re-enters them there. Grants are kept.
         */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("DROP TABLE IF EXISTS `configured_whitelist`")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `policy_setup` (`id` INTEGER NOT NULL, " +
                        "`mode` TEXT NOT NULL, `goals` TEXT, `completedAtEpochMs` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`id`))"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `never_blocked` (`packageName` TEXT NOT NULL, " +
                        "`pinned` INTEGER NOT NULL, PRIMARY KEY(`packageName`))"
                )
            }
        }

        /** v2 -> v3 adds the agent's grant/claim log and contact allowances (phase 4). Additive only. */
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `agent_log` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`atEpochMs` INTEGER NOT NULL, `negotiationId` TEXT NOT NULL, `kind` TEXT NOT NULL, " +
                        "`text` TEXT NOT NULL, `batchId` TEXT)"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_agent_log_atEpochMs` ON `agent_log` (`atEpochMs`)")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `contact_allowances` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`contactName` TEXT NOT NULL, `reason` TEXT NOT NULL, `grantedAtEpochMs` INTEGER NOT NULL, " +
                        "`expiresAtEpochMs` INTEGER NOT NULL)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_contact_allowances_expiresAtEpochMs` " +
                        "ON `contact_allowances` (`expiresAtEpochMs`)"
                )
            }
        }

        /** v3 -> v4 adds the phase-6 emergency unlock code's salted hash and rate-limit state. Additive only. */
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `emergency_unlock` (`id` INTEGER NOT NULL, " +
                        "`salt` BLOB NOT NULL, `hash` BLOB NOT NULL, `createdAtEpochMs` INTEGER NOT NULL, " +
                        "`failedAttempts` INTEGER NOT NULL, `lockedUntilEpochMs` INTEGER, " +
                        "`unlockedAtEpochMs` INTEGER, PRIMARY KEY(`id`))"
                )
            }
        }

        /** v4 -> v5 records when the owner confirmed seeing the emergency unlock code. Additive only. */
        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `emergency_unlock` ADD COLUMN `acknowledgedAtEpochMs` INTEGER")
            }
        }

        /** v5 -> v6 adds the grant purposes flexible mode's monitor reads (scrolling_expected). Additive only. */
        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `grant_purposes` (`batchId` TEXT NOT NULL, " +
                        "`scrollingExpected` INTEGER NOT NULL, PRIMARY KEY(`batchId`))"
                )
            }
        }

        fun get(context: Context): PolicyDatabase = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(
                context.applicationContext,
                PolicyDatabase::class.java,
                "policy.db"
            ).addMigrations(
                MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6
            ).build().also { instance = it }
        }
    }
}
