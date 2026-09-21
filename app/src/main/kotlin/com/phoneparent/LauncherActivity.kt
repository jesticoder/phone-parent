package com.phoneparent

import android.content.pm.PackageManager
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

/**
 * The real entry point from phase 3 on: registered as HOME/DEFAULT in the manifest and, once
 * Device Owner, made the persistent preferred HOME activity by
 * [PhoneParentApplication.registerAsHomeIfOwner] (`addPersistentPreferredActivity` can't be
 * swapped away from Settings the way a normal default-app choice can).
 *
 * Read-only view over [com.phoneparent.policy.PolicyEngine.accessiblePackages]: every package
 * currently allowed (stored never-blocked list plus live grants, which already includes the
 * pinned dialer) gets a grayscale icon and a tap-to-launch row, except this app's own package —
 * see [LauncherTiles]. No badges, counts, or chrome — see AGENTS.md on why the presentation is
 * deliberately boring. This activity itself decides nothing about policy; it only renders what
 * [com.phoneparent.policy.PolicyEngine] already decided, so a suspended app simply never appears
 * here rather than needing its own check.
 */
class LauncherActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "PhoneParentLauncher"
        private const val COLUMN_COUNT = 4
    }

    private lateinit var glApps: GridLayout
    private val app: PhoneParentApplication by lazy { application as PhoneParentApplication }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_launcher)
        glApps = findViewById(R.id.glApps)
        glApps.columnCount = COLUMN_COUNT
    }

    override fun onResume() {
        super.onResume()
        loadAccessibleApps()
    }

    private fun loadAccessibleApps() {
        app.policyExecutor.execute {
            val packages = try {
                app.policyEngine.accessiblePackages()
            } catch (e: Exception) {
                Log.e(TAG, "failed to read accessible packages", e)
                emptySet()
            }
            runOnUiThread { renderApps(packages) }
        }
    }

    private fun renderApps(packages: Set<String>) {
        glApps.removeAllViews()
        val pm = packageManager
        LauncherTiles.tilePackages(packages, packageName)
            .mapNotNull { pkg -> pm.getLaunchIntentForPackage(pkg)?.let { pkg to it } }
            .mapNotNull { (pkg, intent) ->
                val label = try {
                    pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
                } catch (e: PackageManager.NameNotFoundException) {
                    pkg
                }
                val icon = try {
                    pm.getApplicationIcon(pkg)
                } catch (e: PackageManager.NameNotFoundException) {
                    null
                } ?: return@mapNotNull null
                Triple(label, icon, intent)
            }
            .sortedBy { it.first.lowercase() }
            .forEach { (label, icon, intent) -> glApps.addView(buildAppTile(label, icon, intent)) }
    }

    private fun buildAppTile(label: String, icon: Drawable, launchIntent: android.content.Intent): View {
        val tile = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(16, 16, 16, 16)
            layoutParams = GridLayout.LayoutParams().apply {
                width = 0
                columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
            }
            isClickable = true
            isFocusable = true
            setOnClickListener { startActivity(launchIntent) }
        }

        val iconView = ImageView(this).apply {
            setImageDrawable(grayscale(icon))
            layoutParams = LinearLayout.LayoutParams(144, 144)
        }

        val labelView = TextView(this).apply {
            text = label
            setTextColor(0xFFCCCCCC.toInt())
            gravity = Gravity.CENTER
            maxLines = 2
            setPadding(0, 12, 0, 0)
        }

        tile.addView(iconView)
        tile.addView(labelView)
        return tile
    }

    /** Deliberately boring: no color, no badges — see AGENTS.md. */
    private fun grayscale(icon: Drawable): Drawable {
        val grayscaled = icon.mutate()
        val matrix = ColorMatrix().apply { setSaturation(0f) }
        grayscaled.colorFilter = ColorMatrixColorFilter(matrix)
        return grayscaled
    }
}
