package com.phoneparent.policy

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.util.Log

/** Seam over [DevicePolicyManager]'s package-suspend calls so PolicyEngine is unit-testable. */
interface SuspendController {
    fun suspend(packages: Set<String>)
    fun unsuspend(packages: Set<String>)
    fun isSuspended(packageName: String): Boolean
}

class DevicePolicySuspendController(
    private val devicePolicyManager: DevicePolicyManager,
    private val adminComponent: ComponentName
) : SuspendController {

    override fun suspend(packages: Set<String>) = setSuspended(packages, true)

    override fun unsuspend(packages: Set<String>) = setSuspended(packages, false)

    override fun isSuspended(packageName: String): Boolean = try {
        devicePolicyManager.isPackageSuspended(adminComponent, packageName)
    } catch (e: Exception) {
        // Not installed, or not Device Owner yet — treat as "not suspended" for read purposes.
        Log.w(TAG, "isPackageSuspended failed for $packageName", e)
        false
    }

    private fun setSuspended(packages: Set<String>, suspended: Boolean) {
        if (packages.isEmpty()) return
        for (pkg in packages) {
            try {
                devicePolicyManager.setPackagesSuspended(adminComponent, arrayOf(pkg), suspended)
            } catch (e: Exception) {
                // Most commonly: package not installed, or it's our own package (DPM refuses to
                // suspend the Device Owner app itself). Log and keep going with the rest.
                Log.w(TAG, "setPackagesSuspended($pkg, $suspended) failed", e)
            }
        }
    }

    companion object {
        private const val TAG = "SuspendController"
    }
}
