package com.phoneparent

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.phoneparent.policy.Grant
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Debug screen: proves Device Owner is held (phase 1), and exercises the phase-2 PolicyEngine
 * by hand — grant a package for N minutes, watch its remaining time count down, revoke early,
 * or force a reconciliation pass. No launcher/HOME behaviour yet (phase 3).
 */
class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "PhoneParentDebug"

        // Clock app: present as a real launcher activity on the google_apis (non-Play)
        // x86_64 system image used for this phase's verification (this image has no
        // com.android.calculator2). Used only for the standalone phase-1 toggle button below;
        // the policy engine section resolves its whitelist dynamically instead.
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
    private lateinit var etWhitelistPackage: EditText
    private lateinit var btnWhitelistAdd: Button
    private lateinit var btnWhitelistRemove: Button
    private lateinit var tvConfiguredWhitelist: TextView
    private lateinit var tvNoGrants: TextView
    private lateinit var llActiveGrants: LinearLayout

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
        etWhitelistPackage = findViewById(R.id.etWhitelistPackage)
        btnWhitelistAdd = findViewById(R.id.btnWhitelistAdd)
        btnWhitelistRemove = findViewById(R.id.btnWhitelistRemove)
        tvConfiguredWhitelist = findViewById(R.id.tvConfiguredWhitelist)
        tvNoGrants = findViewById(R.id.tvNoGrants)
        llActiveGrants = findViewById(R.id.llActiveGrants)

        tvTargetPackage.text = "Target package: $TARGET_PACKAGE"
        btnToggleSuspend.setOnClickListener { onToggleSuspendClicked() }
        btnGrant.setOnClickListener { onGrantClicked() }
        btnReconcileNow.setOnClickListener { onReconcileClicked() }
        btnWhitelistAdd.setOnClickListener { onConfiguredWhitelistClicked(add = true) }
        btnWhitelistRemove.setOnClickListener { onConfiguredWhitelistClicked(add = false) }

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
        btnWhitelistAdd.isEnabled = isOwner
        btnWhitelistRemove.isEnabled = isOwner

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
        refreshConfiguredWhitelist()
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

    private fun onConfiguredWhitelistClicked(add: Boolean) {
        val pkg = etWhitelistPackage.text.toString().trim()
        if (pkg.isEmpty()) {
            Toast.makeText(this, "Enter a package name", Toast.LENGTH_SHORT).show()
            return
        }

        app.policyExecutor.execute {
            try {
                if (add) {
                    app.policyEngine.addConfiguredWhitelistPackage(pkg)
                } else {
                    app.policyEngine.removeConfiguredWhitelistPackage(pkg)
                }
                mainHandler.post {
                    Toast.makeText(
                        this,
                        if (add) "Whitelisted $pkg" else "Removed $pkg from whitelist",
                        Toast.LENGTH_SHORT
                    ).show()
                    refreshState()
                }
            } catch (e: Exception) {
                Log.e(TAG, "configured whitelist update failed", e)
                mainHandler.post {
                    Toast.makeText(this, "Whitelist update failed: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun refreshConfiguredWhitelist() {
        app.policyExecutor.execute {
            val entries = try {
                app.policyEngine.configuredWhitelistSnapshot()
            } catch (e: Exception) {
                Log.e(TAG, "failed to read configured whitelist", e)
                emptySet<String>()
            }
            mainHandler.post {
                tvConfiguredWhitelist.text = if (entries.isEmpty()) {
                    "No banking/2FA packages configured"
                } else {
                    entries.sorted().joinToString("\n")
                }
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
