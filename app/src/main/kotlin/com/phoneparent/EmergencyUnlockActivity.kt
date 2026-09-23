package com.phoneparent

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.phoneparent.policy.EmergencyUnlockGate
import com.phoneparent.policy.EmergencyUnlockResult
import java.time.Duration
import java.time.Instant

/**
 * The phase-6 escape hatch's entry point: reachable from [LauncherActivity] without the agent or
 * a network call, so it works even if the API key is missing or the phone is offline. Verifying
 * the code and applying its rate limit is entirely [EmergencyUnlockGate]'s job — this activity
 * only reads the stored record, calls it, persists whatever record it returns, and on success
 * calls [PhoneParentApplication.applyEmergencyUnlock] to clear the restrictions and unsuspend
 * every app. Not exported, no LAUNCHER/HOME filter: reachable only from inside this app, same as
 * [SettingsActivity] and [MainActivity].
 */
class EmergencyUnlockActivity : AppCompatActivity() {

    private lateinit var etUnlockCode: EditText
    private lateinit var tvUnlockError: TextView
    private lateinit var btnUnlockSubmit: Button
    private lateinit var btnUnlockCancel: Button

    private val mainHandler = Handler(Looper.getMainLooper())
    private val app: PhoneParentApplication by lazy { application as PhoneParentApplication }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_emergency_unlock)

        etUnlockCode = findViewById(R.id.etUnlockCode)
        tvUnlockError = findViewById(R.id.tvUnlockError)
        btnUnlockSubmit = findViewById(R.id.btnUnlockSubmit)
        btnUnlockCancel = findViewById(R.id.btnUnlockCancel)

        btnUnlockCancel.setOnClickListener { finish() }
        btnUnlockSubmit.setOnClickListener { onSubmitClicked() }
    }

    private fun onSubmitClicked() {
        val code = etUnlockCode.text.toString()
        btnUnlockSubmit.isEnabled = false
        app.policyExecutor.execute {
            val now = Instant.now()
            val record = app.emergencyUnlockStore.load()
            val (result, updated) = EmergencyUnlockGate.attempt(record, code, now)
            if (updated != null) app.emergencyUnlockStore.save(updated)
            if (result == EmergencyUnlockResult.Success) app.applyEmergencyUnlock()

            mainHandler.post { render(result) }
        }
    }

    private fun render(result: EmergencyUnlockResult) {
        btnUnlockSubmit.isEnabled = true
        when (result) {
            is EmergencyUnlockResult.Success -> {
                showMessage(getString(R.string.emergency_unlock_success))
                btnUnlockSubmit.isEnabled = false
                etUnlockCode.isEnabled = false
            }
            is EmergencyUnlockResult.WrongCode ->
                showMessage("Wrong code (${result.attemptsRemaining} attempts left before a lockout)")
            is EmergencyUnlockResult.LockedOut -> {
                val minutes = Duration.between(Instant.now(), result.until).toMinutes() + 1
                showMessage("Too many wrong attempts. Try again in about $minutes minute(s).")
            }
            EmergencyUnlockResult.NotConfigured -> showMessage(getString(R.string.emergency_unlock_not_configured))
            EmergencyUnlockResult.AlreadyUnlocked -> showMessage(getString(R.string.emergency_unlock_already_unlocked))
        }
    }

    private fun showMessage(message: String) {
        tvUnlockError.text = message
        tvUnlockError.visibility = View.VISIBLE
    }
}
