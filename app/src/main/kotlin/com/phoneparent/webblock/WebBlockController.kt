package com.phoneparent.webblock

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.util.Log

/** Seam over Device Owner's always-on VPN registration of [WebBlockVpnService], so
 *  [WebBlockController] stays unit-testable with plain JUnit. */
interface AlwaysOnVpn {
    fun enable()
    fun disable()
}

/**
 * Owns when WebBlock runs and how its blocklist may change, so both rules live in one tested
 * place rather than in `PhoneParentApplication`/`SettingsActivity`.
 *
 * The blocklist is add-only once setup is complete, the same asymmetry `ListEditGate` applies to
 * the never-blocked list but in the opposite direction: adding a domain only makes browsing
 * stricter, removing one loosens it, so after setup the only way to lift a block is the
 * emergency unlock code (which also turns WebBlock off entirely — see [lift]).
 */
class WebBlockController(
    private val prefs: WebBlockPrefs,
    private val vpn: AlwaysOnVpn
) {
    /** Registers WebBlock as always-on once a blocklist exists, unless the emergency unlock has
     *  lifted it. Forcing a VPN on for an empty list would change behavior with no benefit. */
    fun activateIfConfigured(unlocked: Boolean) {
        if (unlocked || prefs.blockedDomains().isEmpty()) return
        vpn.enable()
    }

    /** The emergency unlock's WebBlock half: unregisters the always-on VPN and stops it. */
    fun lift() = vpn.disable()

    /**
     * Replaces the blocklist with the domains in [text] (parsed by [BlockList.parse], the only
     * parsing rule), unless that would drop a domain after setup while not unlocked — then
     * nothing is saved and this returns false. A successful save also (re-)activates WebBlock,
     * so a first blocklist takes effect immediately rather than at the next app start.
     */
    fun updateBlocklist(text: String, isSetUp: Boolean, unlocked: Boolean): Boolean {
        val proposed = BlockList.parse(text).domains
        val current = BlockList(prefs.blockedDomains()).domains
        if (isSetUp && !unlocked && !proposed.containsAll(current)) return false
        prefs.setBlockedDomains(proposed)
        activateIfConfigured(unlocked)
        return true
    }
}

class DevicePolicyAlwaysOnVpn(
    private val context: Context,
    private val devicePolicyManager: DevicePolicyManager,
    private val admin: ComponentName
) : AlwaysOnVpn {

    /** Always-on, never lockdown — see [WebBlockVpnService]'s KDoc for why lockdown would break
     *  all non-DNS traffic and what keeps the user from switching this off instead. Device Owner
     *  needs no interactive VPN consent, and the platform starts the service itself whenever it's
     *  registered and not already connected, so calling this on every app start also re-arms it. */
    override fun enable() {
        try {
            devicePolicyManager.setAlwaysOnVpnPackage(admin, context.packageName, /* lockdownEnabled = */ false)
        } catch (e: Exception) {
            Log.e(TAG, "setAlwaysOnVpnPackage failed", e)
        }
    }

    override fun disable() {
        try {
            devicePolicyManager.setAlwaysOnVpnPackage(admin, null, false)
        } catch (e: Exception) {
            Log.e(TAG, "clearing the always-on VPN failed", e)
        }
        try {
            context.startService(WebBlockVpnService.stopIntent(context))
        } catch (e: Exception) {
            Log.e(TAG, "stopping WebBlockVpnService failed", e)
        }
    }

    private companion object {
        const val TAG = "WebBlockController"
    }
}
