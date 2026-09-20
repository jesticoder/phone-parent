package com.phoneparent.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [GrantEntity::class, ConfiguredWhitelistEntity::class],
    version = 1,
    exportSchema = false
)
abstract class PolicyDatabase : RoomDatabase() {
    abstract fun grantDao(): GrantDao
    abstract fun configuredWhitelistDao(): ConfiguredWhitelistDao

    companion object {
        @Volatile private var instance: PolicyDatabase? = null

        fun get(context: Context): PolicyDatabase = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(
                context.applicationContext,
                PolicyDatabase::class.java,
                "policy.db"
            ).build().also { instance = it }
        }
    }
}
