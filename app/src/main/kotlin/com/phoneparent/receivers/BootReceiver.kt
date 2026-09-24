package com.phoneparent.receivers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.phoneparent.PhoneParentApplication

/**
 * Alarms don't survive a reboot, and a grant that expired while the device was off must not
 * come back unsuspended just because nothing fired. Nor do the phase-6 user restrictions survive
 * a reboot on their own — Device Owner re-applies them fresh each boot the same way it re-derives
 * suspend state. [PhoneParentApplication.performDeviceOwnerStartupTasks] is exactly what
 * `onCreate()` already runs at app start, reused here so boot and start can't drift apart.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return

        val app = context.applicationContext as PhoneParentApplication
        val pendingResult = goAsync()
        app.policyExecutor.execute {
            try {
                app.performDeviceOwnerStartupTasks()
            } finally {
                pendingResult.finish()
            }
        }
    }
}
