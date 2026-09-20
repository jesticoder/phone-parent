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

/**
 * Seam for the dynamic (device-provided) half of the whitelist. PolicyEngine also has a
 * [ConfiguredWhitelistStore] for the half that can't be resolved this way (banking/2FA).
 */
interface WhitelistResolver {
    /** Best-effort: a category whose app isn't present on this device is simply omitted. */
    fun resolve(): Set<String>
}

/**
 * Resolves each whitelist category through a role/default-app API or intent resolution instead
 * of a hard-coded package name — phase 1 already hit a hard-coded-package trap
 * (`com.android.calculator2` doesn't exist on this project's `google_apis` emulator image).
 *
 * Categories: dialer, SMS, camera, maps, Settings, and this app itself. Banking/2FA has no
 * default-app API to resolve against, so it isn't attempted here; see [ConfiguredWhitelistStore].
 * A category whose handler isn't installed (e.g. no Maps app on a non-Play emulator image)
 * resolves to nothing for that slot rather than throwing — the rest of the whitelist still works.
 */
class AndroidWhitelistResolver(
    private val context: Context,
    private val packageManager: PackageManager = context.packageManager
) : WhitelistResolver {

    override fun resolve(): Set<String> {
        val result = mutableSetOf<String>()
        result += context.packageName

        resolveDialer()?.let { result += it }
        resolveSms()?.let { result += it }
        result += resolveByIntent(Intent(MediaStore.ACTION_IMAGE_CAPTURE))
        result += resolveByIntent(Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0")))
        result += resolveByIntent(Intent(Settings.ACTION_SETTINGS))

        return result
    }

    private fun resolveDialer(): String? = try {
        context.getSystemService(TelecomManager::class.java)?.defaultDialerPackage
    } catch (e: SecurityException) {
        Log.w(TAG, "defaultDialerPackage unavailable", e)
        null
    }

    private fun resolveSms(): String? = try {
        Telephony.Sms.getDefaultSmsPackage(context)
    } catch (e: SecurityException) {
        Log.w(TAG, "getDefaultSmsPackage unavailable", e)
        null
    }

    private fun resolveByIntent(intent: Intent): Set<String> = try {
        val default = packageManager
            .resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
            ?.activityInfo
            ?.packageName
        IntentHandlers.packagesFor(
            defaultPackage = default,
            handlers = {
                packageManager
                    .queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
                    .mapNotNull { it.activityInfo?.packageName }
            },
            isSystem = ::isSystemPackage
        )
    } catch (e: Exception) {
        Log.w(TAG, "resolveActivity failed for $intent", e)
        emptySet()
    }

    private fun isSystemPackage(packageName: String): Boolean = try {
        val flags = packageManager.getApplicationInfo(packageName, 0).flags
        flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
    } catch (e: PackageManager.NameNotFoundException) {
        false
    }

    companion object {
        private const val TAG = "WhitelistResolver"
    }
}

/**
 * Turns the outcome of an intent lookup into whitelist packages, with no Android dependency so
 * it can be exercised directly by unit tests.
 *
 * `PackageManager.resolveActivity` returns the activity *resolver* (package name [RESOLVER]),
 * not null, when several activities match and the user has set no default. That sentinel is not
 * a real handler: in that case every matching handler for the category is considered instead.
 *
 * Only system/updated-system handlers survive: otherwise the owner — the adversary — could
 * whitelist an app permanently and without a log entry just by installing something that
 * declares the same intent filter. A third-party handler stays reachable through a time-boxed
 * grant or the configured whitelist.
 */
object IntentHandlers {
    const val RESOLVER = "android"

    fun packagesFor(
        defaultPackage: String?,
        handlers: () -> List<String>,
        isSystem: (String) -> Boolean
    ): Set<String> {
        val candidates = when {
            defaultPackage == null -> emptyList()
            defaultPackage != RESOLVER -> listOf(defaultPackage)
            else -> handlers().filter { it != RESOLVER }
        }
        return candidates.filterTo(mutableSetOf(), isSystem)
    }
}
