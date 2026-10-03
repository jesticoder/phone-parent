package com.phoneparent

import android.app.Application
import android.app.NotificationManager
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.SystemClock
import android.util.Log
import com.phoneparent.agent.AgentEndpoints
import com.phoneparent.agent.AgentProvider
import com.phoneparent.agent.AgentSettingsStore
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
import com.phoneparent.agent.SharedPrefsAgentSettingsStore
import com.phoneparent.data.PolicyDatabase
import com.phoneparent.data.RoomContactAllowanceStore
import com.phoneparent.data.RoomEmergencyUnlockStore
import com.phoneparent.data.RoomGrantLog
import com.phoneparent.data.RoomGrantStore
import com.phoneparent.data.RoomPolicySetupStore
import com.phoneparent.monitor.DriftMonitor
import com.phoneparent.monitor.MonitorPolicy
import com.phoneparent.monitor.VisionJudge
import com.phoneparent.onboarding.AppCatalog
import com.phoneparent.onboarding.OnboardingAgent
import com.phoneparent.onboarding.OnboardingSession
import com.phoneparent.policy.AlarmManagerExpiryScheduler
import com.phoneparent.policy.AndroidPackageEnumerator
import com.phoneparent.policy.DevicePolicySuspendController
import com.phoneparent.policy.EmergencyUnlockStore
import com.phoneparent.policy.MonotonicClock
import com.phoneparent.policy.PolicyEngine
import com.phoneparent.policy.SharedPreferencesClockAnchorStore
import com.phoneparent.policy.UserRestrictions
import com.phoneparent.policy.EmergencyUnlockCode
import com.phoneparent.policy.EmergencyUnlockGate
import com.phoneparent.policy.EmergencyUnlockRecord
import com.phoneparent.policy.PolicyStoreCorruptException
import com.phoneparent.webblock.DevicePolicyAlwaysOnVpn
import com.phoneparent.webblock.SharedPreferencesWebBlockPrefs
import com.phoneparent.webblock.WebBlockController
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
 *
 * And flexible mode's behavioural monitor: the shared [driftMonitor] state (fed by [MonitorService],
 * appealed from [LauncherActivity]), [monitorPolicy] for its reads and re-blocks, and [visionJudge],
 * which shares the agent's API client factory, provider settings, and keys.
 */
class PhoneParentApplication : Application() {

    lateinit var policyEngine: PolicyEngine
        private set

    val policyExecutor: ExecutorService = Executors.newSingleThreadExecutor()

    /** Where negotiations run, one at a time, so they queue instead of racing each other. */
    val agentExecutor: ExecutorService = Executors.newSingleThreadExecutor()

    /** The Claude (Anthropic direct) key; its slot predates OpenRouter support and keeps its name. */
    val apiKeyStore: ApiKeyStore by lazy { EncryptedApiKeyStore(this) }

    val openRouterKeyStore: ApiKeyStore by lazy { EncryptedApiKeyStore(this, EncryptedApiKeyStore.Slot.OPENROUTER) }

    /** Provider and model choice, set only on the adb-only [MainActivity]. */
    val agentSettingsStore: AgentSettingsStore by lazy { SharedPrefsAgentSettingsStore(this) }

    internal val agentEndpoints by lazy {
        AgentEndpoints(
            agentSettingsStore,
            mapOf(AgentProvider.ANTHROPIC to apiKeyStore, AgentProvider.OPENROUTER to openRouterKeyStore)
        )
    }

    /** One Messages API client factory for the negotiation agent and the monitor's vision check alike. */
    internal val messagesClientFactory = AnthropicMessagesClientFactory()

    /** First-run onboarding's progress while it runs (see [OnboardingActivity]); null otherwise. Main thread only. */
    private var onboardingSession: OnboardingSession? = null

    /** The effective clock policy runs on (see [MonotonicClock]); the monitor times its rules by it too. */
    lateinit var clock: () -> Instant
        private set

    /** Flexible mode's drift state, shared by [MonitorService] and [LauncherActivity]'s appeal. */
    val driftMonitor = DriftMonitor()

    lateinit var monitorPolicy: MonitorPolicy
        private set

    lateinit var visionJudge: VisionJudge
        private set

    lateinit var negotiator: Negotiator
        private set

    lateinit var emergencyUnlockStore: EmergencyUnlockStore
        private set

    /** The plaintext of the unacknowledged emergency code issued in this process. Memory only,
     *  never persisted; touched only on [policyExecutor]. */
    private var pendingEmergencyCode: String? = null

    private lateinit var devicePolicyManager: DevicePolicyManager
    private lateinit var adminComponent: ComponentName
    private lateinit var webBlock: WebBlockController

    override fun onCreate() {
        super.onCreate()

        val db = PolicyDatabase.get(this)
        devicePolicyManager = getSystemService(DevicePolicyManager::class.java)
        adminComponent = ComponentName(this, AdminReceiver::class.java)
        emergencyUnlockStore = RoomEmergencyUnlockStore(db.emergencyUnlockDao())
        webBlock = WebBlockController(
            SharedPreferencesWebBlockPrefs(this),
            DevicePolicyAlwaysOnVpn(this, devicePolicyManager, adminComponent)
        )

        // Wraps Instant.now() so expiry can never be extended by winding the wall clock back —
        // see MonotonicClock's KDoc. DISALLOW_CONFIG_DATE_TIME (below) is the primary defense;
        // this is the cross-check for whenever that restriction doesn't apply (before setup, or
        // after an emergency unlock clears it).
        val monotonicClock = MonotonicClock(
            wallClock = { Instant.now() },
            elapsedRealtimeMillis = { SystemClock.elapsedRealtime() },
            anchorStore = SharedPreferencesClockAnchorStore(this)
        )
        clock = monotonicClock::now

        val packageEnumerator = AndroidPackageEnumerator(packageManager)
        policyEngine = PolicyEngine(
            packageEnumerator = packageEnumerator,
            setupStore = RoomPolicySetupStore(db.policySetupDao()),
            grantStore = RoomGrantStore(db.grantDao()),
            suspendController = DevicePolicySuspendController(devicePolicyManager, adminComponent),
            expiryScheduler = AlarmManagerExpiryScheduler(this, clock = monotonicClock::now),
            clock = monotonicClock::now,
            isEmergencyUnlocked = { emergencyUnlockStore.load()?.unlockedAt != null },
            onError = { message, throwable -> Log.e(TAG, message, throwable) }
        )
        negotiator = buildNegotiator(db, packageEnumerator)
        buildMonitor(db)

        // Whatever the store says must be made true of actual suspend state before anything
        // else runs, in case the process died mid-transition or a grant expired while it was
        // dead. Only meaningful once we hold Device Owner; phase 1's debug screen is still
        // reachable before provisioning, so skip reconciling until then.
        policyExecutor.execute { performDeviceOwnerStartupTasks() }
    }

    /**
     * Everything that must be true every time this app starts as Device Owner (app start or
     * BOOT_COMPLETED — [com.phoneparent.receivers.BootReceiver] calls this too) and once the owner
     * confirms seeing the emergency code ([acknowledgeEmergencyCode]): reconcile suspend state,
     * (re-)apply the phase-6 user restrictions once setup is complete and the code has been
     * confirmed as seen ([EmergencyUnlockGate.restrictionsApply]), re-pin HOME, and activate
     * WebBlock. Once the code has been used, restrictions and WebBlock are lifted again instead,
     * so an unlock interrupted before [applyEmergencyUnlock] finished still converges. All
     * idempotent, so calling this on every start is safe.
     */
    fun performDeviceOwnerStartupTasks() {
        if (!devicePolicyManager.isDeviceOwnerApp(packageName)) return
        try {
            policyEngine.reconcile()
        } catch (e: Exception) {
            Log.e(TAG, "Startup reconciliation failed", e)
        }
        val record = emergencyUnlockStore.load()
        val isSetUp = try {
            policyEngine.isSetUp()
        } catch (e: PolicyStoreCorruptException) {
            Log.e(TAG, "Setup store unreadable, leaving user restrictions as they are", e)
            false
        }
        val unlocked = record?.unlockedAt != null
        if (unlocked) {
            UserRestrictions.clear(devicePolicyManager, adminComponent)
            webBlock.lift()
        } else if (EmergencyUnlockGate.restrictionsApply(isSetUp, record)) {
            UserRestrictions.apply(
                devicePolicyManager,
                adminComponent,
                UserRestrictions.forBuild(BuildConfig.DEV_RESTRICTION_EXEMPT)
            )
        }
        registerAsHomeIfOwner(devicePolicyManager, adminComponent)
        webBlock.activateIfConfigured(unlocked)
        if (isSetUp) disableOnboardingEntry()
    }

    /** The running onboarding's progress, created on first use. Main thread only. */
    fun onboardingSession(): OnboardingSession = onboardingSession ?: OnboardingSession(
        OnboardingAgent(
            clientFactory = messagesClientFactory,
            endpoints = agentEndpoints,
            catalog = {
                val labeler = PackageManagerLabeler(packageManager)
                AppCatalog(
                    installed = (AndroidPackageEnumerator(packageManager).launchablePackages() - packageName)
                        .associateWith(labeler::label),
                    alreadyListed = onboardingSession?.state?.prefill?.map { it.packageName }?.toSet().orEmpty()
                )
            },
            onError = { message, throwable -> Log.w(TAG, message, throwable) }
        )
    ).also { onboardingSession = it }

    /** Drops onboarding's in-memory progress once setup is stored. Main thread only. */
    fun endOnboarding() {
        onboardingSession = null
    }

    /**
     * Turns off the app-drawer entry into onboarding ([OnboardingActivity]'s LAUNCHER alias) once
     * setup is stored, so after setup there is no entry point into it at all; the activity itself
     * also refuses to run once set up. Idempotent, so it runs on every start too.
     */
    fun disableOnboardingEntry() {
        try {
            packageManager.setComponentEnabledSetting(
                ComponentName(this, ONBOARDING_ENTRY),
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.DONT_KILL_APP
            )
        } catch (e: Exception) {
            Log.e(TAG, "Disabling the onboarding entry failed", e)
        }
    }

    /**
     * Generates a fresh emergency unlock code, persists only its salted hash (replacing any
     * earlier, unconfirmed one), and returns the plaintext for [EmergencyCodeRevealActivity] to
     * show. The plaintext is kept only in memory ([pendingEmergencyCode]) until acknowledged,
     * never persisted. Call on [policyExecutor].
     */
    fun issueEmergencyCode(): String {
        val code = EmergencyUnlockCode.generate()
        val salt = EmergencyUnlockCode.newSalt()
        emergencyUnlockStore.save(EmergencyUnlockRecord(salt, EmergencyUnlockCode.hash(code, salt), Instant.now()))
        pendingEmergencyCode = code
        return code
    }

    /**
     * If setup is complete but no code has been confirmed as seen, returns the code to reveal
     * again; otherwise null. That is the same code issued earlier in this process while it is
     * still the stored one ([pendingEmergencyCode], memory only), so resuming HOME never churns
     * it; only when no plaintext survives (a new process after dying before acknowledgement) is a
     * fresh code issued, since the old one was never persisted. Call on [policyExecutor].
     */
    fun reissueEmergencyCodeIfUnacknowledged(): String? {
        val record = emergencyUnlockStore.load()
        if (!EmergencyUnlockGate.needsReveal(policyEngine.isSetUp(), record)) return null
        return EmergencyUnlockGate.reusableCode(record, pendingEmergencyCode) ?: issueEmergencyCode()
    }

    /**
     * Records that the owner confirmed seeing [shownCode] and, now that there's a known way back
     * out, applies the restrictions. Returns false, confirming nothing, for a stale code (since
     * replaced by a reissue), which no longer unlocks anything. Call on [policyExecutor].
     */
    fun acknowledgeEmergencyCode(shownCode: String): Boolean {
        val acknowledged = EmergencyUnlockGate.acknowledge(emergencyUnlockStore.load(), shownCode, Instant.now())
            ?: return false
        emergencyUnlockStore.save(acknowledged)
        pendingEmergencyCode = null
        performDeviceOwnerStartupTasks()
        return true
    }

    /**
     * Saves the WebBlock blocklist edited in [SettingsActivity], refusing (returning false) a
     * removal after setup unless the emergency unlock has been used — see [WebBlockController].
     * Reads the policy stores, so call it on [policyExecutor].
     */
    fun updateWebBlocklist(text: String): Boolean = webBlock.updateBlocklist(
        text,
        isSetUp = policyEngine.isSetUp(),
        unlocked = emergencyUnlockStore.load()?.unlockedAt != null
    )

    /**
     * The emergency unlock code's other half, called by [EmergencyUnlockActivity] once
     * [com.phoneparent.policy.EmergencyUnlockGate] has already verified the code and persisted
     * `unlockedAt` on the store: clears the phase-6 restrictions [UserRestrictions] applied, turns
     * WebBlock off, and reconciles, which now unsuspends every package (see [PolicyEngine]'s
     * `isEmergencyUnlocked` bypass) — together, "removes all restrictions" per PLAN.md's
     * verification.
     */
    fun applyEmergencyUnlock() {
        UserRestrictions.clear(devicePolicyManager, adminComponent)
        webBlock.lift()
        policyEngine.reconcile()
    }

    private fun buildMonitor(db: PolicyDatabase) {
        monitorPolicy = MonitorPolicy(
            policyEngine = policyEngine,
            policy = ExecutorPolicyRunner(policyExecutor),
            log = RoomGrantLog(db.agentLogDao()),
            labeler = PackageManagerLabeler(packageManager),
            selfPackage = packageName,
            isEmergencyUnlocked = { emergencyUnlockStore.load()?.unlockedAt != null },
            clock = clock,
            onError = { message, throwable -> Log.e(TAG, message, throwable) }
        )
        visionJudge = VisionJudge(
            clientFactory = messagesClientFactory,
            endpoints = agentEndpoints,
            onError = { message, throwable -> Log.w(TAG, message, throwable) }
        )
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
            gateStatus = gateStatus,
            monitoringStatus = AndroidMonitoringStatus(this)
        )
        return Negotiator(
            clientFactory = messagesClientFactory,
            endpoints = agentEndpoints,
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

        /** The manifest's LAUNCHER `activity-alias` for [OnboardingActivity]. */
        const val ONBOARDING_ENTRY = "com.phoneparent.OnboardingEntry"
    }
}
