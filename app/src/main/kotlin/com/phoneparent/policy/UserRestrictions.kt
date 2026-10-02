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
 * What gets applied is [forBuild]: every restriction, except that an emulator-test build (a debug
 * build made with `-PdevRestrictionExempt=true`) leaves [DEVELOPER_EXEMPT] out so adb and
 * `adb install` survive confirming the emergency code.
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

    /**
     * What an emulator-test build leaves unapplied, because each one ends emulator testing the moment
     * the emergency code is confirmed: `DISALLOW_DEBUGGING_FEATURES` switches adb off for good
     * (only a wipe recovers it), and `DISALLOW_INSTALL_APPS` makes `adb install` of the next build
     * fail with "User restriction prevents installing" even while adb itself still works
     * (measured on the emulator).
     */
    val DEVELOPER_EXEMPT: Set<String> = setOf(
        UserManager.DISALLOW_DEBUGGING_FEATURES,
        UserManager.DISALLOW_INSTALL_APPS
    )

    /**
     * The restrictions a build applies: [ALL], or [ALL] minus [DEVELOPER_EXEMPT] when
     * [developerExempt]. That is `BuildConfig.DEV_RESTRICTION_EXEMPT`, a compile-time constant —
     * never a setting — that is true only in a debug build made with `-PdevRestrictionExempt=true`
     * (see app/build.gradle.kts). A plain debug build may go on a real phone, so it keeps [ALL].
     *
     * This only leaves those restrictions unset; it never clears one already in force (say, from
     * a release build that ran on the device before). That takes [clear], i.e. the emergency
     * unlock, or a wipe.
     */
    fun forBuild(developerExempt: Boolean): Set<String> = if (developerExempt) ALL - DEVELOPER_EXEMPT else ALL

    fun apply(dpm: DevicePolicyManager, admin: ComponentName, restrictions: Set<String>) {
        for (restriction in restrictions) {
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
