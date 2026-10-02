package com.phoneparent.policy

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.os.UserManager
import com.phoneparent.AdminReceiver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

/**
 * Runs [UserRestrictions] against Robolectric's `DevicePolicyManager`/`UserManager`, so what's
 * checked is the restriction actually in force, not just membership of [UserRestrictions.ALL].
 */
@RunWith(RobolectricTestRunner::class)
class UserRestrictionsTest {

    private val context: Context = RuntimeEnvironment.getApplication()
    private val admin = ComponentName(context, AdminReceiver::class.java)
    private val dpm = context.getSystemService(DevicePolicyManager::class.java)
    private val userManager = context.getSystemService(UserManager::class.java)

    @Before
    fun setUp() {
        shadowOf(dpm).setActiveAdmin(admin)
        shadowOf(dpm).setDeviceOwner(admin)
    }

    @Test
    fun `applying the restrictions stops the user reconfiguring VPNs, so WebBlock can't be switched off`() {
        UserRestrictions.apply(dpm, admin, UserRestrictions.forBuild(developerExempt = false))

        assertTrue(userManager.hasUserRestriction(UserManager.DISALLOW_CONFIG_VPN))
        for (restriction in UserRestrictions.ALL) {
            assertTrue(restriction, userManager.hasUserRestriction(restriction))
        }
    }

    @Test
    fun `without the developer exemption every restriction applies, debugging and installing included`() {
        val applied = UserRestrictions.forBuild(developerExempt = false)

        assertEquals(UserRestrictions.ALL, applied)
        assertTrue(UserManager.DISALLOW_DEBUGGING_FEATURES in applied)
        assertTrue(UserManager.DISALLOW_INSTALL_APPS in applied)
    }

    @Test
    fun `the developer exemption leaves out only what would end adb and adb install`() {
        val developerExempt = setOf(UserManager.DISALLOW_DEBUGGING_FEATURES, UserManager.DISALLOW_INSTALL_APPS)
        assertEquals(UserRestrictions.ALL - developerExempt, UserRestrictions.forBuild(developerExempt = true))

        UserRestrictions.apply(dpm, admin, UserRestrictions.forBuild(developerExempt = true))

        for (restriction in developerExempt) {
            assertFalse(restriction, userManager.hasUserRestriction(restriction))
        }
        for (restriction in UserRestrictions.ALL - developerExempt) {
            assertTrue(restriction, userManager.hasUserRestriction(restriction))
        }
    }

    @Test
    fun `the developer exemption does not lift exempt restrictions that are already in force`() {
        UserRestrictions.apply(dpm, admin, UserRestrictions.forBuild(developerExempt = false))

        UserRestrictions.apply(dpm, admin, UserRestrictions.forBuild(developerExempt = true))

        assertTrue(userManager.hasUserRestriction(UserManager.DISALLOW_DEBUGGING_FEATURES))
        assertTrue(userManager.hasUserRestriction(UserManager.DISALLOW_INSTALL_APPS))
    }

    @Test
    fun `the emergency unlock's clear lifts every restriction, the VPN one included`() {
        UserRestrictions.apply(dpm, admin, UserRestrictions.forBuild(developerExempt = false))

        UserRestrictions.clear(dpm, admin)

        assertFalse(userManager.hasUserRestriction(UserManager.DISALLOW_CONFIG_VPN))
        for (restriction in UserRestrictions.ALL) {
            assertFalse(restriction, userManager.hasUserRestriction(restriction))
        }
    }
}
