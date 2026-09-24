package com.phoneparent

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity

/**
 * Shown right after first-run setup completes: the plaintext emergency unlock code, passed in
 * only via [EXTRA_CODE] and never persisted anywhere (see
 * [com.phoneparent.policy.EmergencyUnlockCode] and [PhoneParentApplication.issueEmergencyCode],
 * which already hashed and stored it before launching this screen). The owner must tick the
 * confirmation box before Continue is reachable; Continue records the acknowledgement, and only
 * then do the phase-6 restrictions apply. If this screen is left without confirming, a fresh code
 * is issued and this screen shown again ([PhoneParentApplication.reissueEmergencyCodeIfUnacknowledged]);
 * a code replaced that way can't be confirmed (see [onContinueClicked]).
 */
class EmergencyCodeRevealActivity : AppCompatActivity() {

    private lateinit var tvCode: TextView
    private lateinit var tvReplaced: TextView
    private lateinit var checkbox: CheckBox
    private lateinit var btnContinue: Button
    private val app: PhoneParentApplication by lazy { application as PhoneParentApplication }
    private var code: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_emergency_code_reveal)

        tvCode = findViewById(R.id.tvEmergencyCode)
        tvReplaced = findViewById(R.id.tvEmergencyCodeReplaced)
        checkbox = findViewById(R.id.cbEmergencyCodeConfirm)
        btnContinue = findViewById(R.id.btnEmergencyCodeContinue)

        checkbox.setOnCheckedChangeListener { _, isChecked -> btnContinue.isEnabled = isChecked }
        btnContinue.setOnClickListener { onContinueClicked() }
        show(intent.getStringExtra(EXTRA_CODE).orEmpty(), replaced = false)

        // No skipping past this screen without confirming — same reasoning as the disabled
        // Continue button.
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = Unit
        })
    }

    /** singleInstance: a re-issued code replaces the one on screen rather than opening a second. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        show(intent.getStringExtra(EXTRA_CODE).orEmpty(), replaced = false)
    }

    /** Only the currently stored code can be confirmed. If the shown one was replaced meanwhile,
     *  the owner is told to discard it and shown a freshly issued one instead of leaving. */
    private fun onContinueClicked() {
        val shown = code
        btnContinue.isEnabled = false
        app.policyExecutor.execute {
            val replacement = if (app.acknowledgeEmergencyCode(shown)) null else app.reissueEmergencyCodeIfUnacknowledged()
            runOnUiThread {
                if (replacement == null) finish() else show(replacement, replaced = true)
            }
        }
    }

    private fun show(newCode: String, replaced: Boolean) {
        code = newCode
        tvCode.text = newCode
        tvReplaced.visibility = if (replaced) View.VISIBLE else View.GONE
        checkbox.isChecked = false
        btnContinue.isEnabled = false
    }

    companion object {
        private const val EXTRA_CODE = "emergency_code"

        fun intent(context: Context, code: String): Intent =
            Intent(context, EmergencyCodeRevealActivity::class.java).putExtra(EXTRA_CODE, code)
    }
}
