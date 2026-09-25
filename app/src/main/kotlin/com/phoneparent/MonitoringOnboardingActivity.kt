package com.phoneparent

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import androidx.appcompat.app.AppCompatActivity

/**
 * Flexible mode's monitoring onboarding: why [MonitorService] needs the accessibility permission,
 * exactly what it does and doesn't capture, and a button into Settings > Accessibility. Device Owner
 * can't enable an accessibility service itself, so this is the one step the user takes, past
 * Android's own screen-reading warning — the copy has to earn that trust, and never overclaim.
 *
 * Opened once on its own by [LauncherActivity] in flexible mode while monitoring is off, and any
 * time after from the launcher's "monitoring off" control. "Not now" is always fine: without the
 * service, flexible mode works exactly as it did before monitoring existed. Not exported, no
 * LAUNCHER/HOME filter, and no path to any grant/revoke control.
 */
class MonitoringOnboardingActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_monitoring_onboarding)
        findViewById<Button>(R.id.btnMonitoringOpenSettings).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            finish()
        }
        findViewById<Button>(R.id.btnMonitoringNotNow).setOnClickListener { finish() }
    }

    companion object {
        private const val PREFS = "monitoring_onboarding"
        private const val KEY_SHOWN = "shown"

        /** True exactly once per install: whether this is the time to open the screen unasked. */
        fun claimFirstShow(context: Context): Boolean {
            val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (prefs.getBoolean(KEY_SHOWN, false)) return false
            prefs.edit().putBoolean(KEY_SHOWN, true).apply()
            return true
        }
    }
}
