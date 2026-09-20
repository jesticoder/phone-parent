package com.phoneparent.policy

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.ResolveInfo
import android.net.Uri
import android.provider.MediaStore
import android.provider.Settings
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
 * Exercises the real `PackageManager` lookups behind the intent-resolved whitelist categories
 * (camera, maps, Settings) against Robolectric's package manager.
 */
@RunWith(RobolectricTestRunner::class)
class AndroidWhitelistResolverTest {

    private val cameraIntent = Intent(MediaStore.ACTION_IMAGE_CAPTURE)

    private lateinit var context: Context
    private lateinit var resolver: AndroidWhitelistResolver

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        resolver = AndroidWhitelistResolver(context)
    }

    @Test
    fun `a system handler is whitelisted`() {
        installHandler(cameraIntent, "com.android.camera", system = true)

        assertTrue("com.android.camera" in resolver.resolve())
    }

    @Test
    fun `a third-party default does not displace or suppress the system handler`() {
        installHandler(cameraIntent, "com.android.camera", system = true)
        installHandler(cameraIntent, "com.owner.cam", system = false)
        setAsUserDefault(cameraIntent, "com.owner.cam")

        val whitelist = resolver.resolve()

        assertTrue("com.android.camera" in whitelist)
        assertFalse("com.owner.cam" in whitelist)
    }

    @Test
    fun `a third-party handler alone whitelists nothing for that category`() {
        installHandler(cameraIntent, "com.owner.cam", system = false)

        assertFalse("com.owner.cam" in resolver.resolve())
    }

    @Test
    fun `no handler installed resolves to nothing for that category`() {
        assertEquals(setOf(context.packageName), resolver.resolve())
    }

    @Test
    fun `Settings resolves to the system Settings package`() {
        installHandler(Intent(Settings.ACTION_SETTINGS), "com.android.settings", system = true)

        assertTrue("com.android.settings" in resolver.resolve())
    }

    @Test
    fun `maps resolves to a system handler of the geo scheme`() {
        installHandler(
            Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0")),
            "com.android.maps",
            system = true
        )

        assertTrue("com.android.maps" in resolver.resolve())
    }

    private fun installHandler(intent: Intent, packageName: String, system: Boolean) {
        val shadow = shadowOf(context.packageManager)
        shadow.installPackage(
            PackageInfo().apply {
                this.packageName = packageName
                applicationInfo = ApplicationInfo().apply {
                    this.packageName = packageName
                    flags = if (system) ApplicationInfo.FLAG_SYSTEM else 0
                }
            }
        )
        shadow.addResolveInfoForIntent(
            intent,
            ResolveInfo().apply {
                isDefault = true
                activityInfo = ActivityInfo().apply {
                    this.packageName = packageName
                    name = "$packageName.HandlerActivity"
                    applicationInfo = context.packageManager.getApplicationInfo(packageName, 0)
                }
            }
        )
    }

    private fun setAsUserDefault(intent: Intent, packageName: String) {
        context.packageManager.addPreferredActivity(
            android.content.IntentFilter(intent.action),
            android.content.pm.PackageManager.MATCH_DEFAULT_ONLY,
            null,
            android.content.ComponentName(packageName, "$packageName.HandlerActivity")
        )
    }
}
