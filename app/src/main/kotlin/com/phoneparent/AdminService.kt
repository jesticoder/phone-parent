package com.phoneparent

import android.app.admin.DeviceAdminService

/**
 * Deliberately empty: declaring a [DeviceAdminService] is what matters. While this app is Device
 * Owner the system keeps it bound and, if the process dies, restarts the process to rebind it — and
 * every process start runs [PhoneParentApplication.performDeviceOwnerStartupTasks], which re-arms
 * WebBlock's always-on VPN (plus reconcile and the user restrictions).
 *
 * That restart is WebBlock's only reliable way back after a hard kill. Measured on the emulator:
 * after a SIGKILL of the backgrounded process, the VPN framework unbinds `WebBlockVpnService` when
 * its tun disappears, before ActivityManager has processed the death, and the service's own
 * `START_STICKY` restart never comes; nor does the platform re-start an always-on VPN that merely
 * disconnected. Without this binding WebBlock stayed down (DNS unfiltered) until something else
 * happened to start the process, such as a HOME press or the optional `MonitorService` binding.
 */
class AdminService : DeviceAdminService()
