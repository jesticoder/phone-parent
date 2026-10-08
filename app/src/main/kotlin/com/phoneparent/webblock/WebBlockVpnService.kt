package com.phoneparent.webblock

import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.util.Log
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Phase 6 WebBlock (PLAN.md: "DNS-level blocking of a configurable list; no TLS
 * inspection" — closes failure mode #2, the browser/web-app workaround around an app-level
 * block; see PLAN.md's office-hours note on why this is load-bearing, not a footnote).
 *
 * Routes only DNS through the tun interface rather than capturing all traffic: the system
 * resolver is pointed at [VIRTUAL_DNS], a virtual address routed into the tun (distinct from the
 * tun's own [TUN_ADDRESS], which the kernel would answer locally without ever handing the query
 * to this service), plus a route for [UPSTREAM_DNS] and every other well-known public resolver
 * ([EncryptedDnsResolvers.ADDRESSES]) for apps that query them directly — never `0.0.0.0/0`.
 * That is a deliberate scope cut, not an oversight: intercepting every packet would need a generic
 * TCP/UDP passthrough relay (there's no root access for a kernel-level NAT on Android, so it
 * would mean re-implementing per-flow socket forwarding for arbitrary traffic — the same
 * amount of work as a small NetGuard/DNS66). Scoping to DNS only means every other packet
 * never enters the tun at all and keeps flowing over the normal network path untouched, so a
 * bug here can silence a DNS query at worst, never break general connectivity.
 *
 * That scope cut is also why this is **never** registered with
 * `DevicePolicyManager.setAlwaysOnVpnPackage(..., lockdownEnabled = true)`: lockdown mode forces
 * *all* traffic through the tun or blocks it, and with only a DNS route configured that would
 * leave every non-DNS packet with nowhere to go. Lockdown isn't what keeps the user from turning
 * this off anyway (all measured on the emulator):
 *  - Even without any restriction, a Device Owner's always-on VPN shows as "Controlled by admin"
 *    in Settings > VPN: its entry, the always-on and lockdown switches, and Forget are disabled.
 *  - The one path found around that (App info's Force stop/Uninstall/Archive are already disabled
 *    for a Device Owner) was Settings > System > Reset options > "Reset Mobile Network Settings",
 *    which clears the always-on package and revokes the VPN. `DISALLOW_CONFIG_VPN` (in
 *    `UserRestrictions`) makes that reset skip the VPN and blocks the VPN screen outright; the
 *    platform still starts and restarts a Device Owner's always-on VPN under it.
 *  - After a hard kill of the process, nothing restarts this service by itself — see
 *    `AdminService`, whose system binding brings the process, and so WebBlock, back.
 * What lockdown would add is failing closed: while the VPN is down (those few seconds of a
 * restart), DNS goes to the network's resolver unfiltered instead of being blocked.
 *
 * Blocking applies to lookups that reach the tun ([VIRTUAL_DNS] or a routed resolver). Private DNS
 * set to a hostname doesn't route around it: resolution then fails for everything (measured),
 * which fails closed rather than open. A browser's own DNS-over-HTTPS would route around it, so
 * the hostnames of well-known secure DNS resolvers are always blocked too — see
 * [EncryptedDnsResolvers].
 *
 * The blocklist is re-read from [WebBlockPrefs] for every query, so a domain added in Settings
 * applies at once without restarting the service.
 *
 * A blocked query gets an NXDOMAIN reply synthesized locally ([DnsPacket.buildNxDomainResponse]);
 * an allowed one is forwarded to [UPSTREAM_DNS] and its reply relayed back verbatim. All packet
 * parsing/building is [DnsPacket], kept free of this class's Android/tun/socket plumbing so it's
 * unit tested directly.
 */
class WebBlockVpnService : VpnService() {

    private val running = AtomicBoolean(false)
    private var vpnInterface: ParcelFileDescriptor? = null
    private val prefs: WebBlockPrefs by lazy { SharedPreferencesWebBlockPrefs(this) }

    /** Allowed queries are forwarded concurrently, so one slow or lost upstream round trip
     *  doesn't stall every other lookup on the device behind it. */
    private val forwarders: ExecutorService = Executors.newFixedThreadPool(FORWARD_THREADS)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            shutDown()
            stopSelf()
            return START_NOT_STICKY
        }
        if (running.compareAndSet(false, true)) {
            thread(name = "WebBlockVpn") { runLoop() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        shutDown()
        forwarders.shutdownNow()
        super.onDestroy()
    }

    private fun shutDown() {
        running.set(false)
        try {
            vpnInterface?.close()
        } catch (e: Exception) {
            Log.w(TAG, "closing the tun interface failed", e)
        }
        vpnInterface = null
    }

    private fun runLoop() {
        val upstream = InetSocketAddress(UPSTREAM_DNS, DnsPacket.DNS_PORT)

        val iface = try {
            Builder()
                .addAddress(TUN_ADDRESS, 32)
                .addRoute(VIRTUAL_DNS, 32)
                .apply { (EncryptedDnsResolvers.ADDRESSES + UPSTREAM_DNS).forEach { addRoute(it, 32) } }
                .addDnsServer(VIRTUAL_DNS)
                .setSession(SESSION_NAME)
                .establish()
        } catch (e: Exception) {
            Log.e(TAG, "establish() failed", e)
            null
        }
        if (iface == null) {
            running.set(false)
            return
        }
        vpnInterface = iface

        val input = FileInputStream(iface.fileDescriptor)
        val output = FileOutputStream(iface.fileDescriptor)
        val buffer = ByteArray(MAX_PACKET_SIZE)

        while (running.get()) {
            val length = try {
                input.read(buffer)
            } catch (e: Exception) {
                if (running.get()) Log.w(TAG, "tun read failed", e)
                break
            }
            if (length <= 0) continue
            try {
                handlePacket(buffer, length, output, upstream)
            } catch (e: Exception) {
                Log.w(TAG, "dropping one unparseable/failed packet", e)
            }
        }
    }

    private fun handlePacket(
        buffer: ByteArray,
        length: Int,
        output: FileOutputStream,
        upstream: InetSocketAddress
    ) {
        val datagram = DnsPacket.parseIpv4Udp(buffer, length) ?: return
        if (datagram.destPort != DnsPacket.DNS_PORT) return

        val question = DnsPacket.parseQuestion(datagram.payload)
        if (question != null && EncryptedDnsResolvers.blockListFor(prefs.blockedDomains()).isBlocked(question.name)) {
            writeReply(output, datagram, DnsPacket.buildNxDomainResponse(datagram.payload, question))
            return
        }
        forwarders.execute {
            try {
                val reply = forwardToUpstream(datagram.payload, upstream) ?: return@execute
                writeReply(output, datagram, reply)
            } catch (e: Exception) {
                Log.w(TAG, "dropping one forwarded reply", e)
            }
        }
    }

    /** Replies are written from the tun loop and every forwarder thread, so writes are serialized
     *  to keep each packet whole on the tun fd. */
    private fun writeReply(output: FileOutputStream, datagram: DnsPacket.UdpDatagram, reply: ByteArray) {
        val packet = DnsPacket.buildUdpPacket(
            sourceIp = datagram.destIp,
            destIp = datagram.sourceIp,
            sourcePort = datagram.destPort,
            destPort = datagram.sourcePort,
            payload = reply
        )
        synchronized(output) { output.write(packet) }
    }

    /** A fresh socket per query, [protect]ed so its own outgoing packet takes the normal network
     *  path instead of looping back into this same tun interface. */
    private fun forwardToUpstream(query: ByteArray, upstream: InetSocketAddress): ByteArray? = try {
        DatagramSocket().use { socket ->
            protect(socket)
            socket.soTimeout = UPSTREAM_TIMEOUT_MS
            socket.send(DatagramPacket(query, query.size, upstream))
            val responseBuffer = ByteArray(MAX_PACKET_SIZE)
            val responsePacket = DatagramPacket(responseBuffer, responseBuffer.size)
            socket.receive(responsePacket)
            responseBuffer.copyOfRange(0, responsePacket.length)
        }
    } catch (e: Exception) {
        Log.w(TAG, "upstream DNS forward failed", e)
        null
    }

    companion object {
        private const val TAG = "WebBlockVpnService"
        private const val SESSION_NAME = "Phone Parent WebBlock"
        private const val TUN_ADDRESS = "10.111.222.1"
        private const val VIRTUAL_DNS = "10.111.222.2"
        private const val ACTION_STOP = "com.phoneparent.webblock.STOP"

        /** Tears the tun down and stops the service (the emergency unlock's WebBlock half). */
        fun stopIntent(context: Context): Intent =
            Intent(context, WebBlockVpnService::class.java).setAction(ACTION_STOP)

        /** Fixed (Cloudflare's public resolver): always reachable, doesn't
         *  depend on whatever DNS the active network hands out. Also routed through the tun, like
         *  the other well-known resolvers — see the class KDoc. */
        private const val UPSTREAM_DNS = "1.1.1.1"
        private const val UPSTREAM_TIMEOUT_MS = 5_000
        private const val FORWARD_THREADS = 8
        private const val MAX_PACKET_SIZE = 4096
    }
}
