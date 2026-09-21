package com.phoneparent

import android.app.Application
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.util.Log
import com.phoneparent.data.PolicyDatabase
import com.phoneparent.data.RoomGrantStore
import com.phoneparent.data.RoomPolicySetupStore
import com.phoneparent.policy.AlarmManagerExpiryScheduler
import com.phoneparent.policy.AndroidPackageEnumerator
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
            setupStore = RoomPolicySetupStore(db.policySetupDao()),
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
                registerAsHomeIfOwner(devicePolicyManager, adminComponent)
            }
        }
    }

    /**
     * Pins [LauncherActivity] as the persistent preferred HOME so it can't be swapped away from
     * Settings the way a normal default-app choice can (phase 3). Safe to call on every start:
     * this app is already pinned in the stored never-blocked list once setup completes, so
     * becoming HOME never risks locking the user out — see AGENTS.md. Idempotent: the platform's
     * `addPersistentPreferredActivity` appends without de-duplicating, so we clear this app's
     * existing persistent-preferred filters first rather than growing the stored list by one
     * entry on every start/boot.
     */
    private fun registerAsHomeIfOwner(devicePolicyManager: DevicePolicyManager, adminComponent: ComponentName) {
        try {
            val homeFilter = IntentFilter(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                addCategory(Intent.CATEGORY_DEFAULT)
            }
            devicePolicyManager.clearPackagePersistentPreferredActivities(adminComponent, packageName)
            devicePolicyManager.addPersistentPreferredActivity(
                adminComponent,
                homeFilter,
                ComponentName(this, LauncherActivity::class.java)
            )
        } catch (e: SecurityException) {
            Log.e(TAG, "addPersistentPreferredActivity failed despite being Device Owner", e)
        }
    }

    companion object {
        private const val TAG = "PhoneParentApplication"
    }
}
