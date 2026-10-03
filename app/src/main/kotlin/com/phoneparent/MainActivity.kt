package com.phoneparent

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.phoneparent.agent.AgentProvider
import com.phoneparent.agent.AgentSettings
import com.phoneparent.agent.ApiKeyStore
import com.phoneparent.policy.Grant
import com.phoneparent.policy.ListEditRefusedException
import com.phoneparent.policy.PolicySetup
import com.phoneparent.policy.PolicyStoreCorruptException
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Debug screen: proves Device Owner is held (phase 1), and exercises the PolicyEngine by hand —
 * grant a package for N minutes, watch its remaining time count down, revoke early, force a
 * reconciliation pass, or try to edit the stored never-blocked list (subject to its mode's gate).
 * Sends the owner to [OnboardingActivity] until first-run setup is complete. Also where the agent's
 * API keys are entered — Claude and OpenRouter, each in its own encrypted slot (see
 * [com.phoneparent.agent.EncryptedApiKeyStore]) — and its provider and negotiation/vision models
 * are chosen ([com.phoneparent.agent.AgentSettings]). Like the rest of this screen that is reachable
 * only via adb, never from the supervised HOME: letting the supervised user switch the
 * negotiation to a weaker model would be an escape hatch.
 */
class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "PhoneParentDebug"

        // Clock app: present as a real launcher activity on the google_apis (non-Play)
        // x86_64 system image used for this phase's verification (this image has no
        // com.android.calculator2). Used only for the standalone phase-1 toggle button below;
        // the policy engine section enforces the stored never-blocked list instead.
        private const val TARGET_PACKAGE = "com.google.android.deskclock"

        private const val REFRESH_INTERVAL_MS = 1000L
    }

    private lateinit var devicePolicyManager: DevicePolicyManager
    private lateinit var adminComponent: ComponentName

    private lateinit var tvOwnerStatus: TextView
    private lateinit var tvTargetPackage: TextView
    private lateinit var tvSuspendedState: TextView
    private lateinit var btnToggleSuspend: Button

    private lateinit var etGrantPackage: EditText
    private lateinit var etGrantMinutes: EditText
    private lateinit var etGrantReason: EditText
    private lateinit var btnGrant: Button
    private lateinit var btnReconcileNow: Button
    private lateinit var etNeverBlockedPackage: EditText
    private lateinit var btnNeverBlockedAdd: Button
    private lateinit var btnNeverBlockedRemove: Button
    private lateinit var tvNeverBlocked: TextView
    private lateinit var tvNoGrants: TextView
    private lateinit var llActiveGrants: LinearLayout
    private lateinit var tvApiKeyStatus: TextView
    private lateinit var etApiKey: EditText
    private lateinit var btnSaveApiKey: Button
    private lateinit var tvAgentSettingsStatus: TextView
    private lateinit var rgProvider: RadioGroup
    private lateinit var etNegotiationModel: EditText
    private lateinit var etVisionModel: EditText
    private lateinit var btnSaveAgentSettings: Button
    private lateinit var tvOpenRouterKeyStatus: TextView
    private lateinit var etOpenRouterKey: EditText
    private lateinit var btnSaveOpenRouterKey: Button

    private val mainHandler = Handler(Looper.getMainLooper())
    private val app: PhoneParentApplication by lazy { application as PhoneParentApplication }

    private val tickRefreshInFlight = AtomicBoolean(false)

    private val refreshTicker = object : Runnable {
        override fun run() {
            refreshActiveGrants(fromTicker = true)
            mainHandler.postDelayed(this, REFRESH_INTERVAL_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        devicePolicyManager = getSystemService(DevicePolicyManager::class.java)
        adminComponent = ComponentName(this, AdminReceiver::class.java)

        tvOwnerStatus = findViewById(R.id.tvOwnerStatus)
        tvTargetPackage = findViewById(R.id.tvTargetPackage)
        tvSuspendedState = findViewById(R.id.tvSuspendedState)
        btnToggleSuspend = findViewById(R.id.btnToggleSuspend)

        etGrantPackage = findViewById(R.id.etGrantPackage)
        etGrantMinutes = findViewById(R.id.etGrantMinutes)
        etGrantReason = findViewById(R.id.etGrantReason)
        btnGrant = findViewById(R.id.btnGrant)
        btnReconcileNow = findViewById(R.id.btnReconcileNow)
        etNeverBlockedPackage = findViewById(R.id.etNeverBlockedPackage)
        btnNeverBlockedAdd = findViewById(R.id.btnNeverBlockedAdd)
        btnNeverBlockedRemove = findViewById(R.id.btnNeverBlockedRemove)
        tvNeverBlocked = findViewById(R.id.tvNeverBlocked)
        tvNoGrants = findViewById(R.id.tvNoGrants)
        llActiveGrants = findViewById(R.id.llActiveGrants)
        tvApiKeyStatus = findViewById(R.id.tvApiKeyStatus)
        etApiKey = findViewById(R.id.etApiKey)
        btnSaveApiKey = findViewById(R.id.btnSaveApiKey)
        tvAgentSettingsStatus = findViewById(R.id.tvAgentSettingsStatus)
        rgProvider = findViewById(R.id.rgProvider)
        etNegotiationModel = findViewById(R.id.etNegotiationModel)
        etVisionModel = findViewById(R.id.etVisionModel)
        btnSaveAgentSettings = findViewById(R.id.btnSaveAgentSettings)
        tvOpenRouterKeyStatus = findViewById(R.id.tvOpenRouterKeyStatus)
        etOpenRouterKey = findViewById(R.id.etOpenRouterKey)
        btnSaveOpenRouterKey = findViewById(R.id.btnSaveOpenRouterKey)

        tvTargetPackage.text = "Target package: $TARGET_PACKAGE"
        btnToggleSuspend.setOnClickListener { onToggleSuspendClicked() }
        btnGrant.setOnClickListener { onGrantClicked() }
        btnReconcileNow.setOnClickListener { onReconcileClicked() }
        btnNeverBlockedAdd.setOnClickListener { onNeverBlockedClicked(add = true) }
        btnNeverBlockedRemove.setOnClickListener { onNeverBlockedClicked(add = false) }
        btnSaveApiKey.setOnClickListener { onSaveApiKeyClicked(app.apiKeyStore, etApiKey, AgentProvider.ANTHROPIC) }
        btnSaveOpenRouterKey.setOnClickListener {
            onSaveApiKeyClicked(app.openRouterKeyStore, etOpenRouterKey, AgentProvider.OPENROUTER)
        }
        rgProvider.setOnCheckedChangeListener { _, _ -> showModelHints(selectedProvider()) }
        btnSaveAgentSettings.setOnClickListener { onSaveAgentSettingsClicked() }
        refreshApiKeyStatus()
        loadAgentSettings()

        refreshState()
    }

    override fun onResume() {
        super.onResume()
        refreshState()
        mainHandler.post(refreshTicker)
    }

    override fun onPause() {
        super.onPause()
        mainHandler.removeCallbacks(refreshTicker)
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
        btnGrant.isEnabled = isOwner
        btnReconcileNow.isEnabled = isOwner
        btnNeverBlockedAdd.isEnabled = isOwner
        btnNeverBlockedRemove.isEnabled = isOwner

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
        refreshActiveGrants()
        refreshSetup()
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

    private fun onGrantClicked() {
        val pkg = etGrantPackage.text.toString().trim()
        val minutes = etGrantMinutes.text.toString().trim().toLongOrNull()
        val reason = etGrantReason.text.toString().trim().ifEmpty { "manual debug grant" }

        if (pkg.isEmpty() || minutes == null || minutes <= 0) {
            Toast.makeText(this, "Enter a package and a positive number of minutes", Toast.LENGTH_SHORT).show()
            return
        }

        app.policyExecutor.execute {
            try {
                app.policyEngine.grant(setOf(pkg), Duration.ofMinutes(minutes), reason)
                mainHandler.post {
                    Toast.makeText(this, "Granted $pkg for ${minutes}m", Toast.LENGTH_SHORT).show()
                    refreshState()
                }
            } catch (e: Exception) {
                Log.e(TAG, "grant failed", e)
                mainHandler.post { Toast.makeText(this, "Grant failed: ${e.message}", Toast.LENGTH_SHORT).show() }
            }
        }
    }

    private fun onReconcileClicked() {
        app.policyExecutor.execute {
            try {
                app.policyEngine.reconcile()
                mainHandler.post {
                    Toast.makeText(this, "Reconciled", Toast.LENGTH_SHORT).show()
                    refreshState()
                }
            } catch (e: Exception) {
                Log.e(TAG, "reconcile failed", e)
            }
        }
    }

    private fun onNeverBlockedClicked(add: Boolean) {
        val pkg = etNeverBlockedPackage.text.toString().trim()
        if (pkg.isEmpty()) {
            Toast.makeText(this, "Enter a package name", Toast.LENGTH_SHORT).show()
            return
        }

        app.policyExecutor.execute {
            try {
                if (add) {
                    app.policyEngine.addNeverBlocked(pkg)
                } else {
                    app.policyEngine.removeNeverBlocked(pkg)
                }
                mainHandler.post {
                    Toast.makeText(
                        this,
                        if (add) "Added $pkg to the never-blocked list" else "Removed $pkg from the never-blocked list",
                        Toast.LENGTH_SHORT
                    ).show()
                    refreshState()
                }
            } catch (e: ListEditRefusedException) {
                mainHandler.post { Toast.makeText(this, "Refused: ${e.message}", Toast.LENGTH_SHORT).show() }
            } catch (e: Exception) {
                Log.e(TAG, "never-blocked list update failed", e)
                mainHandler.post {
                    Toast.makeText(this, "List update failed: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    /** Shows the stored setup, or sends the owner to first-run setup if there is none yet. */
    private fun refreshSetup() {
        app.policyExecutor.execute {
            val setup = try {
                app.policyEngine.setupSnapshot()
            } catch (e: PolicyStoreCorruptException) {
                Log.e(TAG, "failed to read setup", e)
                mainHandler.post { tvNeverBlocked.text = "Never-blocked list unreadable" }
                return@execute
            }
            mainHandler.post {
                if (setup == null) {
                    startActivity(Intent(this, OnboardingActivity::class.java))
                } else {
                    tvNeverBlocked.text = describeSetup(setup)
                }
            }
        }
    }

    private fun describeSetup(setup: PolicySetup): String = buildString {
        append("Mode: ${setup.mode}\n")
        setup.goals?.let { append("Goals: $it\n") }
        setup.entries.sortedBy { it.packageName }.forEach {
            append(it.packageName)
            if (it.pinned) append(" (pinned)")
            append('\n')
        }
    }.trimEnd()

    private fun onSaveApiKeyClicked(store: ApiKeyStore, field: EditText, provider: AgentProvider) {
        val key = field.text.toString().trim()
        if (key.isEmpty()) {
            Toast.makeText(this, "Enter an API key", Toast.LENGTH_SHORT).show()
            return
        }
        app.agentExecutor.execute {
            val saved = try {
                store.set(key)
                true
            } catch (e: Exception) {
                Log.e(TAG, "saving ${provider.keyLabel} failed", e)
                false
            }
            mainHandler.post {
                field.text.clear()
                Toast.makeText(
                    this,
                    if (saved) "${provider.keyLabel} saved" else "Saving ${provider.keyLabel} failed",
                    Toast.LENGTH_SHORT
                ).show()
                refreshApiKeyStatus()
            }
        }
    }

    private fun refreshApiKeyStatus() {
        app.agentExecutor.execute {
            val hasClaudeKey = app.apiKeyStore.get() != null
            val hasOpenRouterKey = app.openRouterKeyStore.get() != null
            mainHandler.post {
                tvApiKeyStatus.text = if (hasClaudeKey) "API key: set" else "API key: not set"
                tvOpenRouterKeyStatus.text = if (hasOpenRouterKey) "API key: set" else "API key: not set"
            }
        }
    }

    private fun selectedProvider(): AgentProvider =
        if (rgProvider.checkedRadioButtonId == R.id.rbProviderOpenRouter) AgentProvider.OPENROUTER else AgentProvider.ANTHROPIC

    /** A blank model field means the provider's default, which the hint shows. */
    private fun showModelHints(provider: AgentProvider) {
        etNegotiationModel.hint = "Negotiation model (blank = ${provider.defaultNegotiationModel})"
        etVisionModel.hint = "Screenshot-check model (blank = ${provider.defaultVisionModel})"
    }

    private fun loadAgentSettings() {
        app.agentExecutor.execute {
            val settings = app.agentSettingsStore.load()
            mainHandler.post {
                rgProvider.check(
                    if (settings.provider == AgentProvider.OPENROUTER) R.id.rbProviderOpenRouter else R.id.rbProviderAnthropic
                )
                etNegotiationModel.setText(settings.negotiationModel.orEmpty())
                etVisionModel.setText(settings.visionModel.orEmpty())
                showModelHints(settings.provider)
                showAgentSettings(settings)
            }
        }
    }

    private fun showAgentSettings(settings: AgentSettings) {
        tvAgentSettingsStatus.text = "In use: ${settings.provider.displayName} — negotiation " +
            "${settings.resolvedNegotiationModel}, screenshot check ${settings.resolvedVisionModel}"
    }

    private fun onSaveAgentSettingsClicked() {
        val settings = AgentSettings(
            provider = selectedProvider(),
            negotiationModel = etNegotiationModel.text.toString().trim().ifEmpty { null },
            visionModel = etVisionModel.text.toString().trim().ifEmpty { null }
        )
        app.agentExecutor.execute {
            val saved = try {
                app.agentSettingsStore.save(settings)
                true
            } catch (e: Exception) {
                Log.e(TAG, "saving agent settings failed", e)
                false
            }
            mainHandler.post {
                Toast.makeText(this, if (saved) "Provider and models saved" else "Saving failed", Toast.LENGTH_SHORT).show()
                if (saved) showAgentSettings(settings)
            }
        }
    }

    private fun onRevokeClicked(batchId: String) {
        app.policyExecutor.execute {
            try {
                app.policyEngine.revoke(batchId)
                mainHandler.post { refreshActiveGrants() }
            } catch (e: Exception) {
                Log.e(TAG, "revoke failed", e)
            }
        }
    }

    private fun refreshActiveGrants(fromTicker: Boolean = false) {
        if (!isDeviceOwner()) return
        if (fromTicker && !tickRefreshInFlight.compareAndSet(false, true)) return

        app.policyExecutor.execute {
            val grants = try {
                app.policyEngine.activeGrantsSnapshot()
            } catch (e: Exception) {
                Log.e(TAG, "failed to read active grants", e)
                emptyList()
            }
            if (fromTicker) tickRefreshInFlight.set(false)
            mainHandler.post { renderGrants(grants) }
        }
    }

    private fun renderGrants(grants: List<Grant>) {
        llActiveGrants.removeAllViews()
        tvNoGrants.visibility = if (grants.isEmpty()) android.view.View.VISIBLE else android.view.View.GONE

        val now = Instant.now()
        for (grant in grants) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 8, 0, 8)
            }
            val remaining = Duration.between(now, grant.expiresAt).let { if (it.isNegative) Duration.ZERO else it }
            val label = TextView(this).apply {
                text = "${grant.packageName} — ${remaining.toMinutes()}m${remaining.toSecondsPart()}s left" +
                    " (${grant.reason})"
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val revokeButton = Button(this).apply {
                text = "Revoke"
                setOnClickListener { onRevokeClicked(grant.batchId) }
            }
            row.addView(label)
            row.addView(revokeButton)
            llActiveGrants.addView(row)
        }
    }
}
