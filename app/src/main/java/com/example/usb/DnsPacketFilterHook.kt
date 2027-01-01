package com.example.usb

/**
 * Pure-JVM DNS query parser and NXDOMAIN responder shared by the standalone DNS Guard VPN
 * and the minimal additive hook in the dongle VPN.
 */
object DnsPacketFilterHook {

    private const val MIN_IPV4_HDR_LEN = 20

    data class ParsedDnsQuery(
        val domain: String,
        val qType: Int,
        val dnsOffset: Int,
        val dnsEnd: Int,
        val qnameEnd: Int,
    )

    /**
     * If [DomainFilter] is enabled and [packet] is an IPv4 UDP port-53 DNS query for a blocked
     * domain, returns an IPv4/UDP NXDOMAIN reply ready to write back into the TUN interface.
     * When the filter is disabled or any error occurs, returns null so original forwarding runs unchanged.
     */
    fun maybeBuildBlockedReplyForIpv4(
        packet: ByteArray,
        offset: Int = 0,
        len: Int = packet.size - offset,
        sourceTag: String = "Dongle VPN",
    ): ByteArray? {
        if (!DomainFilter.isEnabled()) return null
        return runCatching {
            val query = parseIpv4UdpDnsQuery(packet, offset, len) ?: return null
            val check = DomainFilter.check(query.domain)
            if (!check.blocked) return null
            DomainFilter.recordBlockedEvent(check.domain, "$sourceTag (${check.reason.name})")
            buildNxDomainReplyIpv4(packet, offset, len, query)
        }.getOrNull()
    }

    fun parseIpv4UdpDnsQuery(
        packet: ByteArray,
        offset: Int = 0,
        len: Int = packet.size - offset,
    ): ParsedDnsQuery? {
        if (offset < 0 || len < MIN_IPV4_HDR_LEN + 8 + 14 || offset + len > packet.size) return null
        if (((packet[offset].toInt() ushr 4) and 0x0F) != 4) return null
        val ihl = (packet[offset].toInt() and 0x0F) * 4
        if (ihl < MIN_IPV4_HDR_LEN || len < ihl + 8 + 14) return null
        val ipTotalLen = (((packet[offset + 2].toInt() and 0xFF) shl 8) or (packet[offset + 3].toInt() and 0xFF))
            .coerceAtMost(len)
        if (ipTotalLen < ihl + 8 + 14) return null
        if ((packet[offset + 9].toInt() and 0xFF) != 17) return null // UDP only
        val flagsFrag = ((packet[offset + 6].toInt() and 0xFF) shl 8) or (packet[offset + 7].toInt() and 0xFF)
        if ((flagsFrag and 0x1FFF) != 0) return null // skip non-first fragments

        val udpOff = offset + ihl
        val dstPort = ((packet[udpOff + 2].toInt() and 0xFF) shl 8) or (packet[udpOff + 3].toInt() and 0xFF)
        if (dstPort != 53) return null

        val udpLen = ((packet[udpOff + 4].toInt() and 0xFF) shl 8) or (packet[udpOff + 5].toInt() and 0xFF)
        val ipEnd = offset + ipTotalLen
        val dnsOff = udpOff + 8
        val dnsEnd = if (udpLen >= 22) minOf(ipEnd, udpOff + udpLen) else ipEnd
        if (dnsEnd - dnsOff < 14) return null

        val flags = ((packet[dnsOff + 2].toInt() and 0xFF) shl 8) or (packet[dnsOff + 3].toInt() and 0xFF)
        if ((flags and 0x8000) != 0) return null // must be query (QR=0)
        val qdCount = ((packet[dnsOff + 4].toInt() and 0xFF) shl 8) or (packet[dnsOff + 5].toInt() and 0xFF)
        if (qdCount < 1) return null

        val domain = AppTrafficInspector.extractDnsQueryDomain(packet, dnsOff, dnsEnd - dnsOff) ?: return null
        val qnameEnd = skipDnsName(packet, dnsOff + 12, dnsEnd)
        if (qnameEnd < 0 || qnameEnd + 4 > dnsEnd) return null
        val qType = ((packet[qnameEnd].toInt() and 0xFF) shl 8) or (packet[qnameEnd + 1].toInt() and 0xFF)

        return ParsedDnsQuery(
            domain = domain,
            qType = qType,
            dnsOffset = dnsOff,
            dnsEnd = dnsEnd,
            qnameEnd = qnameEnd,
        )
    }

    /**
     * Builds an IPv4/UDP DNS NXDOMAIN (RCODE=3, ANCOUNT=0) response mirroring the query question.
     */
    fun buildNxDomainReplyIpv4(
        queryPacket: ByteArray,
        offset: Int = 0,
        len: Int = queryPacket.size - offset,
        parsed: ParsedDnsQuery? = null,
    ): ByteArray? {
        val query = parsed ?: parseIpv4UdpDnsQuery(queryPacket, offset, len) ?: return null
        val ihl = (queryPacket[offset].toInt() and 0x0F) * 4
        val udpOff = offset + ihl
        val dnsOff = query.dnsOffset
        val questionBytesLen = (query.qnameEnd + 4) - (dnsOff + 12)
        if (questionBytesLen <= 0 || dnsOff + 12 + questionBytesLen > queryPacket.size) return null

        val outDnsLen = 12 + questionBytesLen
        val outUdpLen = 8 + outDnsLen
        val outTotalLen = 20 + outUdpLen
        val reply = ByteArray(outTotalLen)

        // IPv4 header with swapped src/dst
        reply[0] = 0x45
        reply[2] = ((outTotalLen ushr 8) and 0xFF).toByte()
        reply[3] = (outTotalLen and 0xFF).toByte()
        reply[4] = queryPacket[offset + 4]
        reply[5] = queryPacket[offset + 5]
        reply[8] = 64
        reply[9] = 17
        System.arraycopy(queryPacket, offset + 16, reply, 12, 4)
        System.arraycopy(queryPacket, offset + 12, reply, 16, 4)
        val ipSum = Mt7601uVpnPackets.computeInternetChecksum(reply, 0, 20)
        reply[10] = ((ipSum ushr 8) and 0xFF).toByte()
        reply[11] = (ipSum and 0xFF).toByte()

        // UDP header with swapped ports
        reply[20] = queryPacket[udpOff + 2]
        reply[21] = queryPacket[udpOff + 3]
        reply[22] = queryPacket[udpOff]
        reply[23] = queryPacket[udpOff + 1]
        reply[24] = ((outUdpLen ushr 8) and 0xFF).toByte()
        reply[25] = (outUdpLen and 0xFF).toByte()

        // DNS header: TxID copied, QR=1, RD preserved, RA=1, RCODE=3 (NXDOMAIN), QDCOUNT=1
        val outDnsOff = 28
        reply[outDnsOff] = queryPacket[dnsOff]
        reply[outDnsOff + 1] = queryPacket[dnsOff + 1]
        val rdBit = queryPacket[dnsOff + 2].toInt() and 0x01
        reply[outDnsOff + 2] = (0x80 or rdBit).toByte()
        reply[outDnsOff + 3] = 0x83.toByte() // RA=1, RCODE=3 (NXDOMAIN)
        reply[outDnsOff + 4] = 0x00
        reply[outDnsOff + 5] = 0x01
        System.arraycopy(queryPacket, dnsOff + 12, reply, outDnsOff + 12, questionBytesLen)

        val udpSum = Mt7601uVpnPackets.computeIpv4UdpChecksum(reply, ipOff = 0, udpOff = 20, udpLen = outUdpLen)
        reply[26] = ((udpSum ushr 8) and 0xFF).toByte()
        reply[27] = (udpSum and 0xFF).toByte()
        return reply
    }

    /**
     * Wraps a raw DNS payload response (e.g. from a protected upstream UDP socket) into an
     * IPv4/UDP packet swapped back to the original requester.
     */
    fun wrapDnsResponseIpv4(
        queryPacket: ByteArray,
        offset: Int,
        len: Int,
        dnsResponsePayload: ByteArray,
        dnsResponseLen: Int = dnsResponsePayload.size,
    ): ByteArray? {
        if (len < MIN_IPV4_HDR_LEN + 8 || dnsResponseLen <= 0 || dnsResponseLen > dnsResponsePayload.size) return null
        val ihl = (queryPacket[offset].toInt() and 0x0F) * 4
        if (ihl < MIN_IPV4_HDR_LEN || len < ihl + 8) return null
        val udpOff = offset + ihl

        val outUdpLen = 8 + dnsResponseLen
        val outTotalLen = 20 + outUdpLen
        val reply = ByteArray(outTotalLen)

        reply[0] = 0x45
        reply[2] = ((outTotalLen ushr 8) and 0xFF).toByte()
        reply[3] = (outTotalLen and 0xFF).toByte()
        reply[4] = queryPacket[offset + 4]
        reply[5] = queryPacket[offset + 5]
        reply[8] = 64
        reply[9] = 17
        System.arraycopy(queryPacket, offset + 16, reply, 12, 4)
        System.arraycopy(queryPacket, offset + 12, reply, 16, 4)
        val ipSum = Mt7601uVpnPackets.computeInternetChecksum(reply, 0, 20)
        reply[10] = ((ipSum ushr 8) and 0xFF).toByte()
        reply[11] = (ipSum and 0xFF).toByte()

        reply[20] = queryPacket[udpOff + 2]
        reply[21] = queryPacket[udpOff + 3]
        reply[22] = queryPacket[udpOff]
        reply[23] = queryPacket[udpOff + 1]
        reply[24] = ((outUdpLen ushr 8) and 0xFF).toByte()
        reply[25] = (outUdpLen and 0xFF).toByte()

        System.arraycopy(dnsResponsePayload, 0, reply, 28, dnsResponseLen)
        val udpSum = Mt7601uVpnPackets.computeIpv4UdpChecksum(reply, ipOff = 0, udpOff = 20, udpLen = outUdpLen)
        reply[26] = ((udpSum ushr 8) and 0xFF).toByte()
        reply[27] = (udpSum and 0xFF).toByte()
        return reply
    }

    private fun skipDnsName(buf: ByteArray, start: Int, end: Int): Int {
        var pos = start
        var steps = 0
        while (pos < end && steps < 128) {
            val l = buf[pos].toInt() and 0xFF
            if (l == 0) return pos + 1
            if ((l and 0xC0) == 0xC0) return if (pos + 2 <= end) pos + 2 else -1
            if ((l and 0xC0) != 0) return -1
            pos += 1 + l
            steps++
        }
        return -1
    }
}
