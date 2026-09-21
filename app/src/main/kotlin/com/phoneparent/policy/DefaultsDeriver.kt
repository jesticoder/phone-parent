package com.phoneparent.policy

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.MediaStore
import android.provider.Settings
import android.provider.Telephony
import android.telecom.TelecomManager
import android.util.Log

/** What the device suggests for each never-blocked category, read once at first-run setup. */
data class DerivedDefaults(
    val self: String,
    val dialer: String?,
    val sms: String?,
    val camera: Set<String>,
    val maps: Set<String>,
    val settings: Set<String>
)

/**
 * Reads the device's defaults to prefill first-run setup ([SetupBootstrap.prefill]). Called
 * exactly once, from setup — never by [PolicyEngine]: after setup the stored list is the whole
 * truth and nothing is re-derived, so a device default changing later can't change what is
 * never blocked.
 *
 * Only a suggestion for the user to confirm, so a category that can't be read is just left
 * empty; [SetupBootstrap] refuses to proceed if that leaves no dialer or no Settings.
 * Camera/maps/Settings take every system (or updated-system) handler of the category intent,
 * not the user's chosen default, so a third-party app declaring the same intent filter isn't
 * suggested as a never-blocked system app.
 */
class AndroidDefaultsDeriver(
    private val context: Context,
    private val packageManager: PackageManager = context.packageManager
) {

    fun derive(): DerivedDefaults = DerivedDefaults(
        self = context.packageName,
        dialer = readOrNull("dialer") { context.getSystemService(TelecomManager::class.java)?.defaultDialerPackage },
        sms = readOrNull("sms") { Telephony.Sms.getDefaultSmsPackage(context) },
        camera = systemHandlers(Intent(MediaStore.ACTION_IMAGE_CAPTURE)),
        maps = systemHandlers(Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0"))),
        settings = systemHandlers(Intent(Settings.ACTION_SETTINGS))
    )

    private fun <T> readOrNull(category: String, block: () -> T?): T? = try {
        block()
    } catch (e: Exception) {
        Log.w(TAG, "Could not read default $category", e)
        null
    }

    private fun systemHandlers(intent: Intent): Set<String> = readOrNull(intent.toString()) {
        packageManager
            .queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
            .mapNotNull { it.activityInfo?.packageName }
            .filterTo(mutableSetOf(), ::isSystemPackage)
    }.orEmpty()

    private fun isSystemPackage(packageName: String): Boolean = try {
        val flags = packageManager.getApplicationInfo(packageName, 0).flags
        flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
    } catch (e: PackageManager.NameNotFoundException) {
        false
    }

    private companion object {
        const val TAG = "DefaultsDeriver"
    }
}
