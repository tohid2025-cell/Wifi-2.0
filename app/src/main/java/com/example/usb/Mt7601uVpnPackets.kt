package com.example.usb

/**
 * Pure packet classification, IPv4 destination MAC resolution, ARP cache/pending queue,
 * and 802.11 Protected Data MPDU builder for Step 17b raw TUN <-> MT7601U bridging.
 *
 * No user-space TCP/IP stack: raw IPv4 packets are bridged directly between TUN and 802.11.
 * Security & Privacy rule: callers must NEVER log destination IP/MAC addresses, payloads, or keys.
 */
object Mt7601uVpnPackets {

    val BROADCAST_MAC = byteArrayOf(
        0xFF.toByte(),
        0xFF.toByte(),
        0xFF.toByte(),
        0xFF.toByte(),
        0xFF.toByte(),
        0xFF.toByte(),
    )

    const val TUN_MTU = 1400
    const val TUN_MTU_1500 = 1500
    const val FAST_LOOP_READ_BUFFER_BYTES = 16384
    const val MIN_IPV4_HDR_LEN = 20
    const val META_DROP_IPV6 = -6
    const val META_DROP_NON_IPV4 = -1
    const val META_DROP_BAD_LEN = -2

    fun effectiveTcpMssForMtu(mtu: Int): Int = (mtu - 80).coerceIn(536, 1460)

    class PacketBufferPool(
        capacity: Int = 128,
        private val bufferSize: Int = 2048,
    ) {
        private val pool = java.util.concurrent.ArrayBlockingQueue<ByteArray>(capacity)

        init {
            repeat(capacity / 2) {
                pool.offer(ByteArray(bufferSize))
            }
        }

        fun acquire(minSize: Int = bufferSize): ByteArray {
            val recycled = pool.poll()
            return if (recycled != null && recycled.size >= minSize) {
                recycled
            } else {
                ByteArray(maxOf(bufferSize, minSize))
            }
        }

        fun release(buf: ByteArray) {
            if (buf.size >= bufferSize) {
                pool.offer(buf)
            }
        }
    }

    sealed interface TunPacketInspection {
        data class ValidIpv4(
            val rawPacket: ByteArray,
            val dstIpBytes: ByteArray,
            val srcIpBytes: ByteArray,
        ) : TunPacketInspection

        data object DropIpv6 : TunPacketInspection
        data object DropNonIpv4 : TunPacketInspection
        data object DropBadLength : TunPacketInspection
    }

    sealed interface DestMacResolution {
        data class Resolved(val macBytes: ByteArray) : DestMacResolution
        data class NeedArp(val targetIpKey: Int, val targetIpBytes: ByteArray) : DestMacResolution
        data object Drop : DestMacResolution
    }

    fun prefixLengthFromSubnetMask(maskBytes: ByteArray?): Int {
        if (maskBytes == null || maskBytes.size != 4) return 24
        val maskInt = ipv4ToKey(maskBytes)
        if (maskInt == 0) return 24
        val leading = Integer.numberOfLeadingZeros(maskInt.inv())
        val expected = if (leading == 0) 0 else (-1 shl (32 - leading))
        return if (maskInt == expected && leading in 1..32) leading else 24
    }

    fun ipv4ToKey(ip: ByteArray): Int {
        require(ip.size == 4) { "IPv4 address must be 4 bytes" }
        return ((ip[0].toInt() and 0xFF) shl 24) or
            ((ip[1].toInt() and 0xFF) shl 16) or
            ((ip[2].toInt() and 0xFF) shl 8) or
            (ip[3].toInt() and 0xFF)
    }

    fun inspectTunPacket(buf: ByteArray, len: Int): TunPacketInspection {
        if (len <= 0 || len > buf.size) return TunPacketInspection.DropBadLength
        val version = (buf[0].toInt() ushr 4) and 0x0F
        if (version == 6) return TunPacketInspection.DropIpv6
        if (version != 4) return TunPacketInspection.DropNonIpv4
        if (len < MIN_IPV4_HDR_LEN) return TunPacketInspection.DropBadLength

        val ihlBytes = (buf[0].toInt() and 0x0F) * 4
        if (ihlBytes < MIN_IPV4_HDR_LEN || ihlBytes > len) return TunPacketInspection.DropBadLength

        val ipTotalLen = ((buf[2].toInt() and 0xFF) shl 8) or (buf[3].toInt() and 0xFF)
        if (ipTotalLen < ihlBytes || ipTotalLen > len) return TunPacketInspection.DropBadLength

        val rawSlice = buf.copyOfRange(0, ipTotalLen)
        val srcIp = rawSlice.copyOfRange(12, 16)
        val dstIp = rawSlice.copyOfRange(16, 20)
        return TunPacketInspection.ValidIpv4(
            rawPacket = rawSlice,
            dstIpBytes = dstIp,
            srcIpBytes = srcIp,
        )
    }

    /**
     * Zero-allocation TUN packet header inspection for the VPN fast loop.
     * Returns positive IPv4 total length when valid, or [META_DROP_IPV6],
     * [META_DROP_NON_IPV4], or [META_DROP_BAD_LEN] otherwise.
     */
    fun inspectTunPacketMeta(buf: ByteArray, len: Int): Int {
        if (len <= 0 || len > buf.size) return META_DROP_BAD_LEN
        val version = (buf[0].toInt() ushr 4) and 0x0F
        if (version == 6) return META_DROP_IPV6
        if (version != 4) return META_DROP_NON_IPV4
        if (len < MIN_IPV4_HDR_LEN) return META_DROP_BAD_LEN

        val ihlBytes = (buf[0].toInt() and 0x0F) * 4
        if (ihlBytes < MIN_IPV4_HDR_LEN || ihlBytes > len) return META_DROP_BAD_LEN

        val ipTotalLen = ((buf[2].toInt() and 0xFF) shl 8) or (buf[3].toInt() and 0xFF)
        if (ipTotalLen < ihlBytes || ipTotalLen > len) return META_DROP_BAD_LEN
        return ipTotalLen
    }

    fun resolveIpv4DestMacFromPacket(
        packet: ByteArray,
        dstIpOffset: Int = 16,
        ourIpBytes: ByteArray,
        subnetMaskBytes: ByteArray?,
        routerIpBytes: ByteArray?,
        routerMacBytes: ByteArray,
        arpCacheLookup: (Int) -> ByteArray?,
    ): DestMacResolution {
        if (dstIpOffset + 4 > packet.size || ourIpBytes.size != 4 || routerMacBytes.size != 6) {
            return DestMacResolution.Drop
        }
        val b0 = packet[dstIpOffset].toInt() and 0xFF
        val b1 = packet[dstIpOffset + 1].toInt() and 0xFF
        val b2 = packet[dstIpOffset + 2].toInt() and 0xFF
        val b3 = packet[dstIpOffset + 3].toInt() and 0xFF
        val dstKey = (b0 shl 24) or (b1 shl 16) or (b2 shl 8) or b3
        val ourKey = ipv4ToKey(ourIpBytes)

        if (dstKey == 0 || b0 == 127 || dstKey == ourKey) {
            return DestMacResolution.Drop
        }
        if (dstKey == -1) {
            return DestMacResolution.Resolved(BROADCAST_MAC)
        }
        if ((b0 and 0xF0) == 0xE0) {
            val mcastMac = byteArrayOf(
                0x01,
                0x00,
                0x5E,
                (b1 and 0x7F).toByte(),
                b2.toByte(),
                b3.toByte(),
            )
            return DestMacResolution.Resolved(mcastMac)
        }
        if (routerIpBytes != null && routerIpBytes.size == 4 && dstKey == ipv4ToKey(routerIpBytes)) {
            return DestMacResolution.Resolved(routerMacBytes)
        }
        val maskBytes = if (subnetMaskBytes != null && subnetMaskBytes.size == 4) {
            subnetMaskBytes
        } else {
            byteArrayOf(-1, -1, -1, 0)
        }
        val maskInt = ipv4ToKey(maskBytes)
        if ((dstKey and maskInt) == (ourKey and maskInt)) {
            val hostBitsMask = maskInt.inv()
            if (hostBitsMask != 0 && (dstKey and hostBitsMask) == hostBitsMask) {
                return DestMacResolution.Resolved(BROADCAST_MAC)
            }
            val cachedMac = arpCacheLookup(dstKey)
            return if (cachedMac != null) {
                DestMacResolution.Resolved(cachedMac)
            } else {
                DestMacResolution.NeedArp(dstKey, packet.copyOfRange(dstIpOffset, dstIpOffset + 4))
            }
        }
        return DestMacResolution.Resolved(routerMacBytes)
    }

    fun resolveIpv4DestMac(
        dstIpBytes: ByteArray,
        ourIpBytes: ByteArray,
        subnetMaskBytes: ByteArray?,
        routerIpBytes: ByteArray?,
        routerMacBytes: ByteArray,
        arpCacheLookup: (Int) -> ByteArray?,
    ): DestMacResolution {
        if (dstIpBytes.size != 4 || ourIpBytes.size != 4 || routerMacBytes.size != 6) {
            return DestMacResolution.Drop
        }
        val dstKey = ipv4ToKey(dstIpBytes)
        val ourKey = ipv4ToKey(ourIpBytes)
        val firstOctet = dstIpBytes[0].toInt() and 0xFF

        if (dstKey == 0 || firstOctet == 127 || dstKey == ourKey) {
            return DestMacResolution.Drop
        }
        if (dstKey == -1) {
            return DestMacResolution.Resolved(BROADCAST_MAC)
        }
        // RFC 1112 IPv4 multicast 224.0.0.0/4 -> 01:00:5E + low 23 bits of IPv4 dst
        if ((firstOctet and 0xF0) == 0xE0) {
            val mcastMac = byteArrayOf(
                0x01,
                0x00,
                0x5E,
                (dstIpBytes[1].toInt() and 0x7F).toByte(),
                dstIpBytes[2],
                dstIpBytes[3],
            )
            return DestMacResolution.Resolved(mcastMac)
        }

        if (routerIpBytes != null && routerIpBytes.size == 4 && dstKey == ipv4ToKey(routerIpBytes)) {
            return DestMacResolution.Resolved(routerMacBytes)
        }

        val maskBytes = if (subnetMaskBytes != null && subnetMaskBytes.size == 4) {
            subnetMaskBytes
        } else {
            byteArrayOf(-1, -1, -1, 0)
        }
        val maskInt = ipv4ToKey(maskBytes)
        if ((dstKey and maskInt) == (ourKey and maskInt)) {
            val hostBitsMask = maskInt.inv()
            if (hostBitsMask != 0 && (dstKey and hostBitsMask) == hostBitsMask) {
                return DestMacResolution.Resolved(BROADCAST_MAC)
            }
            val cachedMac = arpCacheLookup(dstKey)
            return if (cachedMac != null) {
                DestMacResolution.Resolved(cachedMac)
            } else {
                DestMacResolution.NeedArp(dstKey, dstIpBytes.copyOf())
            }
        }

        return DestMacResolution.Resolved(routerMacBytes)
    }

    /**
     * Wraps a raw IPv4 packet inside an 802.11 ToDS Data MPDU.
     * When [protectedBit] is true, sets FC=0x4108 (Protected=1, no IV slot; HW inserts CCMP).
     * When [protectedBit] is false (Open Wi-Fi), sets FC=0x0108 (Protected=0).
     */
    fun buildProtectedIpv4DataMpdu(
        apBssid: ByteArray,
        chipMac: ByteArray,
        dstMac: ByteArray,
        rawIpv4Packet: ByteArray,
        packetLen: Int = rawIpv4Packet.size,
        protectedBit: Boolean = true,
        qosTid: Int? = null,
    ): ByteArray {
        require(apBssid.size == 6) { "apBssid must be 6 bytes" }
        require(chipMac.size == 6) { "chipMac must be 6 bytes" }
        require(dstMac.size == 6) { "dstMac must be 6 bytes" }
        require(packetLen in MIN_IPV4_HDR_LEN..rawIpv4Packet.size) { "invalid IPv4 packet length" }

        val isQos = qosTid != null
        val fc = when {
            isQos && protectedBit -> 0x4188
            isQos && !protectedBit -> 0x0188
            !isQos && protectedBit -> Mt7601uWpa2CompleteFrames.FC_DATA_TODS_PROTECTED
            else -> Mt7601uWpa2CompleteFrames.FC_DATA_TODS
        }
        val macHdrLen = if (isQos) 26 else 24
        val llcLen = Mt7601uDhcpFrames.LLC_SNAP_IPV4.size
        val mpdu = ByteArray(macHdrLen + llcLen + packetLen)
        mpdu[0] = (fc and 0xFF).toByte()
        mpdu[1] = ((fc ushr 8) and 0xFF).toByte()
        mpdu[2] = 0x00
        mpdu[3] = 0x00
        apBssid.copyInto(mpdu, destinationOffset = 4)   // A1 = BSSID
        chipMac.copyInto(mpdu, destinationOffset = 10)  // A2 = our STA MAC
        dstMac.copyInto(mpdu, destinationOffset = 16)   // A3 = dest / gateway MAC
        mpdu[22] = 0x00
        mpdu[23] = 0x00
        if (isQos) {
            mpdu[24] = (qosTid!! and 0x07).toByte()
            mpdu[25] = 0x00
        }
        Mt7601uDhcpFrames.LLC_SNAP_IPV4.copyInto(mpdu, destinationOffset = macHdrLen)
        rawIpv4Packet.copyInto(mpdu, destinationOffset = macHdrLen + llcLen, startIndex = 0, endIndex = packetLen)
        return mpdu
    }

    data class Ipv4TransportMeta(
        val isDns: Boolean,
        val isQuicUdp443: Boolean,
        val isFragment: Boolean,
        val dontFragment: Boolean,
        val ipTotalLen: Int,
    )

    fun inspectIpv4TransportMeta(
        packet: ByteArray,
        offset: Int = 0,
        len: Int = packet.size - offset,
    ): Ipv4TransportMeta {
        if (offset < 0 || len < MIN_IPV4_HDR_LEN || offset + len > packet.size) {
            return Ipv4TransportMeta(false, false, false, false, len.coerceAtLeast(0))
        }
        val ver = (packet[offset].toInt() ushr 4) and 0x0F
        if (ver != 4) return Ipv4TransportMeta(false, false, false, false, len)
        val ihl = (packet[offset].toInt() and 0x0F) * 4
        if (ihl < MIN_IPV4_HDR_LEN || ihl > len) return Ipv4TransportMeta(false, false, false, false, len)

        val ipTotalLen = ((packet[offset + 2].toInt() and 0xFF) shl 8) or (packet[offset + 3].toInt() and 0xFF)
        val flagsFrag = ((packet[offset + 6].toInt() and 0xFF) shl 8) or (packet[offset + 7].toInt() and 0xFF)
        val dontFragment = (flagsFrag and 0x4000) != 0
        val moreFragments = (flagsFrag and 0x2000) != 0
        val fragOffset = flagsFrag and 0x1FFF
        val isFragment = moreFragments || fragOffset != 0
        val proto = packet[offset + 9].toInt() and 0xFF

        if (fragOffset != 0) {
            return Ipv4TransportMeta(false, false, isFragment = true, dontFragment = dontFragment, ipTotalLen = ipTotalLen)
        }
        var isDns = false
        var isQuic = false
        if (proto == 17 && len >= ihl + 8) {
            val udpOff = offset + ihl
            val srcPort = ((packet[udpOff].toInt() and 0xFF) shl 8) or (packet[udpOff + 1].toInt() and 0xFF)
            val dstPort = ((packet[udpOff + 2].toInt() and 0xFF) shl 8) or (packet[udpOff + 3].toInt() and 0xFF)
            isDns = srcPort == 53 || dstPort == 53
            isQuic = srcPort == 443 || dstPort == 443
        } else if (proto == 6 && len >= ihl + 20) {
            val tcpOff = offset + ihl
            val srcPort = ((packet[tcpOff].toInt() and 0xFF) shl 8) or (packet[tcpOff + 1].toInt() and 0xFF)
            val dstPort = ((packet[tcpOff + 2].toInt() and 0xFF) shl 8) or (packet[tcpOff + 3].toInt() and 0xFF)
            isDns = srcPort == 53 || dstPort == 53
        }
        return Ipv4TransportMeta(
            isDns = isDns,
            isQuicUdp443 = isQuic,
            isFragment = isFragment,
            dontFragment = dontFragment,
            ipTotalLen = ipTotalLen,
        )
    }

    /**
     * Clamps TCP Maximum Segment Size (Option Kind=2, Len=4) in-place on IPv4 TCP SYN / SYN-ACK packets
     * to [maxMss] (= effectiveMtu - 40) and updates the TCP checksum incrementally per RFC 1624.
     * Returns true if the MSS was lowered.
     */
    fun clampTcpMssInIpv4Packet(
        packet: ByteArray,
        offset: Int = 0,
        len: Int = packet.size - offset,
        maxMss: Int,
    ): Boolean {
        if (maxMss !in 64..1460) return false
        if (offset < 0 || len < MIN_IPV4_HDR_LEN + 24 || offset + len > packet.size) return false
        if (((packet[offset].toInt() ushr 4) and 0x0F) != 4) return false
        val ihl = (packet[offset].toInt() and 0x0F) * 4
        if (ihl < MIN_IPV4_HDR_LEN || len < ihl + 24) return false
        if ((packet[offset + 9].toInt() and 0xFF) != 6) return false
        val flagsFrag = ((packet[offset + 6].toInt() and 0xFF) shl 8) or (packet[offset + 7].toInt() and 0xFF)
        if ((flagsFrag and 0x1FFF) != 0) return false // non-initial fragment

        val tcpOff = offset + ihl
        val tcpHdrLen = ((packet[tcpOff + 12].toInt() ushr 4) and 0x0F) * 4
        if (tcpHdrLen < 24 || ihl + tcpHdrLen > len) return false
        val tcpFlags = packet[tcpOff + 13].toInt() and 0xFF
        if ((tcpFlags and 0x02) == 0) return false // SYN bit must be set

        val optEnd = tcpOff + tcpHdrLen
        var pos = tcpOff + 20
        while (pos < optEnd) {
            val kind = packet[pos].toInt() and 0xFF
            if (kind == 0) break // EOL
            if (kind == 1) { // NOP
                pos++
                continue
            }
            if (pos + 1 >= optEnd) break
            val optLen = packet[pos + 1].toInt() and 0xFF
            if (optLen < 2 || pos + optLen > optEnd) break
            if (kind == 2 && optLen == 4) {
                val origMss = ((packet[pos + 2].toInt() and 0xFF) shl 8) or (packet[pos + 3].toInt() and 0xFF)
                if (origMss > maxMss) {
                    packet[pos + 2] = ((maxMss ushr 8) and 0xFF).toByte()
                    packet[pos + 3] = (maxMss and 0xFF).toByte()
                    val oldCsum = ((packet[tcpOff + 16].toInt() and 0xFF) shl 8) or
                        (packet[tcpOff + 17].toInt() and 0xFF)
                    val newCsum = rfc1624UpdateChecksum16(oldCsum, origMss, maxMss)
                    packet[tcpOff + 16] = ((newCsum ushr 8) and 0xFF).toByte()
                    packet[tcpOff + 17] = (newCsum and 0xFF).toByte()
                    return true
                }
                return false
            }
            pos += optLen
        }
        return false
    }

    /**
     * Fragments an IPv4 packet (with DF=0) whose total length exceeds [mtu] into valid 8-byte-aligned
     * IPv4 fragments with recomputed IPv4 header checksums. Returns a single-element list if no fragmentation needed.
     */
    fun fragmentIpv4Packet(
        packet: ByteArray,
        offset: Int = 0,
        len: Int = packet.size - offset,
        mtu: Int,
    ): List<ByteArray> {
        if (offset < 0 || len < MIN_IPV4_HDR_LEN || offset + len > packet.size) return emptyList()
        val ihl = (packet[offset].toInt() and 0x0F) * 4
        if (ihl < MIN_IPV4_HDR_LEN || ihl >= len || mtu < ihl + 8) {
            return listOf(packet.copyOfRange(offset, offset + len))
        }
        if (len <= mtu) {
            return listOf(packet.copyOfRange(offset, offset + len))
        }
        val flagsFrag = ((packet[offset + 6].toInt() and 0xFF) shl 8) or (packet[offset + 7].toInt() and 0xFF)
        if ((flagsFrag and 0x4000) != 0) {
            return emptyList()
        }
        val origMoreFrags = (flagsFrag and 0x2000) != 0
        val origFragOffUnits = flagsFrag and 0x1FFF
        val maxPayloadPerFrag = ((mtu - ihl) and 7.inv()).coerceAtLeast(8)
        val payloadTotal = len - ihl
        val out = ArrayList<ByteArray>((payloadTotal / maxPayloadPerFrag) + 1)

        var sentPayload = 0
        while (sentPayload < payloadTotal) {
            val remaining = payloadTotal - sentPayload
            val chunkLen = if (remaining > maxPayloadPerFrag) maxPayloadPerFrag else remaining
            val isLastChunk = (sentPayload + chunkLen) >= payloadTotal
            val fragTotalLen = ihl + chunkLen
            val frag = ByteArray(fragTotalLen)
            System.arraycopy(packet, offset, frag, 0, ihl)
            System.arraycopy(packet, offset + ihl + sentPayload, frag, ihl, chunkLen)

            frag[2] = ((fragTotalLen ushr 8) and 0xFF).toByte()
            frag[3] = (fragTotalLen and 0xFF).toByte()

            val fragOffUnits = origFragOffUnits + (sentPayload ushr 3)
            val mfBit = if (!isLastChunk || origMoreFrags) 0x2000 else 0
            val newFlagsFrag = mfBit or (fragOffUnits and 0x1FFF)
            frag[6] = ((newFlagsFrag ushr 8) and 0xFF).toByte()
            frag[7] = (newFlagsFrag and 0xFF).toByte()

            frag[10] = 0
            frag[11] = 0
            val ipSum = computeInternetChecksum(frag, 0, ihl)
            frag[10] = ((ipSum ushr 8) and 0xFF).toByte()
            frag[11] = (ipSum and 0xFF).toByte()
            out += frag
            sentPayload += chunkLen
        }
        return out
    }

    /**
     * Synthesizes an ICMP Type 3 Code 4 (Fragmentation Needed & DF set) packet directed back to
     * the original source IP so Android's TCP/QUIC stack lowers Path MTU cleanly.
     */
    fun buildIcmpFragNeededPacket(
        originalIpv4Packet: ByteArray,
        offset: Int = 0,
        len: Int = originalIpv4Packet.size - offset,
        nextHopMtu: Int,
    ): ByteArray? {
        if (offset < 0 || len < MIN_IPV4_HDR_LEN || offset + len > originalIpv4Packet.size) return null
        if (((originalIpv4Packet[offset].toInt() ushr 4) and 0x0F) != 4) return null
        val origIhl = (originalIpv4Packet[offset].toInt() and 0x0F) * 4
        if (origIhl < MIN_IPV4_HDR_LEN || origIhl > len) return null

        val quotedLen = minOf(len, origIhl + 8)
        val totalLen = 20 + 8 + quotedLen
        val icmp = ByteArray(totalLen)
        // IPv4 header
        icmp[0] = 0x45
        icmp[1] = 0x00
        icmp[2] = ((totalLen ushr 8) and 0xFF).toByte()
        icmp[3] = (totalLen and 0xFF).toByte()
        icmp[4] = 0x00
        icmp[5] = 0x01
        icmp[6] = 0x00
        icmp[7] = 0x00
        icmp[8] = 64 // TTL
        icmp[9] = 1  // ICMP
        // Swap dst -> src (or router-like responder) and original src -> dst so Android TUN delivers to socket
        System.arraycopy(originalIpv4Packet, offset + 16, icmp, 12, 4)
        System.arraycopy(originalIpv4Packet, offset + 12, icmp, 16, 4)
        val ipSum = computeInternetChecksum(icmp, 0, 20)
        icmp[10] = ((ipSum ushr 8) and 0xFF).toByte()
        icmp[11] = (ipSum and 0xFF).toByte()

        // ICMP Type 3 Code 4 + Next-Hop MTU at bytes 6..7 of ICMP header
        icmp[20] = 3
        icmp[21] = 4
        icmp[26] = ((nextHopMtu ushr 8) and 0xFF).toByte()
        icmp[27] = (nextHopMtu and 0xFF).toByte()
        System.arraycopy(originalIpv4Packet, offset, icmp, 28, quotedLen)
        val icmpSum = computeInternetChecksum(icmp, 20, 8 + quotedLen)
        icmp[22] = ((icmpSum ushr 8) and 0xFF).toByte()
        icmp[23] = (icmpSum and 0xFF).toByte()
        return icmp
    }

    /**
     * Synthesizes an ICMP Type 3 Code 3 (Port Unreachable) packet directed back to the local socket
     * when optional QUIC (UDP port 443) fallback is enabled, so browsers fall back to TCP HTTPS immediately.
     */
    fun buildIcmpPortUnreachablePacket(
        originalIpv4Packet: ByteArray,
        offset: Int = 0,
        len: Int = originalIpv4Packet.size - offset,
    ): ByteArray? {
        if (offset < 0 || len < MIN_IPV4_HDR_LEN || offset + len > originalIpv4Packet.size) return null
        if (((originalIpv4Packet[offset].toInt() ushr 4) and 0x0F) != 4) return null
        val origIhl = (originalIpv4Packet[offset].toInt() and 0x0F) * 4
        if (origIhl < MIN_IPV4_HDR_LEN || origIhl > len) return null
        val flagsFrag = ((originalIpv4Packet[offset + 6].toInt() and 0xFF) shl 8) or (originalIpv4Packet[offset + 7].toInt() and 0xFF)
        if ((flagsFrag and 0x1FFF) != 0) return null
        val dst0 = originalIpv4Packet[offset + 16].toInt() and 0xFF
        val dstAll = ipv4ToKey(
            byteArrayOf(
                originalIpv4Packet[offset + 16],
                originalIpv4Packet[offset + 17],
                originalIpv4Packet[offset + 18],
                originalIpv4Packet[offset + 19],
            ),
        )
        if (dstAll == 0 || dstAll == -1 || (dst0 and 0xF0) == 0xE0) return null
        val origProto = originalIpv4Packet[offset + 9].toInt() and 0xFF
        if (origProto == 1 && len >= origIhl + 1) {
            val icmpType = originalIpv4Packet[offset + origIhl].toInt() and 0xFF
            if (icmpType == 3 || icmpType == 4 || icmpType == 5 || icmpType == 11 || icmpType == 12) return null
        }

        val quotedLen = minOf(len, origIhl + 8)
        val totalLen = 20 + 8 + quotedLen
        val icmp = ByteArray(totalLen)
        icmp[0] = 0x45
        icmp[1] = 0x00
        icmp[2] = ((totalLen ushr 8) and 0xFF).toByte()
        icmp[3] = (totalLen and 0xFF).toByte()
        icmp[4] = 0x00
        icmp[5] = 0x01
        icmp[6] = 0x00
        icmp[7] = 0x00
        icmp[8] = 64
        icmp[9] = 1 // ICMP
        System.arraycopy(originalIpv4Packet, offset + 16, icmp, 12, 4)
        System.arraycopy(originalIpv4Packet, offset + 12, icmp, 16, 4)
        val ipSum = computeInternetChecksum(icmp, 0, 20)
        icmp[10] = ((ipSum ushr 8) and 0xFF).toByte()
        icmp[11] = (ipSum and 0xFF).toByte()

        icmp[20] = 3 // Destination Unreachable
        icmp[21] = 3 // Port Unreachable
        System.arraycopy(originalIpv4Packet, offset, icmp, 28, quotedLen)
        val icmpSum = computeInternetChecksum(icmp, 20, 8 + quotedLen)
        icmp[22] = ((icmpSum ushr 8) and 0xFF).toByte()
        icmp[23] = (icmpSum and 0xFF).toByte()
        return icmp
    }

    fun isQuicUdp443Ipv4(
        packet: ByteArray,
        offset: Int = 0,
        len: Int = packet.size - offset,
    ): Boolean {
        if (offset < 0 || len < MIN_IPV4_HDR_LEN + 8 || offset + len > packet.size) return false
        if (((packet[offset].toInt() ushr 4) and 0x0F) != 4) return false
        val ihl = (packet[offset].toInt() and 0x0F) * 4
        if (ihl < MIN_IPV4_HDR_LEN || len < ihl + 8) return false
        if ((packet[offset + 9].toInt() and 0xFF) != 17) return false
        val flagsFrag = ((packet[offset + 6].toInt() and 0xFF) shl 8) or (packet[offset + 7].toInt() and 0xFF)
        if ((flagsFrag and 0x1FFF) != 0) return false
        val udpOff = offset + ihl
        val dstPort = ((packet[udpOff + 2].toInt() and 0xFF) shl 8) or (packet[udpOff + 3].toInt() and 0xFF)
        return dstPort == 443
    }

    private fun skipDnsName(pkt: ByteArray, start: Int, end: Int): Int {
        var pos = start
        var steps = 0
        while (pos < end && steps < 128) {
            steps++
            val labelLen = pkt[pos].toInt() and 0xFF
            when {
                labelLen == 0 -> return pos + 1
                (labelLen and 0xC0) == 0xC0 -> return if (pos + 2 <= end) pos + 2 else -1
                (labelLen and 0xC0) != 0 -> return -1
                else -> {
                    val next = pos + 1 + labelLen
                    if (next > end) return -1
                    pos = next
                }
            }
        }
        return -1
    }

    private fun expandDnsNameToWire(
        pkt: ByteArray,
        dnsStart: Int,
        dnsEnd: Int,
        startPos: Int,
    ): ByteArray? {
        val out = java.io.ByteArrayOutputStream(64)
        var pos = startPos
        var hops = 0
        var totalLabels = 0
        while (pos in dnsStart until dnsEnd && hops < 16 && totalLabels < 128) {
            val b = pkt[pos].toInt() and 0xFF
            if (b == 0) {
                out.write(0)
                return out.toByteArray()
            }
            if ((b and 0xC0) == 0xC0) {
                if (pos + 1 >= dnsEnd) return null
                val ptrOff = ((b and 0x3F) shl 8) or (pkt[pos + 1].toInt() and 0xFF)
                val target = dnsStart + ptrOff
                if (target !in dnsStart until dnsEnd || target == pos) return null
                pos = target
                hops++
            } else if ((b and 0xC0) == 0) {
                val endLabel = pos + 1 + b
                if (endLabel > dnsEnd || out.size() + 1 + b > 255) return null
                out.write(pkt, pos, 1 + b)
                pos = endLabel
                totalLabels++
            } else {
                return null
            }
        }
        return null
    }

    /**
     * Returns true when [packet] is an IPv4 UDP port-53 DNS query whose first Question asks for QTYPE=AAAA (28).
     */
    fun isDnsAaaaQueryIpv4(
        packet: ByteArray,
        offset: Int = 0,
        len: Int = packet.size - offset,
    ): Boolean {
        if (offset < 0 || len < MIN_IPV4_HDR_LEN + 8 + 12 || offset + len > packet.size) return false
        if (((packet[offset].toInt() ushr 4) and 0x0F) != 4) return false
        val ihl = (packet[offset].toInt() and 0x0F) * 4
        if (ihl < MIN_IPV4_HDR_LEN || len < ihl + 8 + 12) return false
        val ipTotalLen = (((packet[offset + 2].toInt() and 0xFF) shl 8) or (packet[offset + 3].toInt() and 0xFF)).coerceAtMost(len)
        if (ipTotalLen < ihl + 8 + 12) return false
        if ((packet[offset + 9].toInt() and 0xFF) != 17) return false
        val flagsFrag = ((packet[offset + 6].toInt() and 0xFF) shl 8) or (packet[offset + 7].toInt() and 0xFF)
        if ((flagsFrag and 0x1FFF) != 0) return false

        val udpOff = offset + ihl
        val dstPort = ((packet[udpOff + 2].toInt() and 0xFF) shl 8) or (packet[udpOff + 3].toInt() and 0xFF)
        if (dstPort != 53) return false

        val udpLen = ((packet[udpOff + 4].toInt() and 0xFF) shl 8) or (packet[udpOff + 5].toInt() and 0xFF)
        val ipEnd = offset + ipTotalLen
        val dnsOff = udpOff + 8
        val dnsEnd = if (udpLen >= 20) minOf(ipEnd, udpOff + udpLen) else ipEnd
        if (dnsEnd - dnsOff < 12) return false

        val flags = ((packet[dnsOff + 2].toInt() and 0xFF) shl 8) or (packet[dnsOff + 3].toInt() and 0xFF)
        if ((flags and 0x8000) != 0) return false // must be query (QR=0)
        val qdCount = ((packet[dnsOff + 4].toInt() and 0xFF) shl 8) or (packet[dnsOff + 5].toInt() and 0xFF)
        if (qdCount < 1) return false

        val qnameEnd = skipDnsName(packet, dnsOff + 12, dnsEnd)
        if (qnameEnd < 0 || qnameEnd + 4 > dnsEnd) return false
        val qType = ((packet[qnameEnd].toInt() and 0xFF) shl 8) or (packet[qnameEnd + 1].toInt() and 0xFF)
        return qType == 28
    }

    /**
     * Synthesizes an immediate empty IPv4/UDP DNS NOERROR (RCODE=0, ANCOUNT=0) reply for a DNS AAAA query
     * so Android resolves the IPv4 A record cleanly without stalling on IPv6 DNS or NXDOMAIN fallbacks.
     */
    fun buildEmptyDnsNoErrorReplyIpv4(
        queryPacket: ByteArray,
        offset: Int = 0,
        len: Int = queryPacket.size - offset,
    ): ByteArray? {
        if (!isDnsAaaaQueryIpv4(queryPacket, offset, len)) return null
        val ihl = (queryPacket[offset].toInt() and 0x0F) * 4
        val ipTotalLen = (((queryPacket[offset + 2].toInt() and 0xFF) shl 8) or (queryPacket[offset + 3].toInt() and 0xFF)).coerceAtMost(len)
        val udpOff = offset + ihl
        val udpLen = ((queryPacket[udpOff + 4].toInt() and 0xFF) shl 8) or (queryPacket[udpOff + 5].toInt() and 0xFF)
        val dnsOff = udpOff + 8
        val dnsEnd = if (udpLen >= 20) minOf(offset + ipTotalLen, udpOff + udpLen) else offset + ipTotalLen
        val qnameEnd = skipDnsName(queryPacket, dnsOff + 12, dnsEnd)
        if (qnameEnd < 0 || qnameEnd + 4 > dnsEnd) return null
        val questionBytesLen = (qnameEnd + 4) - (dnsOff + 12)

        val outDnsLen = 12 + questionBytesLen
        val outUdpLen = 8 + outDnsLen
        val outTotalLen = 20 + outUdpLen
        val reply = ByteArray(outTotalLen)

        // IPv4 header (swapped src/dst)
        reply[0] = 0x45
        reply[2] = ((outTotalLen ushr 8) and 0xFF).toByte()
        reply[3] = (outTotalLen and 0xFF).toByte()
        reply[4] = queryPacket[offset + 4]
        reply[5] = queryPacket[offset + 5]
        reply[8] = 64
        reply[9] = 17
        System.arraycopy(queryPacket, offset + 16, reply, 12, 4)
        System.arraycopy(queryPacket, offset + 12, reply, 16, 4)
        val ipSum = computeInternetChecksum(reply, 0, 20)
        reply[10] = ((ipSum ushr 8) and 0xFF).toByte()
        reply[11] = (ipSum and 0xFF).toByte()

        // UDP header (swapped ports)
        reply[20] = queryPacket[udpOff + 2]
        reply[21] = queryPacket[udpOff + 3]
        reply[22] = queryPacket[udpOff]
        reply[23] = queryPacket[udpOff + 1]
        reply[24] = ((outUdpLen ushr 8) and 0xFF).toByte()
        reply[25] = (outUdpLen and 0xFF).toByte()

        // DNS header: same TxID, QR=1, preserve RD, RA=1, RCODE=0, QDCOUNT=1, others=0
        val outDnsOff = 28
        reply[outDnsOff] = queryPacket[dnsOff]
        reply[outDnsOff + 1] = queryPacket[dnsOff + 1]
        val rdBit = (queryPacket[dnsOff + 2].toInt() and 0x01)
        reply[outDnsOff + 2] = (0x80 or rdBit).toByte()
        reply[outDnsOff + 3] = 0x80.toByte() // RA=1, RCODE=0
        reply[outDnsOff + 4] = 0x00
        reply[outDnsOff + 5] = 0x01 // QDCOUNT=1
        System.arraycopy(queryPacket, dnsOff + 12, reply, outDnsOff + 12, questionBytesLen)

        val udpCsum = computeIpv4UdpChecksum(reply, ipOff = 0, udpOff = 20, udpLen = outUdpLen)
        reply[26] = ((udpCsum ushr 8) and 0xFF).toByte()
        reply[27] = (udpCsum and 0xFF).toByte()
        return reply
    }

    /**
     * Strips AAAA (TYPE=28) resource records from the Answer section of an IPv4/UDP DNS response packet,
     * expanding compressed owner/target names cleanly and recomputing IPv4 + UDP checksums.
     * Returns null when the packet is not a DNS response with AAAA answer RRs.
     */
    fun stripDnsAaaaAnswersInIpv4(
        packet: ByteArray,
        offset: Int = 0,
        len: Int = packet.size - offset,
    ): ByteArray? {
        if (offset < 0 || len < MIN_IPV4_HDR_LEN + 8 + 12 || offset + len > packet.size) return null
        if (((packet[offset].toInt() ushr 4) and 0x0F) != 4) return null
        val ihl = (packet[offset].toInt() and 0x0F) * 4
        if (ihl < MIN_IPV4_HDR_LEN || len < ihl + 8 + 12) return null
        val ipTotalLen = (((packet[offset + 2].toInt() and 0xFF) shl 8) or (packet[offset + 3].toInt() and 0xFF)).coerceAtMost(len)
        if (ipTotalLen < ihl + 8 + 12) return null
        if ((packet[offset + 9].toInt() and 0xFF) != 17) return null
        val flagsFrag = ((packet[offset + 6].toInt() and 0xFF) shl 8) or (packet[offset + 7].toInt() and 0xFF)
        if ((flagsFrag and 0x1FFF) != 0) return null

        val udpOff = offset + ihl
        val srcPort = ((packet[udpOff].toInt() and 0xFF) shl 8) or (packet[udpOff + 1].toInt() and 0xFF)
        if (srcPort != 53) return null
        val udpLen = ((packet[udpOff + 4].toInt() and 0xFF) shl 8) or (packet[udpOff + 5].toInt() and 0xFF)
        val ipEnd = offset + ipTotalLen
        val dnsOff = udpOff + 8
        val dnsEnd = if (udpLen >= 20) minOf(ipEnd, udpOff + udpLen) else ipEnd
        if (dnsEnd - dnsOff < 12) return null

        val dnsFlags = ((packet[dnsOff + 2].toInt() and 0xFF) shl 8) or (packet[dnsOff + 3].toInt() and 0xFF)
        if ((dnsFlags and 0x8000) == 0) return null // must be response
        val qdCount = ((packet[dnsOff + 4].toInt() and 0xFF) shl 8) or (packet[dnsOff + 5].toInt() and 0xFF)
        val anCount = ((packet[dnsOff + 6].toInt() and 0xFF) shl 8) or (packet[dnsOff + 7].toInt() and 0xFF)
        val nsCount = ((packet[dnsOff + 8].toInt() and 0xFF) shl 8) or (packet[dnsOff + 9].toInt() and 0xFF)
        val arCount = ((packet[dnsOff + 10].toInt() and 0xFF) shl 8) or (packet[dnsOff + 11].toInt() and 0xFF)
        if (anCount <= 0) return null

        var cursor = dnsOff + 12
        for (q in 0 until qdCount) {
            val qEnd = skipDnsName(packet, cursor, dnsEnd)
            if (qEnd < 0 || qEnd + 4 > dnsEnd) return null
            cursor = qEnd + 4
        }
        val questionsEnd = cursor

        val keptRrs = java.io.ByteArrayOutputStream((dnsEnd - questionsEnd).coerceAtLeast(32))
        var hasAaaaAnswer = false
        var newAnCount = 0
        var newNsCount = 0
        var newArCount = 0

        fun writeRewrittenRr(rrNameStart: Int, afterName: Int, type: Int, rdataLen: Int, keep: Boolean): Int {
            val rdataStart = afterName + 10
            val rrEnd = rdataStart + rdataLen
            if (!keep) return rrEnd
            val expandedOwner = expandDnsNameToWire(packet, dnsOff, dnsEnd, rrNameStart) ?: return -1
            val expandedTarget = if ((type == 2 || type == 5 || type == 12) && rdataLen > 0) {
                expandDnsNameToWire(packet, dnsOff, dnsEnd, rdataStart) ?: return -1
            } else {
                null
            }
            keptRrs.write(expandedOwner)
            // TYPE (2), CLASS (2), TTL (4)
            keptRrs.write(packet, afterName, 8)
            if (expandedTarget != null) {
                val len = expandedTarget.size
                keptRrs.write((len ushr 8) and 0xFF)
                keptRrs.write(len and 0xFF)
                keptRrs.write(expandedTarget)
            } else {
                keptRrs.write(packet, afterName + 8, 2)
                if (rdataLen > 0) {
                    keptRrs.write(packet, rdataStart, rdataLen)
                }
            }
            return rrEnd
        }

        val totalRrs = anCount + nsCount + arCount
        for (idx in 0 until totalRrs) {
            if (cursor >= dnsEnd) break
            val rrNameStart = cursor
            val afterName = skipDnsName(packet, rrNameStart, dnsEnd)
            if (afterName < 0 || afterName + 10 > dnsEnd) {
                return if (hasAaaaAnswer) null else null
            }
            val rrType = ((packet[afterName].toInt() and 0xFF) shl 8) or (packet[afterName + 1].toInt() and 0xFF)
            val rdLen = ((packet[afterName + 8].toInt() and 0xFF) shl 8) or (packet[afterName + 9].toInt() and 0xFF)
            if (afterName + 10 + rdLen > dnsEnd) return null

            val isAnswerSection = idx < anCount
            val isAuthoritySection = idx in anCount until (anCount + nsCount)
            val isAaaa = rrType == 28 && isAnswerSection
            if (isAaaa) hasAaaaAnswer = true

            val nextCursor = writeRewrittenRr(
                rrNameStart = rrNameStart,
                afterName = afterName,
                type = rrType,
                rdataLen = rdLen,
                keep = !isAaaa,
            )
            if (nextCursor < 0) return null
            if (!isAaaa) {
                when {
                    isAnswerSection -> newAnCount++
                    isAuthoritySection -> newNsCount++
                    else -> newArCount++
                }
            }
            cursor = nextCursor
        }

        if (!hasAaaaAnswer) return null

        val keptTail = keptRrs.toByteArray()
        val questionBytesLen = questionsEnd - (dnsOff + 12)
        val outDnsLen = 12 + questionBytesLen + keptTail.size
        val outUdpLen = 8 + outDnsLen
        val outTotalLen = ihl + outUdpLen
        val out = ByteArray(outTotalLen)

        System.arraycopy(packet, offset, out, 0, ihl)
        out[2] = ((outTotalLen ushr 8) and 0xFF).toByte()
        out[3] = (outTotalLen and 0xFF).toByte()
        out[10] = 0
        out[11] = 0
        val ipSum = computeInternetChecksum(out, 0, ihl)
        out[10] = ((ipSum ushr 8) and 0xFF).toByte()
        out[11] = (ipSum and 0xFF).toByte()

        val outUdpOff = ihl
        System.arraycopy(packet, udpOff, out, outUdpOff, 4)
        out[outUdpOff + 4] = ((outUdpLen ushr 8) and 0xFF).toByte()
        out[outUdpOff + 5] = (outUdpLen and 0xFF).toByte()
        out[outUdpOff + 6] = 0
        out[outUdpOff + 7] = 0

        val outDnsOff = outUdpOff + 8
        System.arraycopy(packet, dnsOff, out, outDnsOff, 12 + questionBytesLen)
        out[outDnsOff + 6] = ((newAnCount ushr 8) and 0xFF).toByte()
        out[outDnsOff + 7] = (newAnCount and 0xFF).toByte()
        out[outDnsOff + 8] = ((newNsCount ushr 8) and 0xFF).toByte()
        out[outDnsOff + 9] = (newNsCount and 0xFF).toByte()
        out[outDnsOff + 10] = ((newArCount ushr 8) and 0xFF).toByte()
        out[outDnsOff + 11] = (newArCount and 0xFF).toByte()
        if (keptTail.isNotEmpty()) {
            System.arraycopy(keptTail, 0, out, outDnsOff + 12 + questionBytesLen, keptTail.size)
        }

        val udpCsum = computeIpv4UdpChecksum(out, ipOff = 0, udpOff = outUdpOff, udpLen = outUdpLen)
        out[outUdpOff + 6] = ((udpCsum ushr 8) and 0xFF).toByte()
        out[outUdpOff + 7] = (udpCsum and 0xFF).toByte()
        return out
    }

    fun computeIpv4UdpChecksum(pkt: ByteArray, ipOff: Int, udpOff: Int, udpLen: Int): Int {
        var sum = 0
        for (i in 0 until 4 step 2) {
            sum += ((pkt[ipOff + 12 + i].toInt() and 0xFF) shl 8) or (pkt[ipOff + 13 + i].toInt() and 0xFF)
            sum += ((pkt[ipOff + 16 + i].toInt() and 0xFF) shl 8) or (pkt[ipOff + 17 + i].toInt() and 0xFF)
        }
        sum += 17 // UDP proto
        sum += udpLen
        pkt[udpOff + 6] = 0
        pkt[udpOff + 7] = 0
        var p = udpOff
        val end = udpOff + udpLen
        while (p + 1 < end) {
            sum += ((pkt[p].toInt() and 0xFF) shl 8) or (pkt[p + 1].toInt() and 0xFF)
            if ((sum and 0xFFFF0000.toInt()) != 0) {
                sum = (sum and 0xFFFF) + (sum ushr 16)
            }
            p += 2
        }
        if (p < end) {
            sum += (pkt[p].toInt() and 0xFF) shl 8
        }
        while ((sum ushr 16) != 0) {
            sum = (sum and 0xFFFF) + (sum ushr 16)
        }
        val csum = sum.inv() and 0xFFFF
        return if (csum == 0) 0xFFFF else csum
    }

    private fun rfc1624UpdateChecksum16(oldChecksum: Int, oldWord: Int, newWord: Int): Int {
        var sum = (oldChecksum.inv() and 0xFFFF) + (oldWord.inv() and 0xFFFF) + (newWord and 0xFFFF)
        while ((sum ushr 16) != 0) {
            sum = (sum and 0xFFFF) + (sum ushr 16)
        }
        return sum.inv() and 0xFFFF
    }

    fun computeInternetChecksum(buf: ByteArray, offset: Int, len: Int): Int {
        var sum = 0
        var i = offset
        val end = offset + len
        while (i + 1 < end) {
            sum += ((buf[i].toInt() and 0xFF) shl 8) or (buf[i + 1].toInt() and 0xFF)
            if ((sum and 0xFFFF0000.toInt()) != 0) {
                sum = (sum and 0xFFFF) + (sum ushr 16)
            }
            i += 2
        }
        if (i < end) {
            sum += (buf[i].toInt() and 0xFF) shl 8
        }
        while ((sum ushr 16) != 0) {
            sum = (sum and 0xFFFF) + (sum ushr 16)
        }
        return sum.inv() and 0xFFFF
    }

    enum class TxPacketPriority {
        TCP_ACK,
        SMALL_CONTROL,
        NORMAL,
    }

    private const val SMALL_PACKET_THRESHOLD_BYTES = 160
    private const val TCP_ACK_MAX_PAYLOAD_BYTES = 64

    /**
     * Classifies a raw IPv4 packet for TX prioritization:
     * - TCP_ACK: IPv4 TCP packet with ACK flag set and small/zero payload (<= 64 B) — highest priority, never dropped for bulk traffic.
     * - SMALL_CONTROL: ICMP, DNS (UDP port 53), or small control packets <= 160 B.
     * - NORMAL: Larger bulk data packets.
     */
    fun classifyIpv4PacketPriority(
        packet: ByteArray,
        offset: Int = 0,
        len: Int = packet.size - offset,
    ): TxPacketPriority {
        if (offset < 0 || len < MIN_IPV4_HDR_LEN || offset + len > packet.size) {
            return TxPacketPriority.SMALL_CONTROL
        }
        val ver = (packet[offset].toInt() ushr 4) and 0x0F
        if (ver != 4) return TxPacketPriority.SMALL_CONTROL
        val ihl = (packet[offset].toInt() and 0x0F) * 4
        if (ihl < MIN_IPV4_HDR_LEN || ihl > len) return TxPacketPriority.SMALL_CONTROL

        val proto = packet[offset + 9].toInt() and 0xFF
        if (proto == 6 && len >= ihl + 20) { // TCP
            val tcpOff = offset + ihl
            val srcPort = ((packet[tcpOff].toInt() and 0xFF) shl 8) or (packet[tcpOff + 1].toInt() and 0xFF)
            val dstPort = ((packet[tcpOff + 2].toInt() and 0xFF) shl 8) or (packet[tcpOff + 3].toInt() and 0xFF)
            if (srcPort == 53 || dstPort == 53 || srcPort == 853 || dstPort == 853) {
                return TxPacketPriority.SMALL_CONTROL
            }
            val tcpHdrLen = ((packet[tcpOff + 12].toInt() ushr 4) and 0x0F) * 4
            val flags = packet[tcpOff + 13].toInt() and 0xFF
            val payloadLen = (len - ihl - tcpHdrLen).coerceAtLeast(0)
            val isAck = (flags and 0x10) != 0
            val isSynOrFinOrRst = (flags and 0x07) != 0
            if ((isAck && payloadLen <= TCP_ACK_MAX_PAYLOAD_BYTES) || (isSynOrFinOrRst && payloadLen <= TCP_ACK_MAX_PAYLOAD_BYTES)) {
                return TxPacketPriority.TCP_ACK
            }
        }
        if (proto == 1) { // ICMP
            return TxPacketPriority.SMALL_CONTROL
        }
        if (proto == 17 && len >= ihl + 8) { // UDP
            val udpOff = offset + ihl
            val srcPort = ((packet[udpOff].toInt() and 0xFF) shl 8) or (packet[udpOff + 1].toInt() and 0xFF)
            val dstPort = ((packet[udpOff + 2].toInt() and 0xFF) shl 8) or (packet[udpOff + 3].toInt() and 0xFF)
            if (srcPort == 53 || dstPort == 53) {
                return TxPacketPriority.SMALL_CONTROL
            }
        }
        return if (len <= SMALL_PACKET_THRESHOLD_BYTES) {
            TxPacketPriority.SMALL_CONTROL
        } else {
            TxPacketPriority.NORMAL
        }
    }

    /**
     * Classifies an 802.11 Data MPDU (24B/26B QoS MAC header + 8B LLC/SNAP + payload).
     */
    fun classifyProtectedMpduPriority(mpdu: ByteArray): TxPacketPriority {
        if (mpdu.size < 32) return TxPacketPriority.SMALL_CONTROL
        val macHdrLen = if ((mpdu[0].toInt() and 0x80) != 0) 26 else 24
        if (mpdu.size < macHdrLen + 8) return TxPacketPriority.SMALL_CONTROL
        val etherType = ((mpdu[macHdrLen + 6].toInt() and 0xFF) shl 8) or (mpdu[macHdrLen + 7].toInt() and 0xFF)
        if (etherType == 0x0806 || etherType == 0x888E) { // ARP or EAPOL
            return TxPacketPriority.TCP_ACK
        }
        if (etherType == 0x0800) {
            return classifyIpv4PacketPriority(mpdu, offset = macHdrLen + 8, len = mpdu.size - (macHdrLen + 8))
        }
        return if (mpdu.size <= macHdrLen + 8 + SMALL_PACKET_THRESHOLD_BYTES) {
            TxPacketPriority.SMALL_CONTROL
        } else {
            TxPacketPriority.NORMAL
        }
    }

    /**
     * Returns true if an IPv4 packet is a TCP ACK/SYN/FIN/RST control packet, DNS query/response (port 53 UDP/TCP),
     * Private DNS DoT (port 853 TCP), or ICMP message that should never be dropped under bulk queue pressure.
     */
    fun isCriticalNonDroppableIpv4(
        packet: ByteArray,
        offset: Int = 0,
        len: Int = packet.size - offset,
    ): Boolean {
        if (offset < 0 || len < MIN_IPV4_HDR_LEN || offset + len > packet.size) return false
        val ver = (packet[offset].toInt() ushr 4) and 0x0F
        if (ver != 4) return false
        val ihl = (packet[offset].toInt() and 0x0F) * 4
        if (ihl < MIN_IPV4_HDR_LEN || ihl > len) return false

        val proto = packet[offset + 9].toInt() and 0xFF
        if (proto == 1) return true // ICMP
        if (proto == 17 && len >= ihl + 8) { // UDP DNS
            val udpOff = offset + ihl
            val srcPort = ((packet[udpOff].toInt() and 0xFF) shl 8) or (packet[udpOff + 1].toInt() and 0xFF)
            val dstPort = ((packet[udpOff + 2].toInt() and 0xFF) shl 8) or (packet[udpOff + 3].toInt() and 0xFF)
            return srcPort == 53 || dstPort == 53
        }
        if (proto == 6 && len >= ihl + 20) { // TCP ACK / SYN / FIN / RST or TCP DNS / DoT
            val tcpOff = offset + ihl
            val srcPort = ((packet[tcpOff].toInt() and 0xFF) shl 8) or (packet[tcpOff + 1].toInt() and 0xFF)
            val dstPort = ((packet[tcpOff + 2].toInt() and 0xFF) shl 8) or (packet[tcpOff + 3].toInt() and 0xFF)
            if (srcPort == 53 || dstPort == 53 || srcPort == 853 || dstPort == 853) return true
            val tcpHdrLen = ((packet[tcpOff + 12].toInt() ushr 4) and 0x0F) * 4
            val flags = packet[tcpOff + 13].toInt() and 0xFF
            val payloadLen = (len - ihl - tcpHdrLen).coerceAtLeast(0)
            val isAck = (flags and 0x10) != 0
            val isSynOrFinOrRst = (flags and 0x07) != 0
            return (isAck && payloadLen <= TCP_ACK_MAX_PAYLOAD_BYTES) ||
                (isSynOrFinOrRst && payloadLen <= TCP_ACK_MAX_PAYLOAD_BYTES)
        }
        return false
    }

    /**
     * Returns true if an 802.11 Data MPDU belongs to urgent low-latency traffic (AC_VO):
     * TCP ACKs, DNS (port 53), DoT (port 853), ARP, EAPOL, or ICMP.
     */
    fun isCriticalNonDroppableMpdu(mpdu: ByteArray): Boolean {
        if (mpdu.size < 32) return true
        val macHdrLen = if ((mpdu[0].toInt() and 0x80) != 0) 26 else 24
        if (mpdu.size < macHdrLen + 8) return true
        val etherType = ((mpdu[macHdrLen + 6].toInt() and 0xFF) shl 8) or (mpdu[macHdrLen + 7].toInt() and 0xFF)
        if (etherType == 0x0806 || etherType == 0x888E) return true
        if (etherType == 0x0800) return isCriticalNonDroppableIpv4(mpdu, offset = macHdrLen + 8, len = mpdu.size - (macHdrLen + 8))
        return false
    }

    /**
     * Thread-safe priority-aware bounded TX queue.
     *
     * Drains TCP_ACK -> SMALL_CONTROL -> NORMAL.
     * On overflow at [capacity]:
     * - Evicts oldest NORMAL (large) packet first so ACKs/DNS/small packets are preserved.
     * - If NORMAL is empty and incoming is TCP_ACK (or protected), evicts oldest non-protected SMALL_CONTROL packet.
     * - If [isProtected] marks incoming item as critical (e.g., TCP ACK or DNS) and all queued items are critical,
     *   permits bounded [criticalOverflowSlack] so ACKs and DNS are preserved instead of being dropped.
     */
    class PrioritizedTxQueue<T>(
        val capacity: Int = 512,
        private val onEvict: ((T) -> Unit)? = null,
        private val isProtected: ((T) -> Boolean)? = null,
        private val criticalOverflowSlack: Int = 32,
    ) {
        private val lock = java.util.concurrent.locks.ReentrantLock()
        private val notEmpty = lock.newCondition()
        private val ackQueue = ArrayDeque<T>()
        private val smallQueue = ArrayDeque<T>()
        private val normalQueue = ArrayDeque<T>()

        fun offer(item: T, priority: TxPacketPriority): OfferOutcome {
            lock.lock()
            try {
                var evictedLarge = false
                val total = ackQueue.size + smallQueue.size + normalQueue.size
                val itemProtected = isProtected?.invoke(item) == true
                if (total >= capacity) {
                    when {
                        normalQueue.isNotEmpty() -> {
                            val dropped = normalQueue.removeFirst()
                            onEvict?.invoke(dropped)
                            evictedLarge = true
                        }
                        (priority == TxPacketPriority.TCP_ACK || itemProtected) && smallQueue.isNotEmpty() -> {
                            val evictIdx = if (isProtected != null) {
                                smallQueue.indexOfFirst { !isProtected.invoke(it) }
                            } else {
                                0
                            }
                            if (evictIdx >= 0) {
                                val dropped = removeAt(smallQueue, evictIdx)
                                onEvict?.invoke(dropped)
                                evictedLarge = true
                            } else if (itemProtected && total < capacity + criticalOverflowSlack) {
                                // Admit critical ACK/DNS into bounded slack instead of dropping
                            } else {
                                return OfferOutcome(accepted = false, evictedOldest = false, newDepth = total)
                            }
                        }
                        itemProtected && total < capacity + criticalOverflowSlack -> {
                            // Admit critical ACK/DNS into bounded slack instead of dropping
                        }
                        else -> {
                            return OfferOutcome(accepted = false, evictedOldest = false, newDepth = total)
                        }
                    }
                }
                when (priority) {
                    TxPacketPriority.TCP_ACK -> ackQueue.addLast(item)
                    TxPacketPriority.SMALL_CONTROL -> smallQueue.addLast(item)
                    TxPacketPriority.NORMAL -> normalQueue.addLast(item)
                }
                val newTotal = ackQueue.size + smallQueue.size + normalQueue.size
                notEmpty.signal()
                return OfferOutcome(accepted = true, evictedOldest = evictedLarge, newDepth = newTotal)
            } finally {
                lock.unlock()
            }
        }

        private fun removeAt(deque: ArrayDeque<T>, index: Int): T {
            if (index == 0) return deque.removeFirst()
            val it = deque.iterator()
            var idx = 0
            while (it.hasNext()) {
                val cur = it.next()
                if (idx == index) {
                    it.remove()
                    return cur
                }
                idx++
            }
            return deque.removeFirst()
        }

        fun poll(timeoutMs: Long): T? {
            var remainingNs = java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(0L))
            lock.lock()
            try {
                while (ackQueue.isEmpty() && smallQueue.isEmpty() && normalQueue.isEmpty()) {
                    if (remainingNs <= 0L) return null
                    remainingNs = notEmpty.awaitNanos(remainingNs)
                }
                return popHighestPriorityLocked()
            } finally {
                lock.unlock()
            }
        }

        fun pollImmediate(): T? {
            lock.lock()
            try {
                return popHighestPriorityLocked()
            } finally {
                lock.unlock()
            }
        }

        fun drainUpTo(maxItems: Int, dest: MutableList<T>): Int {
            lock.lock()
            try {
                var count = 0
                while (count < maxItems) {
                    val next = popHighestPriorityLocked() ?: break
                    dest.add(next)
                    count++
                }
                return count
            } finally {
                lock.unlock()
            }
        }

        fun drainWhileFits(
            maxAdditionalItems: Int,
            remainingSegmentBudget: Int,
            segmentSizeOf: (T) -> Int,
            dest: MutableList<T>,
        ): Int {
            if (maxAdditionalItems <= 0 || remainingSegmentBudget <= 0) return 0
            lock.lock()
            try {
                var budget = remainingSegmentBudget
                var count = 0
                while (count < maxAdditionalItems) {
                    val next = peekHighestPriorityLocked() ?: break
                    val segSize = segmentSizeOf(next)
                    if (segSize <= 0 || segSize > budget) break
                    popHighestPriorityLocked()
                    dest.add(next)
                    budget -= segSize
                    count++
                }
                return count
            } finally {
                lock.unlock()
            }
        }

        fun size(): Int {
            lock.lock()
            try {
                return ackQueue.size + smallQueue.size + normalQueue.size
            } finally {
                lock.unlock()
            }
        }

        fun clearAndCollect(): List<T> {
            lock.lock()
            try {
                val all = ArrayList<T>(ackQueue.size + smallQueue.size + normalQueue.size)
                all.addAll(ackQueue)
                all.addAll(smallQueue)
                all.addAll(normalQueue)
                ackQueue.clear()
                smallQueue.clear()
                normalQueue.clear()
                return all
            } finally {
                lock.unlock()
            }
        }

        private fun peekHighestPriorityLocked(): T? = when {
            ackQueue.isNotEmpty() -> ackQueue.first()
            smallQueue.isNotEmpty() -> smallQueue.first()
            normalQueue.isNotEmpty() -> normalQueue.first()
            else -> null
        }

        private fun popHighestPriorityLocked(): T? = when {
            ackQueue.isNotEmpty() -> ackQueue.removeFirst()
            smallQueue.isNotEmpty() -> smallQueue.removeFirst()
            normalQueue.isNotEmpty() -> normalQueue.removeFirst()
            else -> null
        }

        data class OfferOutcome(
            val accepted: Boolean,
            val evictedOldest: Boolean,
            val newDepth: Int,
        )
    }

    /**
     * Thread-safe on-subnet ARP cache and small bounded queue for packets waiting on ARP resolution.
     */
    class ArpResolutionCache(
        private val ttlMs: Long = 300_000L,
        private val probeCooldownMs: Long = 500L,
        private val pendingTimeoutMs: Long = 2_000L,
        private val maxEntries: Int = 64,
        private val maxPendingIps: Int = 16,
        private val maxPendingPerIp: Int = 16,
    ) {
        data class EnqueuePendingResult(
            val shouldProbe: Boolean,
            val droppedCount: Int,
            val criticalDroppedCount: Int,
        )

        private data class CacheEntry(
            val macBytes: ByteArray,
            val updatedAtMs: Long,
        )

        private class PendingQueue(
            val createdAtMs: Long,
            var lastProbeAtMs: Long = 0L,
            val packets: ArrayDeque<ByteArray> = ArrayDeque(),
        )

        private val cache = LinkedHashMap<Int, CacheEntry>(32, 0.75f, true)
        private val pending = LinkedHashMap<Int, PendingQueue>()

        @Synchronized
        fun get(ipKey: Int, nowMs: Long = System.currentTimeMillis()): ByteArray? {
            val entry = cache[ipKey] ?: return null
            if (nowMs - entry.updatedAtMs > ttlMs) {
                cache.remove(ipKey)
                return null
            }
            return entry.macBytes.copyOf()
        }

        @Synchronized
        fun put(
            ipBytes: ByteArray,
            macBytes: ByteArray,
            nowMs: Long = System.currentTimeMillis(),
        ): List<ByteArray> {
            if (ipBytes.size != 4 || macBytes.size != 6) return emptyList()
            if (macBytes.all { it == 0.toByte() } || macBytes.all { it == 0xFF.toByte() }) {
                return emptyList()
            }
            val key = ipv4ToKey(ipBytes)
            cache[key] = CacheEntry(macBytes.copyOf(), nowMs)
            while (cache.size > maxEntries) {
                val eldest = cache.entries.iterator().next().key
                cache.remove(eldest)
            }
            val pq = pending.remove(key) ?: return emptyList()
            return pq.packets.toList()
        }

        /**
         * Enqueues a packet waiting on [ipKey] ARP resolution.
         * Returns a pair: (shouldSendProbe, droppedCountDueToOverflow).
         */
        @Synchronized
        fun enqueueAndShouldSendProbe(
            ipKey: Int,
            packet: ByteArray,
            nowMs: Long = System.currentTimeMillis(),
        ): Pair<Boolean, Int> {
            val res = enqueueAndShouldSendProbeDetailed(ipKey, packet, nowMs)
            return res.shouldProbe to res.droppedCount
        }

        /**
         * Enqueues a packet waiting on [ipKey] ARP resolution while evicting bulk packets
         * before critical packets (TCP ACK / DNS / ICMP) if the per-IP pending queue is full.
         */
        @Synchronized
        fun enqueueAndShouldSendProbeDetailed(
            ipKey: Int,
            packet: ByteArray,
            nowMs: Long = System.currentTimeMillis(),
        ): EnqueuePendingResult {
            var dropped = 0
            var criticalDropped = 0
            var pq = pending[ipKey]
            if (pq == null) {
                while (pending.size >= maxPendingIps) {
                    val eldestKey = pending.entries.iterator().next().key
                    val removed = pending.remove(eldestKey)
                    if (removed != null) {
                        for (oldPkt in removed.packets) {
                            dropped++
                            if (isCriticalNonDroppableIpv4(oldPkt)) criticalDropped++
                        }
                    }
                }
                pq = PendingQueue(createdAtMs = nowMs)
                pending[ipKey] = pq
            }
            while (pq.packets.size >= maxPendingPerIp) {
                val nonCritIdx = pq.packets.indexOfFirst { !isCriticalNonDroppableIpv4(it) }
                val evicted = if (nonCritIdx >= 0) {
                    val it = pq.packets.iterator()
                    var idx = 0
                    var victim: ByteArray? = null
                    while (it.hasNext()) {
                        val cur = it.next()
                        if (idx == nonCritIdx) {
                            it.remove()
                            victim = cur
                            break
                        }
                        idx++
                    }
                    victim ?: pq.packets.removeFirst()
                } else {
                    pq.packets.removeFirst()
                }
                dropped++
                if (isCriticalNonDroppableIpv4(evicted)) criticalDropped++
            }
            pq.packets.addLast(packet)

            val shouldProbe = pq.lastProbeAtMs == 0L || (nowMs - pq.lastProbeAtMs >= probeCooldownMs)
            if (shouldProbe) {
                pq.lastProbeAtMs = nowMs
            }
            return EnqueuePendingResult(
                shouldProbe = shouldProbe,
                droppedCount = dropped,
                criticalDroppedCount = criticalDropped,
            )
        }

        @Synchronized
        fun expirePending(nowMs: Long = System.currentTimeMillis()): Int {
            var dropped = 0
            val it = pending.entries.iterator()
            while (it.hasNext()) {
                val entry = it.next()
                if (nowMs - entry.value.createdAtMs >= pendingTimeoutMs) {
                    dropped += entry.value.packets.size
                    it.remove()
                }
            }
            return dropped
        }

        @Synchronized
        fun size(): Int = cache.size

        @Synchronized
        fun clear() {
            cache.clear()
            pending.clear()
        }
    }

    /**
     * Synthesizes an RFC 4443 ICMPv6 Destination Unreachable (Type=1, Code=1 Administratively Prohibited)
     * packet in response to an IPv6 packet read from TUN so Happy Eyeballs / Cronet fail fast to IPv4
     * instead of waiting on a black-hole timeout. Returns null for multicast destinations, :: source,
     * or invalid/short IPv6 packets per RFC 4443 §2.4.
     */
    fun buildIcmpv6DestUnreachablePacket(
        originalIpv6Packet: ByteArray,
        offset: Int = 0,
        len: Int = originalIpv6Packet.size - offset,
        code: Int = 1,
    ): ByteArray? {
        if (offset < 0 || len < 40 || offset + len > originalIpv6Packet.size) return null
        if (((originalIpv6Packet[offset].toInt() ushr 4) and 0x0F) != 6) return null
        // Skip ICMPv6 error generation if original packet is itself an ICMPv6 error
        val origNextHdr = originalIpv6Packet[offset + 6].toInt() and 0xFF
        if (origNextHdr == 58 && len >= 42) {
            val icmpv6Type = originalIpv6Packet[offset + 40].toInt() and 0xFF
            if (icmpv6Type < 128) return null
        }
        // RFC 4443 §2.4: do not respond to multicast destination or unspecified (::) source
        val srcOff = offset + 8
        val dstOff = offset + 24
        if ((originalIpv6Packet[dstOff].toInt() and 0xFF) == 0xFF) return null
        var srcAllZero = true
        for (i in 0 until 16) {
            if (originalIpv6Packet[srcOff + i] != 0.toByte()) {
                srcAllZero = false
                break
            }
        }
        if (srcAllZero) return null

        val quotedLen = minOf(len, 1280 - 40 - 8)
        val icmpv6Len = 8 + quotedLen
        val totalLen = 40 + icmpv6Len
        val reply = ByteArray(totalLen)

        // IPv6 header (40B): Version=6, PayloadLen=icmpv6Len, NextHdr=58 (ICMPv6), HopLimit=64
        reply[0] = 0x60
        reply[4] = ((icmpv6Len ushr 8) and 0xFF).toByte()
        reply[5] = (icmpv6Len and 0xFF).toByte()
        reply[6] = 58
        reply[7] = 64
        // Reply Src = Original Dst; Reply Dst = Original Src
        originalIpv6Packet.copyInto(reply, destinationOffset = 8, startIndex = dstOff, endIndex = dstOff + 16)
        originalIpv6Packet.copyInto(reply, destinationOffset = 24, startIndex = srcOff, endIndex = srcOff + 16)

        // ICMPv6 Header (8B) + Quoted invoking IPv6 packet
        reply[40] = 1 // Type 1 = Destination Unreachable
        reply[41] = (code and 0xFF).toByte()
        originalIpv6Packet.copyInto(reply, destinationOffset = 48, startIndex = offset, endIndex = offset + quotedLen)

        // RFC 8200 §8.1 ICMPv6 pseudo-header checksum
        val csum = computeIpv6PseudoHeaderChecksum(
            pkt = reply,
            srcOff = 8,
            dstOff = 24,
            nextHdr = 58,
            upperOff = 40,
            upperLen = icmpv6Len,
        )
        reply[42] = ((csum ushr 8) and 0xFF).toByte()
        reply[43] = (csum and 0xFF).toByte()
        return reply
    }

    private fun computeIpv6PseudoHeaderChecksum(
        pkt: ByteArray,
        srcOff: Int,
        dstOff: Int,
        nextHdr: Int,
        upperOff: Int,
        upperLen: Int,
    ): Int {
        var sum = 0
        for (i in 0 until 16 step 2) {
            sum += ((pkt[srcOff + i].toInt() and 0xFF) shl 8) or (pkt[srcOff + i + 1].toInt() and 0xFF)
            sum += ((pkt[dstOff + i].toInt() and 0xFF) shl 8) or (pkt[dstOff + i + 1].toInt() and 0xFF)
        }
        sum += (upperLen ushr 16) and 0xFFFF
        sum += upperLen and 0xFFFF
        sum += nextHdr and 0xFF
        var p = upperOff
        val end = upperOff + upperLen
        while (p + 1 < end) {
            sum += ((pkt[p].toInt() and 0xFF) shl 8) or (pkt[p + 1].toInt() and 0xFF)
            if ((sum and 0xFFFF0000.toInt()) != 0) {
                sum = (sum and 0xFFFF) + (sum ushr 16)
            }
            p += 2
        }
        if (p < end) {
            sum += (pkt[p].toInt() and 0xFF) shl 8
        }
        while ((sum ushr 16) != 0) {
            sum = (sum and 0xFFFF) + (sum ushr 16)
        }
        return sum.inv() and 0xFFFF
    }

    /**
     * Thread-safe, privacy-preserving per-connection failure tracker.
     * Only stores hashed 32-bit flow keys, service/remote port numbers, packet byte sizes, and numeric fail counters
     * — NEVER stores or logs raw IPs or domains.
     */
    class ConnectionFailureTracker(
        private val dnsTimeoutMs: Long = 3_500L,
        private val synTimeoutMs: Long = 4_000L,
        private val maxTracked: Int = 64,
        private val dataTimeoutMs: Long = 15_000L,
        private val finTimeoutMs: Long = 5_000L,
    ) {
        data class Delta(
            val dnsFail: Long = 0L,
            val tcpResetOrTimeout: Long = 0L,
            val txRstCount: Long = 0L,
            val rxRstCount: Long = 0L,
            val synTimeoutCount: Long = 0L,
            val dataTimeoutCount: Long = 0L,
            val finTimeoutCount: Long = 0L,
            val portSummary: String? = null,
            val sizeSummary: String? = null,
        )

        private enum class TcpFlowPhase {
            SYN_SENT,
            ESTABLISHED,
            FIN_WAIT,
        }

        private data class TrackedTcpFlow(
            var phase: TcpFlowPhase,
            var remotePort: Int,
            var lastPacketSize: Int,
            var lastActivityMs: Long,
            var timeoutCounted: Boolean = false,
        )

        private val pendingDns = LinkedHashMap<Long, Long>(maxTracked, 0.75f, true)
        private val trackedFlows = LinkedHashMap<Long, TrackedTcpFlow>(maxTracked, 0.75f, true)
        private val failPortCounts = LinkedHashMap<Int, Int>(16)
        private val failSizeBucketCounts = LinkedHashMap<String, Int>(8)

        private fun recordFailMeta(remotePort: Int, packetSize: Int) {
            if (remotePort > 0) {
                failPortCounts[remotePort] = (failPortCounts[remotePort] ?: 0) + 1
            }
            val bucket = when {
                packetSize <= 80 -> "<=80B"
                packetSize <= 512 -> "81-512B"
                packetSize <= 1200 -> "513-1200B"
                else -> ">1200B"
            }
            failSizeBucketCounts[bucket] = (failSizeBucketCounts[bucket] ?: 0) + 1
        }

        private fun formatPortSummary(): String? {
            if (failPortCounts.isEmpty()) return null
            return failPortCounts.entries
                .sortedByDescending { it.value }
                .take(4)
                .joinToString(", ") { "${it.key}x${it.value}" }
        }

        private fun formatSizeSummary(): String? {
            if (failSizeBucketCounts.isEmpty()) return null
            return failSizeBucketCounts.entries
                .sortedByDescending { it.value }
                .take(4)
                .joinToString(", ") { "${it.key}x${it.value}" }
        }

        @Synchronized
        fun onTxIpv4(packet: ByteArray, offset: Int = 0, len: Int = packet.size - offset, nowMs: Long = System.currentTimeMillis()): Delta {
            if (offset < 0 || len < MIN_IPV4_HDR_LEN || offset + len > packet.size) return Delta()
            if (((packet[offset].toInt() ushr 4) and 0x0F) != 4) return Delta()
            val ihl = (packet[offset].toInt() and 0x0F) * 4
            if (ihl < MIN_IPV4_HDR_LEN || ihl > len) return Delta()
            val flagsFrag = ((packet[offset + 6].toInt() and 0xFF) shl 8) or (packet[offset + 7].toInt() and 0xFF)
            if ((flagsFrag and 0x1FFF) != 0) return Delta()

            val proto = packet[offset + 9].toInt() and 0xFF
            val ipPairHash = flowHash(packet, offset + 12, offset + 16)

            if (proto == 17 && len >= ihl + 8 + 12) { // UDP DNS query check
                val udpOff = offset + ihl
                val srcPort = ((packet[udpOff].toInt() and 0xFF) shl 8) or (packet[udpOff + 1].toInt() and 0xFF)
                val dstPort = ((packet[udpOff + 2].toInt() and 0xFF) shl 8) or (packet[udpOff + 3].toInt() and 0xFF)
                if (dstPort == 53) {
                    val dnsOff = udpOff + 8
                    val dnsFlags = ((packet[dnsOff + 2].toInt() and 0xFF) shl 8) or (packet[dnsOff + 3].toInt() and 0xFF)
                    if ((dnsFlags and 0x8000) == 0) { // QR == 0 query
                        val txId = ((packet[dnsOff].toInt() and 0xFF) shl 8) or (packet[dnsOff + 1].toInt() and 0xFF)
                        val key = ((ipPairHash.toLong() and 0xFFFFFFFFL) shl 32) or ((srcPort and 0xFFFF).toLong() shl 16) or (txId and 0xFFFF).toLong()
                        if (!pendingDns.containsKey(key)) {
                            while (pendingDns.size >= maxTracked) {
                                val first = pendingDns.entries.iterator().next().key
                                pendingDns.remove(first)
                            }
                            pendingDns[key] = nowMs
                        }
                    }
                }
                return Delta()
            }

            if (proto == 6 && len >= ihl + 20) {
                val tcpOff = offset + ihl
                val srcPort = ((packet[tcpOff].toInt() and 0xFF) shl 8) or (packet[tcpOff + 1].toInt() and 0xFF)
                val dstPort = ((packet[tcpOff + 2].toInt() and 0xFF) shl 8) or (packet[tcpOff + 3].toInt() and 0xFF)
                val tcpFlags = packet[tcpOff + 13].toInt() and 0xFF
                val synKey = (((ipPairHash xor (dstPort shl 16) xor srcPort).toLong()) shl 16) or (srcPort and 0xFFFF).toLong()

                var txRst = 0L
                var dnsFail = 0L
                if ((tcpFlags and 0x04) != 0) { // RST sent
                    trackedFlows.remove(synKey)
                    txRst++
                    recordFailMeta(dstPort, len)
                    if (dstPort == 853 || srcPort == 853 || dstPort == 53 || srcPort == 53) dnsFail++
                } else if ((tcpFlags and 0x02) != 0 && (tcpFlags and 0x10) == 0) { // pure SYN
                    val existing = trackedFlows[synKey]
                    if (existing == null) {
                        while (trackedFlows.size >= maxTracked) {
                            val first = trackedFlows.entries.iterator().next().key
                            trackedFlows.remove(first)
                        }
                        trackedFlows[synKey] = TrackedTcpFlow(
                            phase = TcpFlowPhase.SYN_SENT,
                            remotePort = dstPort,
                            lastPacketSize = len,
                            lastActivityMs = nowMs,
                        )
                    } else {
                        existing.lastPacketSize = len
                    }
                } else if ((tcpFlags and 0x01) != 0) { // FIN sent
                    trackedFlows[synKey]?.let { flow ->
                        flow.phase = TcpFlowPhase.FIN_WAIT
                        flow.lastActivityMs = nowMs
                        flow.lastPacketSize = len
                    }
                } else {
                    trackedFlows[synKey]?.let { flow ->
                        flow.lastActivityMs = nowMs
                        flow.lastPacketSize = len
                    }
                }
                return if (txRst > 0L || dnsFail > 0L) {
                    Delta(
                        dnsFail = dnsFail,
                        tcpResetOrTimeout = txRst,
                        txRstCount = txRst,
                        portSummary = formatPortSummary(),
                        sizeSummary = formatSizeSummary(),
                    )
                } else {
                    Delta()
                }
            }
            return Delta()
        }

        @Synchronized
        fun onRxIpv4(packet: ByteArray, offset: Int = 0, len: Int = packet.size - offset, nowMs: Long = System.currentTimeMillis()): Delta {
            if (offset < 0 || len < MIN_IPV4_HDR_LEN || offset + len > packet.size) return Delta()
            if (((packet[offset].toInt() ushr 4) and 0x0F) != 4) return Delta()
            val ihl = (packet[offset].toInt() and 0x0F) * 4
            if (ihl < MIN_IPV4_HDR_LEN || ihl > len) return Delta()
            val flagsFrag = ((packet[offset + 6].toInt() and 0xFF) shl 8) or (packet[offset + 7].toInt() and 0xFF)
            if ((flagsFrag and 0x1FFF) != 0) return Delta()

            val proto = packet[offset + 9].toInt() and 0xFF
            val reverseIpPairHash = flowHash(packet, offset + 16, offset + 12)

            if (proto == 17 && len >= ihl + 8 + 12) { // UDP DNS response
                val udpOff = offset + ihl
                val srcPort = ((packet[udpOff].toInt() and 0xFF) shl 8) or (packet[udpOff + 1].toInt() and 0xFF)
                val dstPort = ((packet[udpOff + 2].toInt() and 0xFF) shl 8) or (packet[udpOff + 3].toInt() and 0xFF)
                if (srcPort == 53) {
                    val dnsOff = udpOff + 8
                    val dnsFlags = ((packet[dnsOff + 2].toInt() and 0xFF) shl 8) or (packet[dnsOff + 3].toInt() and 0xFF)
                    if ((dnsFlags and 0x8000) != 0) {
                        val txId = ((packet[dnsOff].toInt() and 0xFF) shl 8) or (packet[dnsOff + 1].toInt() and 0xFF)
                        val key = ((reverseIpPairHash.toLong() and 0xFFFFFFFFL) shl 32) or ((dstPort and 0xFFFF).toLong() shl 16) or (txId and 0xFFFF).toLong()
                        pendingDns.remove(key)
                        val rcode = dnsFlags and 0x0F
                        val truncated = (dnsFlags and 0x0200) != 0
                        if (rcode != 0 || truncated) {
                            return Delta(dnsFail = 1L)
                        }
                    }
                }
                return Delta()
            }

            if (proto == 6 && len >= ihl + 20) {
                val tcpOff = offset + ihl
                val srcPort = ((packet[tcpOff].toInt() and 0xFF) shl 8) or (packet[tcpOff + 1].toInt() and 0xFF)
                val dstPort = ((packet[tcpOff + 2].toInt() and 0xFF) shl 8) or (packet[tcpOff + 3].toInt() and 0xFF)
                val tcpFlags = packet[tcpOff + 13].toInt() and 0xFF
                val synKey = (((reverseIpPairHash xor (srcPort shl 16) xor dstPort).toLong()) shl 16) or (dstPort and 0xFFFF).toLong()
                var dnsFail = 0L
                var rxRst = 0L
                if ((tcpFlags and 0x04) != 0) { // RST received
                    trackedFlows.remove(synKey)
                    rxRst++
                    recordFailMeta(srcPort, len)
                    if (srcPort == 853 || dstPort == 853 || srcPort == 53 || dstPort == 53) dnsFail++
                } else if ((tcpFlags and 0x12) == 0x12) { // SYN+ACK
                    trackedFlows[synKey]?.let { flow ->
                        flow.phase = TcpFlowPhase.ESTABLISHED
                        flow.lastActivityMs = nowMs
                        flow.lastPacketSize = len
                    }
                } else if ((tcpFlags and 0x01) != 0) { // FIN received
                    trackedFlows[synKey]?.let { flow ->
                        flow.phase = TcpFlowPhase.FIN_WAIT
                        flow.lastActivityMs = nowMs
                        flow.lastPacketSize = len
                    }
                } else {
                    trackedFlows[synKey]?.let { flow ->
                        flow.lastActivityMs = nowMs
                        flow.lastPacketSize = len
                    }
                }
                return if (rxRst > 0L || dnsFail > 0L) {
                    Delta(
                        dnsFail = dnsFail,
                        tcpResetOrTimeout = rxRst,
                        rxRstCount = rxRst,
                        portSummary = formatPortSummary(),
                        sizeSummary = formatSizeSummary(),
                    )
                } else {
                    Delta()
                }
            }
            return Delta()
        }

        @Synchronized
        fun expireStale(nowMs: Long = System.currentTimeMillis()): Delta {
            var dnsTimeouts = 0L
            val dnsIt = pendingDns.entries.iterator()
            while (dnsIt.hasNext()) {
                val e = dnsIt.next()
                if (nowMs - e.value >= dnsTimeoutMs) {
                    dnsTimeouts++
                    dnsIt.remove()
                }
            }
            var synTimeouts = 0L
            var dataTimeouts = 0L
            var finTimeouts = 0L
            val flowIt = trackedFlows.entries.iterator()
            while (flowIt.hasNext()) {
                val e = flowIt.next()
                val flow = e.value
                val elapsed = nowMs - flow.lastActivityMs
                val threshold = when (flow.phase) {
                    TcpFlowPhase.SYN_SENT -> synTimeoutMs
                    TcpFlowPhase.ESTABLISHED -> dataTimeoutMs
                    TcpFlowPhase.FIN_WAIT -> finTimeoutMs
                }
                if (elapsed >= threshold) {
                    if (!flow.timeoutCounted) {
                        when (flow.phase) {
                            TcpFlowPhase.SYN_SENT -> synTimeouts++
                            TcpFlowPhase.ESTABLISHED -> dataTimeouts++
                            TcpFlowPhase.FIN_WAIT -> finTimeouts++
                        }
                        recordFailMeta(flow.remotePort, flow.lastPacketSize)
                    }
                    flowIt.remove()
                }
            }
            val tcpTotal = synTimeouts + dataTimeouts + finTimeouts
            return Delta(
                dnsFail = dnsTimeouts,
                tcpResetOrTimeout = tcpTotal,
                synTimeoutCount = synTimeouts,
                dataTimeoutCount = dataTimeouts,
                finTimeoutCount = finTimeouts,
                portSummary = if (tcpTotal > 0L) formatPortSummary() else null,
                sizeSummary = if (tcpTotal > 0L) formatSizeSummary() else null,
            )
        }

        @Synchronized
        fun clear() {
            pendingDns.clear()
            trackedFlows.clear()
            failPortCounts.clear()
            failSizeBucketCounts.clear()
        }

        private fun flowHash(buf: ByteArray, offA: Int, offB: Int): Int {
            val a = ((buf[offA].toInt() and 0xFF) shl 24) or
                ((buf[offA + 1].toInt() and 0xFF) shl 16) or
                ((buf[offA + 2].toInt() and 0xFF) shl 8) or
                (buf[offA + 3].toInt() and 0xFF)
            val b = ((buf[offB].toInt() and 0xFF) shl 24) or
                ((buf[offB + 1].toInt() and 0xFF) shl 16) or
                ((buf[offB + 2].toInt() and 0xFF) shl 8) or
                (buf[offB + 3].toInt() and 0xFF)
            return (a * 31) xor (b * 17)
        }
    }
}
