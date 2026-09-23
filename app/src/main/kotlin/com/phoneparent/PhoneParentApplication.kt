package com.phoneparent

import android.app.Application
import android.app.NotificationManager
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import android.util.Log
import com.phoneparent.agent.AgentToolbox
import com.phoneparent.agent.AndroidUsageSource
import com.phoneparent.agent.AnthropicMessagesClientFactory
import com.phoneparent.agent.ApiKeyStore
import com.phoneparent.agent.ContextBuilder
import com.phoneparent.agent.EncryptedApiKeyStore
import com.phoneparent.agent.ExecutorPolicyRunner
import com.phoneparent.agent.Negotiator
import com.phoneparent.agent.NotificationManagerDnd
import com.phoneparent.agent.PackageManagerLabeler
import com.phoneparent.data.PolicyDatabase
import com.phoneparent.data.RoomContactAllowanceStore
import com.phoneparent.data.RoomEmergencyUnlockStore
import com.phoneparent.data.RoomGrantLog
import com.phoneparent.data.RoomGrantStore
import com.phoneparent.data.RoomPolicySetupStore
import com.phoneparent.policy.AlarmManagerExpiryScheduler
import com.phoneparent.policy.AndroidPackageEnumerator
import com.phoneparent.policy.DevicePolicySuspendController
import com.phoneparent.policy.EmergencyUnlockStore
import com.phoneparent.policy.MonotonicClock
import com.phoneparent.policy.PolicyEngine
import com.phoneparent.policy.SharedPreferencesClockAnchorStore
import com.phoneparent.policy.UserRestrictions
import com.phoneparent.webblock.SharedPreferencesWebBlockPrefs
import java.time.Instant
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Wires the [PolicyEngine] singleton and its dependencies, and owns the single background
 * thread all policy operations serialize through (grant, revoke, expiry, reconciliation) so
 * SQLite writes and DevicePolicyManager suspend calls never interleave across triggers
 * (debug UI, alarm fire, boot, the agent's tools).
 *
 * Also wires the phase-4 [Negotiator], which runs on its own [agentExecutor]: a model round-trip
 * takes seconds and must not hold the policy thread, so its tools hop onto [policyExecutor] for
 * each PolicyEngine call instead.
 */
class PhoneParentApplication : Application() {

    lateinit var policyEngine: PolicyEngine
        private set

    val policyExecutor: ExecutorService = Executors.newSingleThreadExecutor()

    /** Where negotiations run, one at a time, so they queue instead of racing each other. */
    val agentExecutor: ExecutorService = Executors.newSingleThreadExecutor()

    val apiKeyStore: ApiKeyStore by lazy { EncryptedApiKeyStore(this) }

    lateinit var negotiator: Negotiator
        private set

    lateinit var emergencyUnlockStore: EmergencyUnlockStore
        private set

    private lateinit var devicePolicyManager: DevicePolicyManager
    private lateinit var adminComponent: ComponentName

    override fun onCreate() {
        super.onCreate()

        val db = PolicyDatabase.get(this)
        devicePolicyManager = getSystemService(DevicePolicyManager::class.java)
        adminComponent = ComponentName(this, AdminReceiver::class.java)
        emergencyUnlockStore = RoomEmergencyUnlockStore(db.emergencyUnlockDao())

        // Wraps Instant.now() so expiry can never be extended by winding the wall clock back —
        // see MonotonicClock's KDoc. DISALLOW_CONFIG_DATE_TIME (below) is the primary defense;
        // this is the cross-check for whenever that restriction doesn't apply (before setup, or
        // after an emergency unlock clears it).
        val monotonicClock = MonotonicClock(
            wallClock = { Instant.now() },
            elapsedRealtimeMillis = { SystemClock.elapsedRealtime() },
            anchorStore = SharedPreferencesClockAnchorStore(this)
        )

        val packageEnumerator = AndroidPackageEnumerator(packageManager)
        policyEngine = PolicyEngine(
            packageEnumerator = packageEnumerator,
            setupStore = RoomPolicySetupStore(db.policySetupDao()),
            grantStore = RoomGrantStore(db.grantDao()),
            suspendController = DevicePolicySuspendController(devicePolicyManager, adminComponent),
            expiryScheduler = AlarmManagerExpiryScheduler(this),
            clock = monotonicClock::now,
            isEmergencyUnlocked = { emergencyUnlockStore.load()?.unlockedAt != null },
            onError = { message, throwable -> Log.e(TAG, message, throwable) }
        )
        negotiator = buildNegotiator(db, packageEnumerator)

        // Whatever the store says must be made true of actual suspend state before anything
        // else runs, in case the process died mid-transition or a grant expired while it was
        // dead. Only meaningful once we hold Device Owner; phase 1's debug screen is still
        // reachable before provisioning, so skip reconciling until then.
        policyExecutor.execute { performDeviceOwnerStartupTasks() }
    }

    /**
     * Everything that must be true every time this app starts as Device Owner (app start or
     * BOOT_COMPLETED — [com.phoneparent.receivers.BootReceiver] calls this too): reconcile
     * suspend state, (re-)apply the phase-6 user restrictions unless the emergency unlock code
     * has already lifted them, and re-pin HOME. All three are idempotent, so calling this on
     * every start is safe.
     */
    fun performDeviceOwnerStartupTasks() {
        if (!devicePolicyManager.isDeviceOwnerApp(packageName)) return
        try {
            policyEngine.reconcile()
        } catch (e: Exception) {
            Log.e(TAG, "Startup reconciliation failed", e)
        }
        if (emergencyUnlockStore.load()?.unlockedAt == null) {
            UserRestrictions.apply(devicePolicyManager, adminComponent)
        }
        registerAsHomeIfOwner(devicePolicyManager, adminComponent)
        activateWebBlockIfConfigured()
    }

    /**
     * Registers WebBlock as an always-on VPN via the Device Owner API, which (unlike a regular
     * app requesting VPN permission) needs no interactive user consent. Only *always-on*, not
     * *lockdown* — see `WebBlockVpnService`'s KDoc for why lockdown is deferred — and only once
     * the owner has actually configured a blocklist in Settings; forcing a VPN on for an empty
     * list would be a behavior change with no benefit.
     */
    private fun activateWebBlockIfConfigured() {
        if (SharedPreferencesWebBlockPrefs(this).blockedDomains().isEmpty()) return
        try {
            devicePolicyManager.setAlwaysOnVpnPackage(adminComponent, packageName, /* lockdownEnabled = */ false)
        } catch (e: Exception) {
            Log.e(TAG, "setAlwaysOnVpnPackage failed", e)
        }
    }

    /**
     * The emergency unlock code's other half, called by [EmergencyUnlockActivity] once
     * [com.phoneparent.policy.EmergencyUnlockGate] has already verified the code and persisted
     * `unlockedAt` on the store: clears the phase-6 restrictions [UserRestrictions] applied and
     * reconciles, which now unsuspends every package (see [PolicyEngine]'s `isEmergencyUnlocked`
     * bypass) — together, "removes all restrictions" per PLAN.md's verification.
     */
    fun applyEmergencyUnlock() {
        UserRestrictions.clear(devicePolicyManager, adminComponent)
        policyEngine.reconcile()
    }

    private fun buildNegotiator(db: PolicyDatabase, packageEnumerator: AndroidPackageEnumerator): Negotiator {
        val labeler = PackageManagerLabeler(packageManager)
        val dnd = NotificationManagerDnd(getSystemService(NotificationManager::class.java))
        val contacts = RoomContactAllowanceStore(db.contactAllowanceDao())
        val gateStatus = AndroidNotificationGateStatus(this)
        val grantLog = RoomGrantLog(db.agentLogDao())
        val policyRunner = ExecutorPolicyRunner(policyExecutor)
        val logError: (String, Throwable) -> Unit = { message, throwable -> Log.e(TAG, message, throwable) }
        val contextBuilder = ContextBuilder(
            policyEngine = policyEngine,
            packageEnumerator = packageEnumerator,
            labeler = labeler,
            usageSource = AndroidUsageSource(this),
            dnd = dnd,
            contacts = contacts,
            log = grantLog,
            policy = policyRunner,
            gateStatus = gateStatus
        )
        return Negotiator(
            clientFactory = AnthropicMessagesClientFactory(),
            apiKeys = apiKeyStore,
            contextBuilder = contextBuilder,
            toolbox = AgentToolbox(
                policyEngine = policyEngine,
                packageEnumerator = packageEnumerator,
                labeler = labeler,
                dnd = dnd,
                contacts = contacts,
                log = grantLog,
                contextBuilder = contextBuilder,
                policy = policyRunner,
                gateStatus = gateStatus,
                onError = logError
            ),
            log = grantLog,
            onError = logError
        )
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
