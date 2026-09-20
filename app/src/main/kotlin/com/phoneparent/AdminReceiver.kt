package com.phoneparent

import android.app.admin.DeviceAdminReceiver
import android.content.Context
import android.content.Intent
import android.widget.Toast

/**
 * Registered in the manifest as com.phoneparent/.AdminReceiver, which is the exact
 * component name `dpm set-device-owner` expects (see PLAN.md, phase 1).
 */
class AdminReceiver : DeviceAdminReceiver() {

    override fun onEnabled(context: Context, intent: Intent) {
        super.onEnabled(context, intent)
        Toast.makeText(context, "Phone Parent device admin enabled", Toast.LENGTH_SHORT).show()
    }

    override fun onDisabled(context: Context, intent: Intent) {
        super.onDisabled(context, intent)
        Toast.makeText(context, "Phone Parent device admin disabled", Toast.LENGTH_SHORT).show()
    }
}
