package com.phoneparent

import android.os.Bundle
import android.widget.Button
import android.widget.CheckBox
import android.widget.RadioButton
import android.widget.RadioGroup
import androidx.appcompat.app.AppCompatActivity

/**
 * Display preferences only: layout mode (icon grid vs. text list) and grayscale, both backed by
 * [LauncherPrefs]. Reached from [LauncherActivity] via the small gear control on the boring HOME.
 *
 * CRITICAL SAFETY INVARIANT: this screen must never grow a path to granting or unblocking apps,
 * or to [MainActivity]'s hand-grant/revoke UI. It touches no [com.phoneparent.policy.PolicyEngine]
 * seam at all — only [LauncherPrefs], a plain SharedPreferences wrapper with no policy meaning —
 * and it carries no LAUNCHER/HOME intent filter and is not exported, so it is reachable only from
 * inside this app. Adding anything here that lets the supervised user reach a grant/revoke control
 * would turn this into exactly the tap-path `LauncherTiles` and `MainActivity`'s missing LAUNCHER
 * filter exist to prevent — see AGENTS.md.
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var rgLayoutMode: RadioGroup
    private lateinit var rbLayoutGrid: RadioButton
    private lateinit var rbLayoutList: RadioButton
    private lateinit var cbGrayscale: CheckBox
    private lateinit var btnDone: Button

    private val prefs: LauncherPrefs by lazy { SharedPreferencesLauncherPrefs(applicationContext) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        rgLayoutMode = findViewById(R.id.rgLayoutMode)
        rbLayoutGrid = findViewById(R.id.rbLayoutGrid)
        rbLayoutList = findViewById(R.id.rbLayoutList)
        cbGrayscale = findViewById(R.id.cbGrayscale)
        btnDone = findViewById(R.id.btnSettingsDone)

        when (prefs.layoutMode()) {
            LauncherLayoutMode.GRID -> rbLayoutGrid.isChecked = true
            LauncherLayoutMode.LIST -> rbLayoutList.isChecked = true
        }
        cbGrayscale.isChecked = prefs.grayscale()

        rgLayoutMode.setOnCheckedChangeListener { _, checkedId ->
            prefs.setLayoutMode(
                if (checkedId == R.id.rbLayoutList) LauncherLayoutMode.LIST else LauncherLayoutMode.GRID
            )
        }
        cbGrayscale.setOnCheckedChangeListener { _, isChecked -> prefs.setGrayscale(isChecked) }
        btnDone.setOnClickListener { finish() }
    }
}
