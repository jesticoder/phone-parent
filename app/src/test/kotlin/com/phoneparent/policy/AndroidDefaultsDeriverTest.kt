package com.phoneparent.policy

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.ResolveInfo
import android.net.Uri
import android.provider.MediaStore
import android.provider.Settings
import android.provider.Telephony
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

/**
 * Exercises the real framework lookups behind the one-time setup prefill: the `PackageManager`
 * queries for the intent-resolved categories (camera, maps, Settings) and the role lookups for
 * dialer/SMS, against Robolectric's package manager.
 */
@RunWith(RobolectricTestRunner::class)
class AndroidDefaultsDeriverTest {

    private val cameraIntent = Intent(MediaStore.ACTION_IMAGE_CAPTURE)

    private lateinit var context: Context
    private lateinit var deriver: AndroidDefaultsDeriver

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        deriver = AndroidDefaultsDeriver(context)
    }

    @Test
    fun `a system handler is suggested`() {
        installHandler(cameraIntent, "com.android.camera", system = true)

        assertEquals(setOf("com.android.camera"), deriver.derive().camera)
    }

    @Test
    fun `a third-party default does not displace or suppress the system handler`() {
        installHandler(cameraIntent, "com.android.camera", system = true)
        installHandler(cameraIntent, "com.owner.cam", system = false)
        setAsUserDefault(cameraIntent, "com.owner.cam")

        assertEquals(setOf("com.android.camera"), deriver.derive().camera)
    }

    @Test
    fun `a third-party handler alone suggests nothing for that category`() {
        installHandler(cameraIntent, "com.owner.cam", system = false)

        assertEquals(emptySet<String>(), deriver.derive().camera)
    }

    @Test
    fun `no handler installed suggests nothing, and self is always present`() {
        val defaults = deriver.derive()

        assertEquals(context.packageName, defaults.self)
        assertEquals(emptySet<String>(), defaults.camera + defaults.maps + defaults.settings)
    }

    @Test
    fun `Settings resolves to the system Settings package`() {
        installHandler(Intent(Settings.ACTION_SETTINGS), "com.android.settings", system = true)

        assertEquals(setOf("com.android.settings"), deriver.derive().settings)
    }

    @Test
    fun `maps resolves to a system handler of the geo scheme`() {
        installHandler(
            Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0")),
            "com.android.maps",
            system = true
        )

        assertEquals(setOf("com.android.maps"), deriver.derive().maps)
    }

    @Test
    fun `a dialer lookup that fails leaves no dialer, so setup refuses rather than bricking`() {
        installHandler(Intent(Settings.ACTION_SETTINGS), "com.android.settings", system = true)
        val defaults = AndroidDefaultsDeriver(TelecomUnavailableContext(context)).derive()

        assertNull(defaults.dialer)
        assertThrows(SetupRefusedException::class.java) { SetupBootstrap.prefill(defaults) }
    }

    @Test
    @Config(shadows = [ThrowingSmsShadow::class])
    fun `an SMS lookup that fails just leaves SMS out of the suggestion`() {
        assertNull(deriver.derive().sms)
    }

    /** Stands in for a device where the telecom service refuses the caller. */
    private class TelecomUnavailableContext(base: Context) : ContextWrapper(base) {
        override fun getSystemService(name: String): Any? {
            if (name == Context.TELECOM_SERVICE) throw SecurityException("telecom unavailable")
            return super.getSystemService(name)
        }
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

/** Makes the static SMS role lookup fail the way a refused/unavailable system call would. */
@Implements(Telephony.Sms::class)
class ThrowingSmsShadow {
    companion object {
        @JvmStatic
        @Implementation
        fun getDefaultSmsPackage(context: Context): String =
            throw SecurityException("getDefaultSmsPackage unavailable")
    }
}
