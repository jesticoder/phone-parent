package com.phoneparent

import android.os.Bundle
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.RadioButton
import android.widget.RadioGroup
import androidx.appcompat.app.AppCompatActivity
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
 * seam at all — only [LauncherPrefs] and [WebBlockPrefs], plain SharedPreferences wrappers with
 * no app-whitelisting meaning (WebBlock's blocklist makes browsing *stricter*, the same direction
 * `ListEditGate` allows for the never-blocked list; it has no path to *loosening* anything) — and
 * it carries no LAUNCHER/HOME intent filter and is not exported, so it is reachable only from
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
            webBlockPrefs.setBlockedDomains(
                etWebBlockDomains.text.toString().split('\n', ',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            )
            finish()
        }
    }
}
