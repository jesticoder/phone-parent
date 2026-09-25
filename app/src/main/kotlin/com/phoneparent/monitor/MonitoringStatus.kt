package com.phoneparent.monitor

/**
 * Whether the monitoring accessibility service is switched on. Device Owner can't enable an
 * accessibility service itself (the platform refuses `enabled_accessibility_services` through
 * DevicePolicyManager), so it is a one-time user step in Settings; until then flexible mode works
 * exactly as without monitoring, and the agent and the launcher are told it is off.
 */
fun interface MonitoringStatus {
    fun enabled(): Boolean

    companion object {
        val OFF = MonitoringStatus { false }
    }
}
