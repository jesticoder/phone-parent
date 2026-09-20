package com.phoneparent.data

import androidx.room.Entity

/**
 * A whitelist entry with no default-app API to resolve dynamically (currently: banking/2FA),
 * entered explicitly by the user instead of guessed. See
 * [com.phoneparent.policy.ConfiguredWhitelistStore].
 */
@Entity(tableName = "configured_whitelist", primaryKeys = ["packageName"])
data class ConfiguredWhitelistEntity(
    val packageName: String
)
