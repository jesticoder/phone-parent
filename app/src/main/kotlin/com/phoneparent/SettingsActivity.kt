package com.phoneparent

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.phoneparent.policy.PolicyStoreCorruptException
import com.phoneparent.webblock.SharedPreferencesWebBlockPrefs
import com.phoneparent.webblock.WebBlockPrefs

/**
 * Display and device-wide (not per-app) preferences: layout mode (icon grid vs. text list) and
 * grayscale, backed by [LauncherPrefs]; and the WebBlock DNS blocklist, backed by
 * [WebBlockPrefs] — see `com.phoneparent.webblock.WebBlockVpnService`. Reached from
 * [LauncherActivity] via the small gear control on the boring HOME.
 *
 * CRITICAL SAFETY INVARIANT: this screen must never grow a path to granting or unblocking apps,
 * or to [MainActivity]'s hand-grant/revoke UI. It touches no [com.phoneparent.policy.PolicyEngine]
 * grant/revoke seam at all — only [LauncherPrefs] and the WebBlock blocklist, neither of which has
 * any app-whitelisting meaning. Blocklist saves go through
 * [PhoneParentApplication.updateWebBlocklist], which refuses any removal after setup
 * (`com.phoneparent.webblock.WebBlockController`): adding a domain only makes browsing stricter,
 * so this screen has no path to *loosening* anything — and it carries no LAUNCHER/HOME intent filter and is not exported, so it is reachable only from
 * inside this app. Adding anything here that lets the supervised user reach a grant/revoke control
 * would turn this into exactly the tap-path `LauncherTiles` and `MainActivity`'s missing LAUNCHER
 * filter exist to prevent — see AGENTS.md.
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var rgLayoutMode: RadioGroup
    private lateinit var rbLayoutGrid: RadioButton
    private lateinit var rbLayoutList: RadioButton
    private lateinit var cbGrayscale: CheckBox
    private lateinit var etWebBlockDomains: EditText
    private lateinit var btnDone: Button

    private val prefs: LauncherPrefs by lazy { SharedPreferencesLauncherPrefs(applicationContext) }
    private val webBlockPrefs: WebBlockPrefs by lazy { SharedPreferencesWebBlockPrefs(applicationContext) }
    private val app: PhoneParentApplication by lazy { application as PhoneParentApplication }
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        rgLayoutMode = findViewById(R.id.rgLayoutMode)
        rbLayoutGrid = findViewById(R.id.rbLayoutGrid)
        rbLayoutList = findViewById(R.id.rbLayoutList)
        cbGrayscale = findViewById(R.id.cbGrayscale)
        etWebBlockDomains = findViewById(R.id.etWebBlockDomains)
        btnDone = findViewById(R.id.btnSettingsDone)

        when (prefs.layoutMode()) {
            LauncherLayoutMode.GRID -> rbLayoutGrid.isChecked = true
            LauncherLayoutMode.LIST -> rbLayoutList.isChecked = true
        }
        cbGrayscale.isChecked = prefs.grayscale()
        etWebBlockDomains.setText(webBlockPrefs.blockedDomains().sorted().joinToString("\n"))

        rgLayoutMode.setOnCheckedChangeListener { _, checkedId ->
            prefs.setLayoutMode(
                if (checkedId == R.id.rbLayoutList) LauncherLayoutMode.LIST else LauncherLayoutMode.GRID
            )
        }
        cbGrayscale.setOnCheckedChangeListener { _, isChecked -> prefs.setGrayscale(isChecked) }
        btnDone.setOnClickListener {
            val text = etWebBlockDomains.text.toString()
            btnDone.isEnabled = false
            app.policyExecutor.execute {
                val saved = try {
                    app.updateWebBlocklist(text)
                } catch (e: PolicyStoreCorruptException) {
                    false
                }
                mainHandler.post {
                    if (saved) {
                        finish()
                    } else {
                        btnDone.isEnabled = true
                        Toast.makeText(this, R.string.settings_webblock_removal_refused, Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }
}
