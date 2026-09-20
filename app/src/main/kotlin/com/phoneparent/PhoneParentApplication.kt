package com.phoneparent

import android.app.Application
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.util.Log
import com.phoneparent.data.PolicyDatabase
import com.phoneparent.data.RoomConfiguredWhitelistStore
import com.phoneparent.data.RoomGrantStore
import com.phoneparent.policy.AlarmManagerExpiryScheduler
import com.phoneparent.policy.AndroidPackageEnumerator
import com.phoneparent.policy.AndroidWhitelistResolver
import com.phoneparent.policy.DevicePolicySuspendController
import com.phoneparent.policy.PolicyEngine
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Wires the [PolicyEngine] singleton and its dependencies, and owns the single background
 * thread all policy operations serialize through (grant, revoke, expiry, reconciliation) so
 * SQLite writes and DevicePolicyManager suspend calls never interleave across triggers
 * (debug UI, alarm fire, boot).
 */
class PhoneParentApplication : Application() {

    lateinit var policyEngine: PolicyEngine
        private set

    val policyExecutor: ExecutorService = Executors.newSingleThreadExecutor()

    override fun onCreate() {
        super.onCreate()

        val db = PolicyDatabase.get(this)
        val devicePolicyManager = getSystemService(DevicePolicyManager::class.java)
        val adminComponent = ComponentName(this, AdminReceiver::class.java)

        policyEngine = PolicyEngine(
            packageEnumerator = AndroidPackageEnumerator(packageManager),
            whitelistResolver = AndroidWhitelistResolver(this),
            configuredWhitelistStore = RoomConfiguredWhitelistStore(db.configuredWhitelistDao()),
            grantStore = RoomGrantStore(db.grantDao()),
            suspendController = DevicePolicySuspendController(devicePolicyManager, adminComponent),
            expiryScheduler = AlarmManagerExpiryScheduler(this),
            onError = { message, throwable -> Log.e(TAG, message, throwable) }
        )

        // Whatever the store says must be made true of actual suspend state before anything
        // else runs, in case the process died mid-transition or a grant expired while it was
        // dead. Only meaningful once we hold Device Owner; phase 1's debug screen is still
        // reachable before provisioning, so skip reconciling until then.
        policyExecutor.execute {
            if (devicePolicyManager.isDeviceOwnerApp(packageName)) {
                try {
                    policyEngine.reconcile()
                } catch (e: Exception) {
                    Log.e(TAG, "Startup reconciliation failed", e)
                }
            }
        }
    }

    companion object {
        private const val TAG = "PhoneParentApplication"
    }
}
