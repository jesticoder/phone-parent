package com.phoneparent

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.phoneparent.agent.NegotiationResult
import com.phoneparent.policy.OperatingMode

/**
 * The real entry point from phase 3 on: registered as HOME/DEFAULT in the manifest and, once
 * Device Owner, made the persistent preferred HOME activity by
 * [PhoneParentApplication.registerAsHomeIfOwner] (`addPersistentPreferredActivity` can't be
 * swapped away from Settings the way a normal default-app choice can).
 *
 * Read-only view over [com.phoneparent.policy.PolicyEngine.accessiblePackages]: every package
 * currently allowed (stored never-blocked list plus live grants, which already includes the
 * pinned dialer) gets a tap-to-launch row, except this app's own package — see [LauncherTiles].
 * No badges, counts, or chrome. This activity itself decides nothing about policy; it only
 * renders what [com.phoneparent.policy.PolicyEngine] already decided, so a suspended app simply
 * never appears here rather than needing its own check.
 *
 * [LauncherPrefs] (read fresh on every [onResume]) controls two purely visual choices, both a
 * user setting via the gear -> [SettingsActivity]: layout mode — an icon grid (default) or a
 * plain text list, both over the exact same [LauncherTiles.tilePackages] set — and whether icons
 * render in grayscale (default OFF; on is opt-in). Neither setting changes which packages are
 * offered, only how they're drawn.
 *
 * Phase 4 adds the chat box above the grid: the only way to get a blocked app is to ask the
 * [com.phoneparent.agent.Negotiator] in plain language. Its reply is shown as plain text and the
 * grid is re-read afterwards, so a granted app simply appears (and disappears again on expiry,
 * on the next resume).
 *
 * Flexible mode's monitor adds two things. An appeal from [MonitorService]'s nudge arrives here
 * ([appealIntent]) with the drift context shown; while the drift is still held for it, the next
 * message goes to the agent behind the appeal header (added in code, never editable text), and
 * the negotiation that follows settles it ([com.phoneparent.monitor.DriftMonitor.resolveAppeal])
 * and the agent decides with its own tools. And in flexible mode with the accessibility service off, a small
 * "monitoring off" control leads to [MonitoringOnboardingActivity] — never a block.
 */
class LauncherActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "PhoneParentLauncher"
        private const val COLUMN_COUNT = 4
        private const val EXTRA_APPEAL_PACKAGE = "com.phoneparent.extra.APPEAL_PACKAGE"
        private const val EXTRA_APPEAL_CONTEXT = "com.phoneparent.extra.APPEAL_CONTEXT"
        private const val EXTRA_APPEAL_PROMPT = "com.phoneparent.extra.APPEAL_PROMPT"

        /** Opens HOME with an appeal against [packageName]'s drift nudge; [prompt] heads the user's next message. */
        fun appealIntent(context: Context, packageName: String, driftContext: String, prompt: String): Intent =
            Intent(context, LauncherActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(EXTRA_APPEAL_PACKAGE, packageName)
                .putExtra(EXTRA_APPEAL_CONTEXT, driftContext)
                .putExtra(EXTRA_APPEAL_PROMPT, prompt)
    }

    private lateinit var glApps: GridLayout
    private lateinit var tvAgentReply: TextView
    private lateinit var etAgentMessage: EditText
    private lateinit var btnAgentSend: Button
    private lateinit var tvSettingsGear: TextView
    private lateinit var tvEmergencyUnlockGear: TextView
    private lateinit var tvMonitoringOff: TextView

    /** The app whose drift the next message appeals, and the header that message is sent behind. */
    private var appealPackage: String? = null
    private var appealPrompt: String? = null
    private val app: PhoneParentApplication by lazy { application as PhoneParentApplication }
    private val launcherPrefs: LauncherPrefs by lazy { SharedPreferencesLauncherPrefs(applicationContext) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_launcher)
        glApps = findViewById(R.id.glApps)
        tvAgentReply = findViewById(R.id.tvAgentReply)
        etAgentMessage = findViewById(R.id.etAgentMessage)
        btnAgentSend = findViewById(R.id.btnAgentSend)
        tvSettingsGear = findViewById(R.id.tvSettingsGear)
        tvEmergencyUnlockGear = findViewById(R.id.tvEmergencyUnlockGear)
        btnAgentSend.setOnClickListener { onAskClicked() }
        tvSettingsGear.setOnClickListener { startActivity(Intent(this, SettingsActivity::class.java)) }
        tvEmergencyUnlockGear.setOnClickListener { startActivity(Intent(this, EmergencyUnlockActivity::class.java)) }
        tvMonitoringOff = findViewById(R.id.tvMonitoringOff)
        tvMonitoringOff.setOnClickListener { startActivity(Intent(this, MonitoringOnboardingActivity::class.java)) }
        appealPackage = savedInstanceState?.getString(EXTRA_APPEAL_PACKAGE)
        appealPrompt = savedInstanceState?.getString(EXTRA_APPEAL_PROMPT)
        handleAppeal(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(EXTRA_APPEAL_PACKAGE, appealPackage)
        outState.putString(EXTRA_APPEAL_PROMPT, appealPrompt)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleAppeal(intent)
    }

    private fun handleAppeal(intent: Intent) {
        val packageName = intent.getStringExtra(EXTRA_APPEAL_PACKAGE) ?: return
        intent.removeExtra(EXTRA_APPEAL_PACKAGE)
        appealPackage = packageName
        appealPrompt = intent.getStringExtra(EXTRA_APPEAL_PROMPT).orEmpty()
        tvAgentReply.text = intent.getStringExtra(EXTRA_APPEAL_CONTEXT).orEmpty()
        etAgentMessage.text.clear()
        etAgentMessage.requestFocus()
    }

    private fun onAskClicked() {
        val text = etAgentMessage.text.toString().trim()
        if (text.isEmpty()) return
        btnAgentSend.isEnabled = false
        tvAgentReply.text = getString(R.string.agent_thinking)
        val appealFor = appealPackage?.takeIf { app.driftMonitor.isHeldForAppeal(it, app.clock()) }
        val message = if (appealFor != null) appealPrompt.orEmpty() + text else text
        appealPackage = null
        appealPrompt = null
        app.agentExecutor.execute {
            val result = try {
                app.negotiator.negotiate(message)
            } catch (e: Exception) {
                Log.e(TAG, "negotiation crashed", e)
                NegotiationResult.Failed("Something went wrong; try again.")
            }
            // The agent has decided with its own tools (revoke, or leave the grant); if it couldn't
            // be reached, the held re-block goes ahead.
            if (appealFor != null) app.driftMonitor.resolveAppeal(appealFor, agentAnswered = result is NegotiationResult.Reply)
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                btnAgentSend.isEnabled = true
                tvAgentReply.text = when (result) {
                    is NegotiationResult.Reply -> result.text
                    is NegotiationResult.Failed -> result.message
                }
                if (result is NegotiationResult.Reply) etAgentMessage.text.clear()
                loadAccessibleApps()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        loadAccessibleApps()
        revealEmergencyCodeIfUnacknowledged()
    }

    /** Opens first-run onboarding ([OnboardingActivity]) while setup is incomplete. After setup:
     *  hardening setup isn't finished until the owner confirms seeing the emergency code, so an
     *  unconfirmed reveal (task swiped away, Home pressed) is shown again with the same code; a
     *  fresh one is issued only if the process died, since the plaintext lives in memory only.
     *  Then refreshes the monitoring state ([refreshMonitoringState]), which waits for the reveal
     *  to be out of the way before opening onboarding on its own. */
    private fun revealEmergencyCodeIfUnacknowledged() {
        app.policyExecutor.execute {
            // Before setup there is nothing to show here: first-run onboarding is the whole screen.
            // An unreadable store is not "not set up", so it never reopens onboarding.
            val needsOnboarding = try {
                !app.policyEngine.isSetUp()
            } catch (e: Exception) {
                Log.e(TAG, "failed to read the setup state", e)
                false
            }
            if (needsOnboarding) {
                runOnUiThread { if (!isDestroyed) startActivity(Intent(this, OnboardingActivity::class.java)) }
                return@execute
            }
            val code = try {
                app.reissueEmergencyCodeIfUnacknowledged()
            } catch (e: Exception) {
                Log.e(TAG, "failed to check the emergency code acknowledgement", e)
                null
            }
            if (code != null) runOnUiThread { startActivity(EmergencyCodeRevealActivity.intent(this, code)) }
            refreshMonitoringState(mayOnboard = code == null)
        }
    }

    /**
     * Flexible mode with the monitoring service off: show the unobtrusive "monitoring off" control,
     * and, when [mayOnboard], the onboarding screen once on its own. Commitment mode never monitors,
     * so shows neither. Runs on the policy executor.
     */
    private fun refreshMonitoringState(mayOnboard: Boolean) {
        val flexible = try {
            app.policyEngine.setupSnapshot()?.mode == OperatingMode.FLEXIBLE
        } catch (e: Exception) {
            Log.e(TAG, "failed to read the operating mode", e)
            false
        }
        val off = flexible && !AndroidMonitoringStatus(this).enabled()
        val onboardNow = off && mayOnboard && MonitoringOnboardingActivity.claimFirstShow(this)
        runOnUiThread {
            if (isDestroyed) return@runOnUiThread
            tvMonitoringOff.visibility = if (off) View.VISIBLE else View.GONE
            if (onboardNow) startActivity(Intent(this, MonitoringOnboardingActivity::class.java))
        }
    }

    private fun loadAccessibleApps() {
        app.policyExecutor.execute {
            val packages = try {
                app.policyEngine.accessiblePackages()
            } catch (e: Exception) {
                Log.e(TAG, "failed to read accessible packages", e)
                emptySet()
            }
            runOnUiThread { renderApps(packages) }
        }
    }

    private fun renderApps(packages: Set<String>) {
        glApps.removeAllViews()
        val pm = packageManager
        val layoutMode = launcherPrefs.layoutMode()
        val grayscaleEnabled = launcherPrefs.grayscale()
        glApps.columnCount = if (layoutMode == LauncherLayoutMode.LIST) 1 else COLUMN_COUNT
        styleAppContainer(layoutMode)

        LauncherTiles.tilePackages(packages, packageName)
            .mapNotNull { pkg -> pm.getLaunchIntentForPackage(pkg)?.let { pkg to it } }
            .mapNotNull { (pkg, intent) ->
                val label = try {
                    pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
                } catch (e: PackageManager.NameNotFoundException) {
                    pkg
                }
                if (layoutMode == LauncherLayoutMode.LIST) {
                    // Text-list mode never needs the icon — no icon lookup, no icon rendered.
                    return@mapNotNull Triple(label, null, intent)
                }
                val icon = try {
                    pm.getApplicationIcon(pkg)
                } catch (e: PackageManager.NameNotFoundException) {
                    null
                } ?: return@mapNotNull null
                Triple(label, icon, intent)
            }
            .sortedBy { it.first.lowercase() }
            .forEachIndexed { index, (label, icon, intent) ->
                if (layoutMode == LauncherLayoutMode.LIST && index > 0) glApps.addView(hairline())
                val row = if (layoutMode == LauncherLayoutMode.LIST) {
                    buildListRow(label, intent)
                } else {
                    buildAppTile(label, icon!!, intent, grayscaleEnabled)
                }
                glApps.addView(row)
            }
    }

    /** Text-list mode is one grouped card (hairlines come from [hairline]); the icon grid has none. */
    private fun styleAppContainer(layoutMode: LauncherLayoutMode) {
        if (layoutMode == LauncherLayoutMode.LIST) {
            val inset = resources.getDimensionPixelSize(R.dimen.pp_card_padding)
            glApps.background = ContextCompat.getDrawable(this, R.drawable.bg_card)
            glApps.setPadding(inset, 0, inset, 0)
        } else {
            glApps.background = null
            glApps.setPadding(0, 0, 0, 0)
        }
    }

    /** The separator between two text-list rows. */
    private fun hairline(): View = View(this).apply {
        setBackgroundColor(ContextCompat.getColor(context, R.color.pp_separator))
        layoutParams = GridLayout.LayoutParams().apply {
            width = ViewGroup.LayoutParams.MATCH_PARENT
            height = resources.getDimensionPixelSize(R.dimen.pp_hairline).coerceAtLeast(1)
            columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
        }
    }

    private fun buildAppTile(label: String, icon: Drawable, launchIntent: Intent, grayscaleEnabled: Boolean): View {
        val tile = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            val pad = resources.getDimensionPixelSize(R.dimen.pp_gap_small)
            setPadding(pad, pad * 2, pad, pad * 2)
            layoutParams = GridLayout.LayoutParams().apply {
                width = 0
                columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
            }
            isClickable = true
            isFocusable = true
            setOnClickListener { startActivity(launchIntent) }
        }

        val iconView = ImageView(this).apply {
            setImageDrawable(if (grayscaleEnabled) grayscale(icon) else icon)
            val size = resources.getDimensionPixelSize(R.dimen.pp_app_icon)
            layoutParams = LinearLayout.LayoutParams(size, size)
        }

        val labelView = TextView(this).apply {
            text = label
            setTextColor(ContextCompat.getColor(context, R.color.pp_text_primary))
            textSize = 12f
            gravity = Gravity.CENTER
            maxLines = 2
            setPadding(0, resources.getDimensionPixelSize(R.dimen.pp_gap_small), 0, 0)
        }

        tile.addView(iconView)
        tile.addView(labelView)
        return tile
    }

    /** Text-list mode: a plain, tap-to-launch app name, no icon. */
    private fun buildListRow(label: String, launchIntent: Intent): View =
        TextView(this).apply {
            text = label
            setTextColor(ContextCompat.getColor(context, R.color.pp_text_primary))
            textSize = 17f
            minHeight = resources.getDimensionPixelSize(R.dimen.pp_row_min_height)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, resources.getDimensionPixelSize(R.dimen.pp_gap), 0, resources.getDimensionPixelSize(R.dimen.pp_gap))
            layoutParams = GridLayout.LayoutParams().apply {
                width = ViewGroup.LayoutParams.MATCH_PARENT
                columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
            }
            isClickable = true
            isFocusable = true
            setOnClickListener { startActivity(launchIntent) }
        }

    /** Saturation-0 icon, applied only when the owner opts into [LauncherPrefs.grayscale]. */
    private fun grayscale(icon: Drawable): Drawable {
        val grayscaled = icon.mutate()
        val matrix = ColorMatrix().apply { setSaturation(0f) }
        grayscaled.colorFilter = ColorMatrixColorFilter(matrix)
        return grayscaled
    }
}
