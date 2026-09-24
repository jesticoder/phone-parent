package com.phoneparent

import android.content.Context
import android.content.Intent
import android.os.Bundle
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
 * is issued and this screen shown again ([PhoneParentApplication.reissueEmergencyCodeIfUnacknowledged]).
 */
class EmergencyCodeRevealActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_emergency_code_reveal)

        val code = intent.getStringExtra(EXTRA_CODE).orEmpty()
        val tvCode = findViewById<TextView>(R.id.tvEmergencyCode)
        val checkbox = findViewById<CheckBox>(R.id.cbEmergencyCodeConfirm)
        val btnContinue = findViewById<Button>(R.id.btnEmergencyCodeContinue)

        tvCode.text = code
        checkbox.setOnCheckedChangeListener { _, isChecked -> btnContinue.isEnabled = isChecked }
        btnContinue.setOnClickListener {
            val app = application as PhoneParentApplication
            app.policyExecutor.execute { app.acknowledgeEmergencyCode(code) }
            finish()
        }

        // No skipping past this screen without confirming — same reasoning as the disabled
        // Continue button.
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = Unit
        })
    }

    companion object {
        private const val EXTRA_CODE = "emergency_code"

        fun intent(context: Context, code: String): Intent =
            Intent(context, EmergencyCodeRevealActivity::class.java).putExtra(EXTRA_CODE, code)
    }
}
