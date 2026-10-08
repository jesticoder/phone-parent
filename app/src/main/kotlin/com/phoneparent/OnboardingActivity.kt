package com.phoneparent

import android.app.NotificationManager
import android.app.admin.DevicePolicyManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.phoneparent.agent.AgentProvider
import com.phoneparent.agent.AndroidUsageSource
import com.phoneparent.agent.AnthropicMessagesClientFactory
import com.phoneparent.agent.ApiKeyStore
import com.phoneparent.agent.PackageManagerLabeler
import com.phoneparent.onboarding.ApiKeyChecker
import com.phoneparent.onboarding.ChatLine
import com.phoneparent.onboarding.GoalsDocument
import com.phoneparent.onboarding.KeyCheckResult
import com.phoneparent.onboarding.OnboardingFlow
import com.phoneparent.onboarding.OnboardingSession
import com.phoneparent.onboarding.OnboardingStep
import com.phoneparent.policy.AndroidDefaultsDeriver
import com.phoneparent.policy.OperatingMode
import com.phoneparent.policy.SetupBootstrap
import com.phoneparent.policy.SetupRefusedException
import com.phoneparent.webblock.SharedPreferencesWebBlockPrefs
import java.time.Duration
import java.time.Instant

/**
 * First-run onboarding, replacing the old one-screen setup form: welcome (Device Owner check),
 * the AI provider and API key (checked live before it is saved), a goals chat with the
 * [com.phoneparent.onboarding.OnboardingAgent] that ends in a goals document the user edits and
 * confirms (or writes by hand, e.g. with no key), review of the never-blocked list and the mode,
 * the one-time Android permissions, and finish. The step rules live in the pure [OnboardingFlow];
 * this activity only shows the steps and collects choices into the application-held
 * [OnboardingSession].
 *
 * Setup is stored in exactly one place, as before: [OnboardingFlow.buildSetup] goes through
 * [SetupBootstrap.finalize] (never-brick rules, pinned entries) and `PolicyEngine.completeSetup`
 * stores it, which refuses a second call. Nothing here is enforced or persisted before that,
 * except the API key, the provider choice, and the WebBlock list, which the pre-setup rules
 * already allow changing freely. The AI's app and mode suggestions only label options the user
 * ticks or picks themselves.
 *
 * Runs once. HOME ([LauncherActivity]) opens it while setup is incomplete, and so does its app
 * drawer entry (a LAUNCHER alias, for a phone that isn't Device Owner yet). Once set up, the
 * alias is disabled ([PhoneParentApplication.disableOnboardingEntry]) and this activity finishes
 * on start, so there is no path back into it to loosen the list or rewrite the goals.
 */
class OnboardingActivity : AppCompatActivity() {

    private val app: PhoneParentApplication by lazy { application as PhoneParentApplication }
    private lateinit var devicePolicyManager: DevicePolicyManager
    private lateinit var session: OnboardingSession

    private lateinit var tvProgress: TextView
    private lateinit var tvTitle: TextView
    private lateinit var flStep: FrameLayout
    private lateinit var tvError: TextView
    private lateinit var btnBack: Button
    private lateinit var btnNext: Button

    /** Its own client factory, so checking a candidate key never closes the shared cached client. */
    private val keyChecker by lazy {
        ApiKeyChecker(AnthropicMessagesClientFactory(timeout = KEY_CHECK_TIMEOUT, maxRetries = 0))
    }

    private var ready = false
    /** Setup is being stored; nothing may navigate away under it. */
    private var completing = false
    private var prefillLoading = false
    private var prefillError: String? = null
    private var keyAvailable: Boolean? = null
    private var stepView: View? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_onboarding)
        devicePolicyManager = getSystemService(DevicePolicyManager::class.java)
        tvProgress = findViewById(R.id.tvOnboardingProgress)
        tvTitle = findViewById(R.id.tvOnboardingTitle)
        flStep = findViewById(R.id.flOnboardingStep)
        tvError = findViewById(R.id.tvOnboardingError)
        btnBack = findViewById(R.id.btnOnboardingBack)
        btnNext = findViewById(R.id.btnOnboardingNext)
        btnBack.setOnClickListener { goBack() }
        btnNext.setOnClickListener { goNext() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = goBack()
        })
        findViewById<View>(android.R.id.content).visibility = View.INVISIBLE
        refuseIfSetUp()
    }

    override fun onResume() {
        super.onResume()
        // Coming back from Android's settings or from adb: owner and permission states may have changed.
        if (ready && (session.step == OnboardingStep.WELCOME || session.step == OnboardingStep.PERMISSIONS)) {
            showStep(session.step)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (ready && session.onChanged === sessionListener) session.onChanged = null
    }

    private val sessionListener: () -> Unit = {
        if (!isDestroyed && session.step == OnboardingStep.GOALS) showStep(OnboardingStep.GOALS)
    }

    /** Onboarding runs once: after setup it only re-reveals an unconfirmed emergency code and leaves. */
    private fun refuseIfSetUp() {
        app.policyExecutor.execute {
            val setUp = try {
                app.policyEngine.isSetUp()
            } catch (e: Exception) {
                // An unreadable store must never reopen setup.
                Log.e(TAG, "setup store unreadable", e)
                true
            }
            val code = if (setUp) {
                try {
                    app.reissueEmergencyCodeIfUnacknowledged()
                } catch (e: Exception) {
                    Log.e(TAG, "failed to check the emergency code", e)
                    null
                }
            } else {
                null
            }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                if (setUp) {
                    app.endOnboarding()
                    code?.let { startActivity(EmergencyCodeRevealActivity.intent(this, it)) }
                    finish()
                    return@runOnUiThread
                }
                session = app.onboardingSession()
                session.onChanged = sessionListener
                ready = true
                findViewById<View>(android.R.id.content).visibility = View.VISIBLE
                showStep(session.step)
            }
        }
    }

    private fun goBack() {
        if (!ready || completing) return
        val previous = OnboardingFlow.previous(session.step)
        if (previous == null) finish() else showStep(previous)
    }

    private fun goNext() {
        if (!ready) return
        val blocker = OnboardingFlow.blocker(session.step, session.state)
        if (blocker != null) return showError(blocker)
        OnboardingFlow.next(session.step)?.let(::showStep)
    }

    private fun showStep(step: OnboardingStep) {
        session.step = step
        val steps = OnboardingStep.entries
        tvProgress.text = getString(R.string.onboarding_progress, step.ordinal + 1, steps.size)
        tvTitle.setText(TITLES.getValue(step))
        tvError.visibility = View.GONE
        btnBack.visibility = if (step == OnboardingStep.WELCOME) View.INVISIBLE else View.VISIBLE
        btnNext.visibility = if (step == OnboardingStep.FINISH) View.GONE else View.VISIBLE
        flStep.removeAllViews()
        val view = layoutInflater.inflate(LAYOUTS.getValue(step), flStep, false)
        flStep.addView(view)
        stepView = view
        when (step) {
            OnboardingStep.WELCOME -> bindWelcome(view)
            OnboardingStep.AI_KEY -> bindAiKey(view)
            OnboardingStep.GOALS -> bindGoals(view)
            OnboardingStep.REVIEW -> bindReview(view)
            OnboardingStep.PERMISSIONS -> bindPermissions(view)
            OnboardingStep.FINISH -> bindFinish(view)
        }
    }

    private fun showError(message: String?) {
        tvError.text = message ?: getString(R.string.onboarding_finish_failed, "unknown error")
        tvError.visibility = View.VISIBLE
    }

    // --- Welcome -----------------------------------------------------------------------------

    private fun bindWelcome(view: View) {
        val owner = devicePolicyManager.isDeviceOwnerApp(packageName)
        val becameOwner = owner && !session.state.isDeviceOwner
        session.state = session.state.copy(isDeviceOwner = owner)
        // Provisioned while this process was running: pin HOME and the rest now, not at next start.
        if (becameOwner) app.policyExecutor.execute { app.performDeviceOwnerStartupTasks() }
        if (owner) loadPrefill()

        view.findViewById<TextView>(R.id.tvOwnerStatus)
            .setText(if (owner) R.string.onboarding_owner_yes else R.string.onboarding_owner_no)
        view.findViewById<View>(R.id.llProvisioning).visibility = if (owner) View.GONE else View.VISIBLE
        view.findViewById<Button>(R.id.btnCheckOwner).setOnClickListener { showStep(OnboardingStep.WELCOME) }
    }

    // --- Provider and API key ------------------------------------------------------------------

    private fun keyStore(provider: AgentProvider): ApiKeyStore =
        if (provider == AgentProvider.OPENROUTER) app.openRouterKeyStore else app.apiKeyStore

    private fun bindAiKey(view: View) {
        val rgProvider = view.findViewById<RadioGroup>(R.id.rgProvider)
        val etKey = view.findViewById<EditText>(R.id.etApiKey)
        val tvStatus = view.findViewById<TextView>(R.id.tvKeyStatus)
        val btnCheck = view.findViewById<Button>(R.id.btnCheckKey)
        val btnSaveAnyway = view.findViewById<Button>(R.id.btnSaveKeyAnyway)

        fun selected(): AgentProvider =
            if (rgProvider.checkedRadioButtonId == R.id.rbProviderOpenRouter) AgentProvider.OPENROUTER else AgentProvider.ANTHROPIC

        fun refreshStatus(provider: AgentProvider) {
            app.agentExecutor.execute {
                val hasKey = keyStore(provider).get() != null
                runOnUiThread {
                    if (stepView !== view) return@runOnUiThread
                    keyAvailable = null
                    tvStatus.text = if (hasKey) getString(R.string.onboarding_key_already_set, provider.displayName)
                    else getString(R.string.onboarding_key_none)
                }
            }
        }

        fun save(provider: AgentProvider, key: String, checked: Boolean) {
            app.agentExecutor.execute {
                val saved = try {
                    keyStore(provider).set(key)
                    true
                } catch (e: Exception) {
                    Log.e(TAG, "saving ${provider.keyLabel} failed", e)
                    false
                }
                runOnUiThread {
                    if (stepView !== view) return@runOnUiThread
                    keyAvailable = null
                    btnCheck.isEnabled = true
                    btnSaveAnyway.visibility = View.GONE
                    if (saved) etKey.text.clear()
                    tvStatus.text = when {
                        !saved -> getString(R.string.onboarding_key_save_failed)
                        checked -> getString(R.string.onboarding_key_saved, provider.displayName)
                        else -> getString(R.string.onboarding_key_saved_unchecked, provider.displayName)
                    }
                }
            }
        }

        app.agentExecutor.execute {
            val provider = app.agentSettingsStore.load().provider
            runOnUiThread {
                if (stepView !== view) return@runOnUiThread
                rgProvider.check(if (provider == AgentProvider.OPENROUTER) R.id.rbProviderOpenRouter else R.id.rbProviderAnthropic)
                refreshStatus(provider)
                // Listen only after the stored choice is shown, so showing it doesn't re-save it.
                rgProvider.setOnCheckedChangeListener { _, _ ->
                    val chosen = selected()
                    btnSaveAnyway.visibility = View.GONE
                    app.agentExecutor.execute { app.agentSettingsStore.save(app.agentSettingsStore.load().copy(provider = chosen)) }
                    refreshStatus(chosen)
                }
            }
        }

        btnCheck.setOnClickListener {
            val provider = selected()
            val key = etKey.text.toString().trim()
            if (key.isEmpty()) return@setOnClickListener showError(getString(R.string.onboarding_key_empty))
            tvError.visibility = View.GONE
            btnCheck.isEnabled = false
            btnSaveAnyway.visibility = View.GONE
            tvStatus.setText(R.string.onboarding_key_checking)
            app.agentExecutor.execute {
                val model = app.agentSettingsStore.load().copy(provider = provider).resolvedNegotiationModel
                val result = keyChecker.check(provider, key, model)
                runOnUiThread {
                    if (stepView !== view) return@runOnUiThread
                    when (result) {
                        KeyCheckResult.Valid -> save(provider, key, checked = true)
                        is KeyCheckResult.Invalid -> {
                            btnCheck.isEnabled = true
                            tvStatus.text = result.message
                        }
                        is KeyCheckResult.Unchecked -> {
                            btnCheck.isEnabled = true
                            tvStatus.text = result.message
                            btnSaveAnyway.visibility = View.VISIBLE
                        }
                    }
                }
            }
        }
        btnSaveAnyway.setOnClickListener {
            val key = etKey.text.toString().trim()
            if (key.isNotEmpty()) save(selected(), key, checked = false)
        }
    }

    // --- Goals ---------------------------------------------------------------------------------

    private fun bindGoals(view: View) {
        val llChatPanel = view.findViewById<View>(R.id.llChatPanel)
        val llDraftPanel = view.findViewById<View>(R.id.llDraftPanel)
        val svChat = view.findViewById<ScrollView>(R.id.svChat)
        val llChat = view.findViewById<LinearLayout>(R.id.llChat)
        val etChat = view.findViewById<EditText>(R.id.etChat)
        val btnSend = view.findViewById<Button>(R.id.btnChatSend)
        val btnShowDraft = view.findViewById<Button>(R.id.btnShowDraft)
        val btnWriteMyself = view.findViewById<Button>(R.id.btnWriteMyself)
        val tvDraftIntro = view.findViewById<TextView>(R.id.tvDraftIntro)
        val etDraft = view.findViewById<EditText>(R.id.etGoalsDraft)
        val tvConfirmed = view.findViewById<TextView>(R.id.tvGoalsConfirmed)
        val btnBackToChat = view.findViewById<Button>(R.id.btnBackToChat)
        val btnConfirm = view.findViewById<Button>(R.id.btnConfirmGoals)
        val btnSkip = view.findViewById<Button>(R.id.btnSkipGoals)

        val hasKey = keyAvailable
        if (hasKey == null) {
            // Whether a key is set decides between the chat and writing by hand; read it off the main thread.
            llChatPanel.visibility = View.GONE
            app.agentExecutor.execute {
                val available = session.agent.available()
                runOnUiThread {
                    keyAvailable = available
                    if (stepView === view) showStep(OnboardingStep.GOALS)
                }
            }
            return
        }
        if (!hasKey && session.draftText == null) {
            session.writingManually = true
            session.draftText = GoalsDocument.TEMPLATE
        }
        if (!hasKey) session.showingDraft = true

        llChatPanel.visibility = if (session.showingDraft) View.GONE else View.VISIBLE
        llDraftPanel.visibility = if (session.showingDraft) View.VISIBLE else View.GONE

        // Chat panel.
        llChat.removeAllViews()
        session.chat.forEach { llChat.addView(chatBubble(it)) }
        if (session.awaitingReply) llChat.addView(chatBubble(ChatLine(false, getString(R.string.onboarding_chat_thinking))))
        svChat.post { svChat.fullScroll(View.FOCUS_DOWN) }
        btnSend.isEnabled = !session.awaitingReply
        btnShowDraft.visibility = if (session.draftText != null) View.VISIBLE else View.GONE
        btnSend.setOnClickListener {
            val text = etChat.text.toString().trim()
            if (text.isEmpty() || session.awaitingReply) return@setOnClickListener
            etChat.text.clear()
            session.chat += ChatLine(fromUser = true, text = text)
            session.awaitingReply = true
            val currentDraft = session.draftText?.takeUnless { session.writingManually && it == GoalsDocument.TEMPLATE }
            val active = session
            app.agentExecutor.execute {
                val reply = active.agent.send(text, currentDraft)
                runOnUiThread { active.applyReply(reply) }
            }
            showStep(OnboardingStep.GOALS)
        }
        btnShowDraft.setOnClickListener {
            session.showingDraft = true
            showStep(OnboardingStep.GOALS)
        }
        btnWriteMyself.setOnClickListener {
            session.writingManually = true
            if (session.draftText == null) session.draftText = GoalsDocument.TEMPLATE
            session.showingDraft = true
            showStep(OnboardingStep.GOALS)
        }

        // Draft panel.
        tvDraftIntro.setText(
            when {
                !hasKey -> R.string.onboarding_draft_intro_no_key
                session.writingManually && session.state.suggestions.isEmpty() && session.chat.size <= 1 ->
                    R.string.onboarding_draft_intro_manual
                else -> R.string.onboarding_draft_intro_ai
            }
        )
        etDraft.setText(session.draftText.orEmpty())
        tvConfirmed.visibility = if (session.state.confirmedGoals != null) View.VISIBLE else View.GONE
        etDraft.addTextChangedListener(afterChanged { text ->
            session.draftText = text
            val confirmed = session.state.confirmedGoals
            if (confirmed != null && text.trim() != confirmed) {
                session.state = session.state.copy(confirmedGoals = null)
                tvConfirmed.visibility = View.GONE
            }
        })
        btnBackToChat.visibility = if (hasKey) View.VISIBLE else View.GONE
        btnBackToChat.setOnClickListener {
            session.showingDraft = false
            showStep(OnboardingStep.GOALS)
        }
        btnConfirm.setOnClickListener {
            val text = etDraft.text.toString()
            if (!OnboardingFlow.goalsConfirmable(text)) return@setOnClickListener showError(getString(R.string.onboarding_goals_not_confirmable))
            session.state = session.state.copy(confirmedGoals = text.trim(), skippedGoals = false)
            tvConfirmed.visibility = View.VISIBLE
            tvError.visibility = View.GONE
        }
        btnSkip.setOnClickListener {
            session.state = session.state.copy(
                confirmedGoals = null,
                skippedGoals = true,
                mode = session.state.mode.takeUnless { it == OperatingMode.FLEXIBLE }
            )
            showStep(OnboardingStep.REVIEW)
        }
    }

    private fun chatBubble(line: ChatLine): View = TextView(this).apply {
        text = line.text
        setTextColor(ContextCompat.getColor(context, if (line.fromUser) R.color.pp_on_surface_user else R.color.pp_text_primary))
        textSize = 16f
        val padding = resources.getDimensionPixelSize(R.dimen.pp_bubble_padding)
        setPadding(padding + padding / 2, padding, padding + padding / 2, padding)
        setBackgroundResource(if (line.fromUser) R.drawable.bg_bubble_user else R.drawable.bg_bubble_agent)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            val gap = resources.getDimensionPixelSize(R.dimen.pp_gap_small)
            val indent = resources.getDimensionPixelSize(R.dimen.pp_screen_padding) * 2
            setMargins(if (line.fromUser) indent else 0, gap, if (line.fromUser) 0 else indent, gap)
            gravity = if (line.fromUser) Gravity.END else Gravity.START
        }
    }

    // --- Review: never-blocked list and mode ---------------------------------------------------

    private fun loadPrefill() {
        if (prefillLoading || session.state.prefill.isNotEmpty()) return
        prefillLoading = true
        prefillError = null
        val active = session
        app.policyExecutor.execute {
            val result = try {
                Result.success(SetupBootstrap.prefill(AndroidDefaultsDeriver(this).derive()))
            } catch (e: SetupRefusedException) {
                Result.failure(e)
            }
            runOnUiThread {
                prefillLoading = false
                result.onSuccess { entries ->
                    active.state = active.state.copy(
                        prefill = entries,
                        keptPrefill = entries.filterNot { it.pinned }.map { it.packageName }.toSet()
                    )
                }.onFailure { prefillError = it.message }
                if (!isDestroyed && active.step == OnboardingStep.REVIEW) showStep(OnboardingStep.REVIEW)
            }
        }
    }

    private fun bindReview(view: View) {
        val state = session.state
        if (state.prefill.isEmpty()) {
            prefillError?.let(::showError) ?: loadPrefill()
        }
        val labeler = PackageManagerLabeler(packageManager)

        val llNeverBlocked = view.findViewById<LinearLayout>(R.id.llNeverBlocked)
        for (entry in state.prefill) {
            val label = "${entry.category.name.lowercase().replaceFirstChar(Char::uppercase)}: ${labeler.label(entry.packageName)}"
            llNeverBlocked.addView(checkBox(
                text = if (entry.pinned) getString(R.string.onboarding_review_pinned, label) else label,
                checked = entry.pinned || entry.packageName in state.keptPrefill,
                enabled = !entry.pinned
            ) { checked ->
                val kept = session.state.keptPrefill
                session.state = session.state.copy(keptPrefill = if (checked) kept + entry.packageName else kept - entry.packageName)
            })
        }

        val llSuggestions = view.findViewById<LinearLayout>(R.id.llSuggestions)
        view.findViewById<View>(R.id.llSuggestionsSection).visibility =
            if (state.suggestions.isEmpty() && state.unmatchedSuggestions.isEmpty()) View.GONE else View.VISIBLE
        for (suggestion in state.suggestions) {
            llSuggestions.addView(checkBox(
                text = "${labeler.label(suggestion.packageName)}: ${suggestion.reason}",
                checked = suggestion.packageName in state.acceptedSuggestions,
                enabled = true
            ) { checked ->
                val accepted = session.state.acceptedSuggestions
                session.state = session.state.copy(
                    acceptedSuggestions = if (checked) accepted + suggestion.packageName else accepted - suggestion.packageName
                )
            })
        }

        for (name in state.unmatchedSuggestions) {
            llSuggestions.addView(TextView(this).apply {
                text = getString(R.string.onboarding_review_suggestion_unmatched, name)
                setTextColor(ContextCompat.getColor(context, R.color.pp_text_secondary))
                textSize = 15f
                minHeight = resources.getDimensionPixelSize(R.dimen.pp_row_min_height)
                gravity = Gravity.CENTER_VERTICAL
            })
        }

        val etExtra = view.findViewById<EditText>(R.id.etExtraPackages)
        etExtra.setText(state.extraPackages.joinToString(", "))
        etExtra.addTextChangedListener(afterChanged { text ->
            session.state = session.state.copy(
                extraPackages = text.split(',', '\n').map(String::trim).filter(String::isNotEmpty).toSet()
            )
        })

        val rgMode = view.findViewById<RadioGroup>(R.id.rgMode)
        val rbFlexible = view.findViewById<RadioButton>(R.id.rbFlexible)
        val tvModeNote = view.findViewById<TextView>(R.id.tvModeNote)
        rbFlexible.isEnabled = state.confirmedGoals != null
        when (state.mode) {
            OperatingMode.COMMITMENT -> rgMode.check(R.id.rbCommitment)
            OperatingMode.FLEXIBLE -> rgMode.check(R.id.rbFlexible)
            null -> Unit
        }
        fun showModeNote() {
            val note = when {
                session.state.confirmedGoals == null -> getString(R.string.onboarding_mode_needs_goals)
                session.state.mode == OperatingMode.COMMITMENT -> getString(R.string.onboarding_mode_goals_unused)
                else -> null
            }
            tvModeNote.text = note
            tvModeNote.visibility = if (note == null) View.GONE else View.VISIBLE
        }
        showModeNote()
        rgMode.setOnCheckedChangeListener { _, checkedId ->
            session.state = session.state.copy(
                mode = if (checkedId == R.id.rbFlexible) OperatingMode.FLEXIBLE else OperatingMode.COMMITMENT
            )
            showModeNote()
        }

        val tvSuggestion = view.findViewById<TextView>(R.id.tvModeSuggestion)
        val suggested = state.suggestedMode
        if (suggested != null) {
            tvSuggestion.text = getString(
                R.string.onboarding_mode_suggested,
                suggested.name.lowercase(),
                state.modeReason ?: "-"
            )
            tvSuggestion.visibility = View.VISIBLE
        }
    }

    private fun checkBox(text: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) =
        CheckBox(this).apply {
            this.text = text
            setTextColor(ContextCompat.getColor(context, R.color.pp_text_primary))
            textSize = 17f
            minHeight = resources.getDimensionPixelSize(R.dimen.pp_row_min_height)
            isChecked = checked
            isEnabled = enabled
            setOnCheckedChangeListener { _, isChecked -> onChange(isChecked) }
        }

    // --- Permissions -----------------------------------------------------------------------------

    private class PermissionRow(
        @StringRes val title: Int,
        @StringRes val body: Int,
        val granted: Boolean,
        @StringRes val action: Int,
        val open: () -> Unit
    )

    private fun permissionRows(): List<PermissionRow> {
        val notificationManager = getSystemService(NotificationManager::class.java)
        val rows = mutableListOf(
            PermissionRow(
                R.string.onboarding_permission_usage_title,
                R.string.onboarding_permission_usage_body,
                AndroidUsageSource(this).hasUsageAccess(),
                R.string.onboarding_permission_open
            ) { openSettings(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) },
            PermissionRow(
                R.string.onboarding_permission_listener_title,
                R.string.onboarding_permission_listener_body,
                AndroidNotificationGateStatus(this).available(),
                R.string.onboarding_permission_open
            ) {
                openSettings(
                    Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS).putExtra(
                        Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME,
                        ComponentName(this, ContactGateService::class.java).flattenToString()
                    ),
                    fallback = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                )
            },
            PermissionRow(
                R.string.onboarding_permission_dnd_title,
                R.string.onboarding_permission_dnd_body,
                notificationManager?.isNotificationPolicyAccessGranted == true,
                R.string.onboarding_permission_open
            ) { openSettings(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)) }
        )
        // Monitoring exists only in flexible mode; its own screen carries the full, exact account
        // of what it does, so this row leads there rather than repeating it.
        if (session.state.mode == OperatingMode.FLEXIBLE) {
            MonitoringOnboardingActivity.claimFirstShow(this)
            rows += PermissionRow(
                R.string.onboarding_permission_monitor_title,
                R.string.onboarding_permission_monitor_body,
                AndroidMonitoringStatus(this).enabled(),
                R.string.onboarding_permission_learn
            ) { startActivity(Intent(this, MonitoringOnboardingActivity::class.java)) }
        }
        return rows
    }

    private fun openSettings(intent: Intent, fallback: Intent = Intent(Settings.ACTION_SETTINGS)) {
        try {
            startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            Log.w(TAG, "no settings screen for ${intent.action}", e)
            startActivity(fallback)
        }
    }

    private fun bindPermissions(view: View) {
        val llPermissions = view.findViewById<LinearLayout>(R.id.llPermissions)
        for (row in permissionRows()) {
            val rowView = layoutInflater.inflate(R.layout.onboarding_permission_row, llPermissions, false)
            rowView.findViewById<TextView>(R.id.tvPermissionTitle).setText(row.title)
            rowView.findViewById<TextView>(R.id.tvPermissionBody).setText(row.body)
            rowView.findViewById<TextView>(R.id.tvPermissionStatus).apply {
                setText(if (row.granted) R.string.onboarding_permission_on else R.string.onboarding_permission_off)
                setTextColor(ContextCompat.getColor(context, if (row.granted) R.color.pp_success else R.color.pp_text_secondary))
            }
            rowView.findViewById<Button>(R.id.btnPermissionOpen).apply {
                setText(row.action)
                setOnClickListener { row.open() }
            }
            llPermissions.addView(rowView)
        }

        val etDomains = view.findViewById<EditText>(R.id.etWebBlockDomains)
        val tvStatus = view.findViewById<TextView>(R.id.tvWebBlockStatus)
        val btnSave = view.findViewById<Button>(R.id.btnWebBlockSave)
        val domains = SharedPreferencesWebBlockPrefs(this).blockedDomains()
        etDomains.setText(domains.sorted().joinToString("\n"))
        showWebBlockStatus(tvStatus, domains.size)
        btnSave.setOnClickListener {
            val text = etDomains.text.toString()
            btnSave.isEnabled = false
            app.policyExecutor.execute {
                val saved = try {
                    app.updateWebBlocklist(text)
                } catch (e: Exception) {
                    Log.e(TAG, "saving the WebBlock list failed", e)
                    false
                }
                val count = SharedPreferencesWebBlockPrefs(this).blockedDomains().size
                runOnUiThread {
                    if (stepView !== view) return@runOnUiThread
                    btnSave.isEnabled = true
                    if (saved) showWebBlockStatus(tvStatus, count) else tvStatus.setText(R.string.onboarding_webblock_failed)
                }
            }
        }
    }

    private fun showWebBlockStatus(view: TextView, count: Int) {
        view.text = if (count == 0) getString(R.string.onboarding_webblock_none) else getString(R.string.onboarding_webblock_status, count)
    }

    // --- Finish --------------------------------------------------------------------------------

    private fun bindFinish(view: View) {
        val state = session.state
        view.findViewById<TextView>(R.id.tvFinishSummary).text = buildString {
            append("Mode: ${state.mode?.name?.lowercase() ?: "not chosen"}\n")
            val apps = state.prefill.count { it.pinned || it.packageName in state.keptPrefill } +
                (state.acceptedSuggestions intersect state.suggestions.map { it.packageName }.toSet()).size +
                state.extraPackages.size
            append("Always-open apps: $apps\n")
            append(
                when {
                    state.mode == OperatingMode.FLEXIBLE && state.confirmedGoals != null -> "Goals: confirmed"
                    else -> "Goals: not used (commitment mode)"
                }
            )
        }
        val btnFinish = view.findViewById<Button>(R.id.btnFinishSetup)
        btnFinish.setOnClickListener {
            // Every step's rule again, in case the user came back here after changing an earlier one.
            OnboardingStep.entries.firstNotNullOfOrNull { OnboardingFlow.blocker(it, session.state) }
                ?.let { return@setOnClickListener showError(it) }
            val setup = try {
                OnboardingFlow.buildSetup(session.state, Instant.now())
            } catch (e: SetupRefusedException) {
                return@setOnClickListener showError(e.message)
            }
            btnFinish.isEnabled = false
            btnBack.isEnabled = false
            completing = true
            app.policyExecutor.execute {
                try {
                    // Issued just before the setup itself is stored, so setup can never be complete
                    // without a code (a retry after a failed completeSetup just replaces it).
                    // Restrictions apply only once EmergencyCodeRevealActivity's confirmation is done.
                    val code = app.issueEmergencyCode()
                    app.policyEngine.completeSetup(setup)
                    app.disableOnboardingEntry()
                    runOnUiThread {
                        app.endOnboarding()
                        startActivity(EmergencyCodeRevealActivity.intent(this, code))
                        finish()
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "completeSetup failed", e)
                    runOnUiThread {
                        if (isDestroyed) return@runOnUiThread
                        completing = false
                        showError(getString(R.string.onboarding_finish_failed, e.message ?: e.javaClass.simpleName))
                        btnFinish.isEnabled = true
                        btnBack.isEnabled = true
                    }
                }
            }
        }
    }

    private fun afterChanged(onChange: (String) -> Unit) = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        override fun afterTextChanged(s: Editable?) = onChange(s?.toString().orEmpty())
    }

    private companion object {
        const val TAG = "PhoneParentOnboarding"
        val KEY_CHECK_TIMEOUT: Duration = Duration.ofSeconds(30)

        val TITLES: Map<OnboardingStep, Int> = mapOf(
            OnboardingStep.WELCOME to R.string.onboarding_title_welcome,
            OnboardingStep.AI_KEY to R.string.onboarding_title_ai_key,
            OnboardingStep.GOALS to R.string.onboarding_title_goals,
            OnboardingStep.REVIEW to R.string.onboarding_title_review,
            OnboardingStep.PERMISSIONS to R.string.onboarding_title_permissions,
            OnboardingStep.FINISH to R.string.onboarding_title_finish
        )

        val LAYOUTS: Map<OnboardingStep, Int> = mapOf(
            OnboardingStep.WELCOME to R.layout.onboarding_step_welcome,
            OnboardingStep.AI_KEY to R.layout.onboarding_step_ai_key,
            OnboardingStep.GOALS to R.layout.onboarding_step_goals,
            OnboardingStep.REVIEW to R.layout.onboarding_step_review,
            OnboardingStep.PERMISSIONS to R.layout.onboarding_step_permissions,
            OnboardingStep.FINISH to R.layout.onboarding_step_finish
        )
    }
}
