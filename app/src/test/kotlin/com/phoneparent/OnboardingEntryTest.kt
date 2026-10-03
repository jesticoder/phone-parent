package com.phoneparent

import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * Onboarding's only entry points, read from the real merged manifest: the activity itself is not
 * exported, its app-drawer alias is the package's one LAUNCHER entry (so a fresh install can be
 * opened before it is Device Owner), and setup turns that alias off for good.
 */
@RunWith(RobolectricTestRunner::class)
class OnboardingEntryTest {

    private val app = RuntimeEnvironment.getApplication() as PhoneParentApplication
    private val pm = app.packageManager
    private val entry = ComponentName(app, PhoneParentApplication.ONBOARDING_ENTRY)

    @Test
    fun `the launcher entry is onboarding's alias, and onboarding itself is not exported`() {
        val launchers = pm.queryIntentActivities(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(app.packageName),
            0
        )
        assertEquals(listOf(entry.className), launchers.map { it.activityInfo.name })
        assertEquals(OnboardingActivity::class.java.name, launchers.single().activityInfo.targetActivity)
        assertFalse(pm.getActivityInfo(ComponentName(app, OnboardingActivity::class.java), 0).exported)
    }

    @Test
    fun `disabling the entry after setup leaves the package with no launcher entry`() {
        app.disableOnboardingEntry()

        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DISABLED, pm.getComponentEnabledSetting(entry))
        assertTrue(
            pm.queryIntentActivities(
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(app.packageName),
                0
            ).isEmpty()
        )
    }
}
