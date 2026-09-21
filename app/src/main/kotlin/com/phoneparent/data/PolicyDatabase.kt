package com.phoneparent.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [GrantEntity::class, PolicySetupEntity::class, NeverBlockedEntity::class],
    version = 2,
    exportSchema = false
)
abstract class PolicyDatabase : RoomDatabase() {
    abstract fun grantDao(): GrantDao
    abstract fun policySetupDao(): PolicySetupDao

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

        fun get(context: Context): PolicyDatabase = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(
                context.applicationContext,
                PolicyDatabase::class.java,
                "policy.db"
            ).addMigrations(MIGRATION_1_2).build().also { instance = it }
        }
    }
}
