package com.phoneparent.policy

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.os.UserManager
import android.util.Log

/**
 * The phase-6 escape-route restrictions (PLAN.md's Feasibility verdict list, plus
 * `DISALLOW_CONFIG_DATE_TIME` for the clock-rollback defense — see [MonotonicClock]'s KDoc for
 * why that alone isn't sufficient and this restriction is still needed as the primary defense —
 * and `DISALLOW_CONFIG_VPN`, which is what keeps WebBlock's always-on VPN from being switched
 * off: see `WebBlockVpnService`'s KDoc for the Settings path it closes). Applied idempotently at
 * every app start and BOOT_COMPLETED while Device Owner (mirrors `registerAsHomeIfOwner` in
 * PhoneParentApplication): `addUserRestriction` no-ops if a restriction is already set, so
 * calling [apply] repeatedly is safe.
 *
 * [clear] is the emergency unlock code's other half (alongside `PolicyEngine`'s suspend bypass):
 * entering the code is meant to remove *all* restrictions per PLAN.md's verification, and this
 * is the half PolicyEngine can't reach, since it has no DevicePolicyManager dependency.
 */
object UserRestrictions {
    val ALL: Set<String> = setOf(
        UserManager.DISALLOW_FACTORY_RESET,
        UserManager.DISALLOW_SAFE_BOOT,
        UserManager.DISALLOW_DEBUGGING_FEATURES,
        UserManager.DISALLOW_APPS_CONTROL,
        UserManager.DISALLOW_INSTALL_APPS,
        UserManager.DISALLOW_ADD_USER,
        UserManager.DISALLOW_CONFIG_DATE_TIME,
        UserManager.DISALLOW_CONFIG_VPN
    )

    fun apply(dpm: DevicePolicyManager, admin: ComponentName) {
        for (restriction in ALL) {
            try {
                dpm.addUserRestriction(admin, restriction)
            } catch (e: SecurityException) {
                Log.e(TAG, "addUserRestriction($restriction) failed despite being Device Owner", e)
            }
        }
    }

    fun clear(dpm: DevicePolicyManager, admin: ComponentName) {
        for (restriction in ALL) {
            try {
                dpm.clearUserRestriction(admin, restriction)
            } catch (e: SecurityException) {
                Log.e(TAG, "clearUserRestriction($restriction) failed despite being Device Owner", e)
            }
        }
    }

    private const val TAG = "UserRestrictions"
}
