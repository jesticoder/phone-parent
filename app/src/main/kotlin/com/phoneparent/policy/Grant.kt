package com.phoneparent.policy

import java.time.Instant

/**
 * One package's slice of a grant made in a single [PolicyEngine.grant] call. A call that
 * grants several packages at once produces one [Grant] per package, all sharing [batchId]
 * so they can be revoked or displayed together.
 */
data class Grant(
    val batchId: String,
    val packageName: String,
    val reason: String,
    val grantedAt: Instant,
    val expiresAt: Instant,
    val status: GrantStatus
) {
    fun isActiveAt(now: Instant): Boolean = status == GrantStatus.ACTIVE && now.isBefore(expiresAt)
}

enum class GrantStatus {
    ACTIVE,
    EXPIRED,
    REVOKED
}
