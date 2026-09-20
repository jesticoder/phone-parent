package com.phoneparent.policy

import android.content.Intent
import android.content.pm.PackageManager

/** Seam over [PackageManager] so PolicyEngine logic is unit-testable without a device. */
interface PackageEnumerator {
    /** Every package with an activity that responds to the launcher intent (MAIN/LAUNCHER). */
    fun launchablePackages(): Set<String>
}

class AndroidPackageEnumerator(private val packageManager: PackageManager) : PackageEnumerator {
    override fun launchablePackages(): Set<String> {
        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        @Suppress("DEPRECATION")
        val resolved = packageManager.queryIntentActivities(launcherIntent, 0)
        return resolved.map { it.activityInfo.packageName }.toSet()
    }
}
