package com.phoneparent.webblock

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DnsPacketTest {

    private val clientIp = byteArrayOf(10, 111, 90, 2)
    private val dnsServerIp = byteArrayOf(1, 1, 1, 1)

    /** A minimal, well-formed DNS query: header + one question (QTYPE=A, QCLASS=IN). */
    private fun buildQuery(name: String, id: Int = 0x1234): ByteArray {
        val labels = name.split(".")
        val question = ByteArray(labels.sumOf { it.length + 1 } + 1 + 4)
        var pos = 0
        for (label in labels) {
            question[pos++] = label.length.toByte()
            for (c in label) question[pos++] = c.code.toByte()
        }
        question[pos++] = 0 // root label
        question[pos++] = 0; question[pos++] = 1 // QTYPE = A
        question[pos++] = 0; question[pos] = 1 // QCLASS = IN

        val header = byteArrayOf(
            (id ushr 8).toByte(), (id and 0xFF).toByte(), // ID
            0x01, 0x00, // flags: standard query, recursion desired
            0x00, 0x01, // QDCOUNT = 1
            0x00, 0x00, // ANCOUNT = 0
            0x00, 0x00, // NSCOUNT = 0
            0x00, 0x00 // ARCOUNT = 0
        )
        return header + question
    }

    @Test
    fun `an ipv4-udp packet round-trips through build then parse`() {
        val query = buildQuery("example.com")
        val packet = DnsPacket.buildUdpPacket(
            sourceIp = clientIp, destIp = dnsServerIp, sourcePort = 54321, destPort = 53, payload = query
        )

        val parsed = DnsPacket.parseIpv4Udp(packet, packet.size)

        assertNotNull(parsed)
        assertTrue(clientIp.contentEquals(parsed!!.sourceIp))
        assertTrue(dnsServerIp.contentEquals(parsed.destIp))
        assertEquals(54321, parsed.sourcePort)
        assertEquals(53, parsed.destPort)
        assertTrue(query.contentEquals(parsed.payload))
    }

    @Test
    fun `a built packet has a valid ipv4 header checksum`() {
        val packet = DnsPacket.buildUdpPacket(clientIp, dnsServerIp, 54321, 53, buildQuery("example.com"))

        // Re-summing the header including the transmitted checksum field folds to zero iff
        // the checksum is correct (the standard ones-complement verification identity).
        assertEquals(0, DnsPacket.ipv4HeaderChecksum(packet))
    }

    @Test
    fun `a non-udp protocol is not parsed as a datagram`() {
        val packet = DnsPacket.buildUdpPacket(clientIp, dnsServerIp, 54321, 53, buildQuery("example.com"))
        packet[9] = 6 // TCP instead of UDP

        assertNull(DnsPacket.parseIpv4Udp(packet, packet.size))
    }

    @Test
    fun `an ipv6 packet is not parsed`() {
        val packet = DnsPacket.buildUdpPacket(clientIp, dnsServerIp, 54321, 53, buildQuery("example.com"))
        packet[0] = 0x60 // version 6

        assertNull(DnsPacket.parseIpv4Udp(packet, packet.size))
    }

    @Test
    fun `a truncated packet is not parsed`() {
        val packet = DnsPacket.buildUdpPacket(clientIp, dnsServerIp, 54321, 53, buildQuery("example.com"))

        assertNull(DnsPacket.parseIpv4Udp(packet, 10))
    }

    @Test
    fun `parseQuestion extracts the dotted name and the offset past QTYPE-QCLASS`() {
        val query = buildQuery("example.com")

        val question = DnsPacket.parseQuestion(query)

        assertNotNull(question)
        assertEquals("example.com", question!!.name)
        assertEquals(query.size, question.endOffset)
    }

    @Test
    fun `parseQuestion returns null for a message shorter than a header`() {
        assertNull(DnsPacket.parseQuestion(ByteArray(4)))
    }

    @Test
    fun `parseQuestion returns null for a name using compression`() {
        val query = buildQuery("example.com").copyOf()
        query[12] = 0xC0.toByte() // a compression pointer where the first label length should be

        assertNull(DnsPacket.parseQuestion(query))
    }

    @Test
    fun `buildNxDomainResponse sets QR and NXDOMAIN and truncates past the question`() {
        val query = buildQuery("example.com", id = 0xABCD)
        val question = DnsPacket.parseQuestion(query)!!

        val response = DnsPacket.buildNxDomainResponse(query, question)

        assertEquals(question.endOffset, response.size)
        assertEquals(0xAB, response[0].toInt() and 0xFF) // ID preserved
        assertEquals(0xCD, response[1].toInt() and 0xFF)
        assertTrue("QR bit must be set", (response[2].toInt() and 0x80) != 0)
        assertEquals("RCODE must be 3 (NXDOMAIN)", 3, response[3].toInt() and 0x0F)
        assertEquals(0, response[6].toInt()) // ANCOUNT high byte
        assertEquals(0, response[7].toInt()) // ANCOUNT low byte
        assertEquals(DnsPacket.parseQuestion(response)?.name, "example.com")
    }
}
