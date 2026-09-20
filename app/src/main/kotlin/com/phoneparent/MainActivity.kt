package com.phoneparent

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.os.Bundle
import android.util.Log
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

/**
 * Debug-only screen for phase 1: no launcher/HOME behaviour, no agent, no policy engine.
 * Just proves Device Owner is held and that it can suspend/unsuspend one app and block
 * its own uninstall, per PLAN.md's phase-1 completion point.
 */
class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "PhoneParentDebug"

        // Clock app: present as a real launcher activity on the google_apis (non-Play)
        // x86_64 system image used for this phase's verification (this image has no
        // com.android.calculator2). Phase 2's PolicyEngine will pick targets dynamically
        // instead of hard-coding one; this constant only needs to hold for the phase-1
        // debug button.
        private const val TARGET_PACKAGE = "com.google.android.deskclock"
    }

    private lateinit var devicePolicyManager: DevicePolicyManager
    private lateinit var adminComponent: ComponentName

    private lateinit var tvOwnerStatus: TextView
    private lateinit var tvTargetPackage: TextView
    private lateinit var tvSuspendedState: TextView
    private lateinit var btnToggleSuspend: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        devicePolicyManager = getSystemService(DevicePolicyManager::class.java)
        adminComponent = ComponentName(this, AdminReceiver::class.java)

        tvOwnerStatus = findViewById(R.id.tvOwnerStatus)
        tvTargetPackage = findViewById(R.id.tvTargetPackage)
        tvSuspendedState = findViewById(R.id.tvSuspendedState)
        btnToggleSuspend = findViewById(R.id.btnToggleSuspend)

        tvTargetPackage.text = "Target package: $TARGET_PACKAGE"
        btnToggleSuspend.setOnClickListener { onToggleSuspendClicked() }

        refreshState()
    }

    override fun onResume() {
        super.onResume()
        refreshState()
    }

    private fun isDeviceOwner(): Boolean = devicePolicyManager.isDeviceOwnerApp(packageName)

    private fun refreshState() {
        val isOwner = isDeviceOwner()

        tvOwnerStatus.text = if (isOwner) {
            "Device Owner: YES"
        } else {
            "Device Owner: NO — run:\n" +
                "adb shell dpm set-device-owner com.phoneparent/.AdminReceiver"
        }

        btnToggleSuspend.isEnabled = isOwner

        if (!isOwner) {
            tvSuspendedState.text = "Suspend state: unavailable (not Device Owner)"
            return
        }

        // Block our own uninstall now that we hold Device Owner. Safe to call repeatedly.
        try {
            devicePolicyManager.setUninstallBlocked(adminComponent, packageName, true)
        } catch (e: SecurityException) {
            Log.e(TAG, "setUninstallBlocked failed despite being Device Owner", e)
        }

        updateSuspendedReadout()
    }

    private fun updateSuspendedReadout() {
        try {
            val suspended = devicePolicyManager.isPackageSuspended(adminComponent, TARGET_PACKAGE)
            tvSuspendedState.text = "Suspend state: ${if (suspended) "SUSPENDED" else "not suspended"}"
            btnToggleSuspend.text = if (suspended) "Unsuspend" else "Suspend"
        } catch (e: SecurityException) {
            tvSuspendedState.text = "Suspend state: unknown ($TARGET_PACKAGE not found?)"
            Log.e(TAG, "isPackageSuspended failed", e)
        }
    }

    private fun onToggleSuspendClicked() {
        if (!isDeviceOwner()) return

        val currentlySuspended = try {
            devicePolicyManager.isPackageSuspended(adminComponent, TARGET_PACKAGE)
        } catch (e: SecurityException) {
            Log.e(TAG, "isPackageSuspended failed before toggle", e)
            tvSuspendedState.text = "Suspend state: error reading current state"
            return
        }

        try {
            devicePolicyManager.setPackagesSuspended(
                adminComponent,
                arrayOf(TARGET_PACKAGE),
                !currentlySuspended
            )
        } catch (e: SecurityException) {
            Log.e(TAG, "setPackagesSuspended failed", e)
            tvSuspendedState.text = "Suspend state: error toggling ($TARGET_PACKAGE)"
            return
        }

        updateSuspendedReadout()
    }
}
