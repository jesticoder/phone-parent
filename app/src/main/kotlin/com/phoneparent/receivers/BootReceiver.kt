package com.phoneparent.receivers

import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.phoneparent.PhoneParentApplication

/**
 * Alarms don't survive a reboot, and a grant that expired while the device was off must not
 * come back unsuspended just because nothing fired. Reconciling here re-arms every still-active
 * grant's alarm and re-suspends anything already past expiry, before the owner can open a
 * package that should no longer be allowed.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return

        val app = context.applicationContext as PhoneParentApplication
        val pendingResult = goAsync()
        app.policyExecutor.execute {
            try {
                val dpm = context.getSystemService(DevicePolicyManager::class.java)
                if (dpm.isDeviceOwnerApp(context.packageName)) {
                    app.policyEngine.reconcile()
                }
            } finally {
                pendingResult.finish()
            }
        }
    }
}
