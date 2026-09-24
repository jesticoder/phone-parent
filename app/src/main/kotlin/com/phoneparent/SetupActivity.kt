package com.phoneparent

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.phoneparent.policy.AndroidDefaultsDeriver
import com.phoneparent.policy.EmergencyUnlockCode
import com.phoneparent.policy.EmergencyUnlockRecord
import com.phoneparent.policy.OperatingMode
import com.phoneparent.policy.PolicyStoreCorruptException
import com.phoneparent.policy.PrefillEntry
import com.phoneparent.policy.SetupBootstrap
import com.phoneparent.policy.SetupRefusedException
import java.time.Instant

/**
 * First-run setup: the one place the device's defaults are read ([AndroidDefaultsDeriver]).
 * They prefill the never-blocked list for the user to confirm or edit, the user picks an
 * [OperatingMode], and the result is stored via [com.phoneparent.policy.PolicyEngine.completeSetup].
 * After that the stored list is all that's enforced.
 */
class SetupActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "PhoneParentSetup"
    }

    private lateinit var tvSetupError: TextView
    private lateinit var llPrefill: LinearLayout
    private lateinit var etExtraPackages: EditText
    private lateinit var rgMode: RadioGroup
    private lateinit var etGoals: EditText
    private lateinit var btnConfirmSetup: Button

    private val mainHandler = Handler(Looper.getMainLooper())
    private val app: PhoneParentApplication by lazy { application as PhoneParentApplication }

    private var prefill: List<PrefillEntry> = emptyList()
    private val checkboxes = mutableMapOf<String, CheckBox>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_setup)

        tvSetupError = findViewById(R.id.tvSetupError)
        llPrefill = findViewById(R.id.llPrefill)
        etExtraPackages = findViewById(R.id.etExtraPackages)
        rgMode = findViewById(R.id.rgMode)
        etGoals = findViewById(R.id.etGoals)
        btnConfirmSetup = findViewById(R.id.btnConfirmSetup)

        rgMode.setOnCheckedChangeListener { _, checkedId ->
            etGoals.isEnabled = checkedId == R.id.rbFlexible
            btnConfirmSetup.isEnabled = prefill.isNotEmpty()
        }
        btnConfirmSetup.setOnClickListener { onConfirmClicked() }

        loadPrefill()
    }

    private fun loadPrefill() {
        app.policyExecutor.execute {
            val result = try {
                if (app.policyEngine.isSetUp()) {
                    mainHandler.post { finish() }
                    return@execute
                }
                Result.success(SetupBootstrap.prefill(AndroidDefaultsDeriver(this).derive()))
            } catch (e: SetupRefusedException) {
                Result.failure(e)
            } catch (e: PolicyStoreCorruptException) {
                Log.e(TAG, "setup store unreadable", e)
                Result.failure(e)
            }
            mainHandler.post {
                result.onSuccess(::renderPrefill).onFailure { showError(it.message) }
            }
        }
    }

    private fun renderPrefill(entries: List<PrefillEntry>) {
        prefill = entries
        llPrefill.removeAllViews()
        checkboxes.clear()
        for (entry in entries) {
            val checkBox = CheckBox(this).apply {
                text = "${entry.category.name.lowercase()}: ${entry.packageName}" +
                    if (entry.pinned) " (pinned)" else ""
                isChecked = true
                isEnabled = !entry.pinned
            }
            checkboxes[entry.packageName] = checkBox
            llPrefill.addView(checkBox)
        }
        btnConfirmSetup.isEnabled = rgMode.checkedRadioButtonId != View.NO_ID
    }

    private fun onConfirmClicked() {
        val mode = when (rgMode.checkedRadioButtonId) {
            R.id.rbCommitment -> OperatingMode.COMMITMENT
            R.id.rbFlexible -> OperatingMode.FLEXIBLE
            else -> return showError("Choose a mode")
        }
        val kept = checkboxes.filterValues { it.isChecked }.keys
        val extra = etExtraPackages.text.toString().split(',', '\n').toSet()
        val setup = try {
            SetupBootstrap.finalize(prefill, kept, extra, mode, etGoals.text.toString(), Instant.now())
        } catch (e: SetupRefusedException) {
            return showError(e.message)
        }

        btnConfirmSetup.isEnabled = false
        app.policyExecutor.execute {
            try {
                // Generated once, here, just before the never-blocked list itself is committed, so
                // setup can never be complete without a code (a retry after a failed
                // completeSetup just replaces it): only the salted hash is ever persisted
                // (EmergencyUnlockStore), and the plaintext is shown exactly once by
                // EmergencyCodeRevealActivity, passed only via this Intent extra.
                val code = EmergencyUnlockCode.generate()
                val salt = EmergencyUnlockCode.newSalt()
                app.emergencyUnlockStore.save(
                    EmergencyUnlockRecord(salt, EmergencyUnlockCode.hash(code, salt), Instant.now())
                )
                app.policyEngine.completeSetup(setup)
                app.performDeviceOwnerStartupTasks()
                mainHandler.post {
                    startActivity(
                        Intent(this, EmergencyCodeRevealActivity::class.java)
                            .putExtra(EmergencyCodeRevealActivity.EXTRA_CODE, code)
                    )
                    finish()
                }
            } catch (e: Exception) {
                Log.e(TAG, "completeSetup failed", e)
                mainHandler.post {
                    showError("Setup failed: ${e.message}")
                    btnConfirmSetup.isEnabled = true
                }
            }
        }
    }

    private fun showError(message: String?) {
        tvSetupError.text = message ?: "Setup failed"
        tvSetupError.visibility = View.VISIBLE
    }
}
