package com.phoneparent.agent

import android.content.pm.PackageManager

/** Seam over [PackageManager] labels: the agent is told "Spotify", the tools take the package. */
fun interface AppLabeler {
    fun label(packageName: String): String
}

class PackageManagerLabeler(private val packageManager: PackageManager) : AppLabeler {
    override fun label(packageName: String): String = try {
        packageManager.getApplicationLabel(packageManager.getApplicationInfo(packageName, 0)).toString()
    } catch (e: PackageManager.NameNotFoundException) {
        packageName
    }
}
