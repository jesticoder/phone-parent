package com.phoneparent.webblock

/**
 * Raw IPv4/UDP/DNS packet parsing and building, pulled out of [WebBlockVpnService] so it's
 * pure (no `android.net.VpnService`/tun/socket dependency) and unit tested directly. Everything
 * here operates on the bytes read from or written to the tun file descriptor as-is: no framing
 * beyond the raw IPv4 packet, exactly what `VpnService`'s tun interface hands over.
 */
object DnsPacket {
    const val PROTOCOL_UDP = 17
    const val DNS_PORT = 53
    private const val IPV4_HEADER_MIN_LENGTH = 20
    private const val UDP_HEADER_LENGTH = 8

    /** One IPv4/UDP datagram pulled out of a raw packet buffer, with the DNS message it carries
     *  isolated to exactly its own length (not the read buffer's trailing garbage). */
    data class UdpDatagram(
        val sourceIp: ByteArray,
        val destIp: ByteArray,
        val sourcePort: Int,
        val destPort: Int,
        val payload: ByteArray
    )

    /** One DNS question: its dotted name, and the offset right after QTYPE/QCLASS, so a caller
     *  building a truncated reply knows exactly where the question section ends. */
    data class Question(val name: String, val endOffset: Int)

    /** Parses [length] bytes of [buffer] as an IPv4 packet, returning its UDP payload iff it's
     *  IPv4/UDP and well-formed enough to have a UDP header. Anything else (IPv6, a different
     *  protocol, a truncated header) returns null and the caller drops the packet — this only
     *  ever needs to recognize DNS traffic, never to route arbitrary packets. */
    fun parseIpv4Udp(buffer: ByteArray, length: Int): UdpDatagram? {
        if (length < IPV4_HEADER_MIN_LENGTH + UDP_HEADER_LENGTH) return null
        val version = (buffer[0].toInt() and 0xF0) ushr 4
        if (version != 4) return null
        val ihl = (buffer[0].toInt() and 0x0F) * 4
        if (ihl < IPV4_HEADER_MIN_LENGTH || ihl + UDP_HEADER_LENGTH > length) return null
        val protocol = buffer[9].toInt() and 0xFF
        if (protocol != PROTOCOL_UDP) return null

        val sourceIp = buffer.copyOfRange(12, 16)
        val destIp = buffer.copyOfRange(16, 20)
        val udpOffset = ihl
        val sourcePort = readUShort(buffer, udpOffset)
        val destPort = readUShort(buffer, udpOffset + 2)
        val udpLength = readUShort(buffer, udpOffset + 4)
        val payloadOffset = udpOffset + UDP_HEADER_LENGTH
        val payloadLength = (udpLength - UDP_HEADER_LENGTH).coerceAtMost(length - payloadOffset)
        if (payloadLength <= 0) return null

        return UdpDatagram(
            sourceIp, destIp, sourcePort, destPort,
            buffer.copyOfRange(payloadOffset, payloadOffset + payloadLength)
        )
    }

    /** Parses only the first question of a DNS message (the only one any real stub resolver
     *  query has). A compressed name (a pointer back into the message) can't appear in a
     *  question's own first occurrence per the DNS spec; if one somehow does, or the message is
     *  otherwise malformed, this returns null and the caller forwards the query unfiltered
     *  rather than guessing — failing open on blocking, never on connectivity. */
    fun parseQuestion(dns: ByteArray): Question? {
        if (dns.size < 12) return null
        val labels = mutableListOf<String>()
        var pos = 12
        while (true) {
            if (pos >= dns.size) return null
            val len = dns[pos].toInt() and 0xFF
            if (len == 0) {
                pos += 1
                break
            }
            if (len and 0xC0 == 0xC0) return null
            pos += 1
            if (pos + len > dns.size) return null
            labels += String(dns, pos, len, Charsets.US_ASCII)
            pos += len
        }
        pos += 4 // QTYPE + QCLASS
        if (pos > dns.size || labels.isEmpty()) return null
        return Question(labels.joinToString("."), pos)
    }

    /** A locally-synthesized NXDOMAIN reply to a blocked query: the original header (with QR set
     *  and RCODE=3) and question, truncated there — no answer/authority/additional records, so
     *  ANCOUNT/NSCOUNT/ARCOUNT are forced to 0 to match what's actually still in the message. */
    fun buildNxDomainResponse(request: ByteArray, question: Question): ByteArray {
        val response = request.copyOfRange(0, question.endOffset)
        response[2] = (response[2].toInt() or 0x80).toByte() // QR = 1 (response)
        response[3] = ((response[3].toInt() and 0xF0) or 0x03).toByte() // RCODE = 3 (NXDOMAIN)
        for (i in 6..11) response[i] = 0 // ANCOUNT, NSCOUNT, ARCOUNT
        return response
    }

    /** Builds a raw IPv4/UDP packet carrying [payload], addressed as given. The UDP checksum is
     *  left as 0, which RFC 768 defines as "no checksum computed" and requires receivers to
     *  accept for IPv4 — this avoids needing the UDP pseudo-header checksum. The IPv4 header
     *  checksum is real: the kernel network stack that receives this via the tun driver
     *  validates it and silently drops the packet otherwise. */
    fun buildUdpPacket(sourceIp: ByteArray, destIp: ByteArray, sourcePort: Int, destPort: Int, payload: ByteArray): ByteArray {
        val udpLength = UDP_HEADER_LENGTH + payload.size
        val totalLength = IPV4_HEADER_MIN_LENGTH + udpLength
        val packet = ByteArray(totalLength)

        packet[0] = 0x45 // version 4, IHL 5 (20 bytes, no options)
        packet[1] = 0
        writeUShort(packet, 2, totalLength)
        // bytes 4-7 (identification, flags/fragment offset) left at 0: these are small,
        // unfragmented, one-shot datagrams.
        packet[8] = 64 // TTL
        packet[9] = PROTOCOL_UDP.toByte()
        // bytes 10-11 (header checksum) filled in below, after the rest of the header is set.
        System.arraycopy(sourceIp, 0, packet, 12, 4)
        System.arraycopy(destIp, 0, packet, 16, 4)
        writeUShort(packet, 10, ipv4HeaderChecksum(packet))

        val udpOffset = IPV4_HEADER_MIN_LENGTH
        writeUShort(packet, udpOffset, sourcePort)
        writeUShort(packet, udpOffset + 2, destPort)
        writeUShort(packet, udpOffset + 4, udpLength)
        writeUShort(packet, udpOffset + 6, 0) // checksum: not computed
        System.arraycopy(payload, 0, packet, udpOffset + UDP_HEADER_LENGTH, payload.size)

        return packet
    }

    /** The standard one's-complement-of-the-one's-complement-sum checksum, over exactly the
     *  20-byte header (assumes the checksum field itself is still zero when called). */
    fun ipv4HeaderChecksum(packet: ByteArray): Int {
        var sum = 0
        var i = 0
        while (i < IPV4_HEADER_MIN_LENGTH) {
            sum += readUShort(packet, i)
            i += 2
        }
        while (sum ushr 16 != 0) sum = (sum and 0xFFFF) + (sum ushr 16)
        return sum.inv() and 0xFFFF
    }

    private fun readUShort(buffer: ByteArray, offset: Int): Int =
        ((buffer[offset].toInt() and 0xFF) shl 8) or (buffer[offset + 1].toInt() and 0xFF)

    private fun writeUShort(buffer: ByteArray, offset: Int, value: Int) {
        buffer[offset] = ((value ushr 8) and 0xFF).toByte()
        buffer[offset + 1] = (value and 0xFF).toByte()
    }
}
