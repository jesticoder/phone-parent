package com.phoneparent

import android.os.Bundle
import android.widget.Button
import android.widget.CheckBox
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity

/**
 * Shown exactly once, immediately after first-run setup completes: the plaintext emergency
 * unlock code, passed in only via [EXTRA_CODE] and never persisted anywhere (see
 * [com.phoneparent.policy.EmergencyUnlockCode] and [SetupActivity], which already hashed and
 * stored it before launching this screen). The owner must tick the confirmation box before
 * [android.app.Activity.finish] is reachable, so the code can't be dismissed without being seen.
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
        btnContinue.setOnClickListener { finish() }

        // No skipping past this screen without confirming — same reasoning as the disabled
        // Continue button.
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = Unit
        })
    }

    companion object {
        const val EXTRA_CODE = "emergency_code"
    }
}
