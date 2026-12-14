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
    const val MIN_IPV4_HDR_LEN = 20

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
     * Wraps a raw IPv4 packet inside an 802.11 ToDS Protected Data MPDU
     * (NO 8-byte IV slot; hardware adds CCMP header + MIC when WIV=0).
     */
    fun buildProtectedIpv4DataMpdu(
        apBssid: ByteArray,
        chipMac: ByteArray,
        dstMac: ByteArray,
        rawIpv4Packet: ByteArray,
        packetLen: Int = rawIpv4Packet.size,
    ): ByteArray {
        require(apBssid.size == 6) { "apBssid must be 6 bytes" }
        require(chipMac.size == 6) { "chipMac must be 6 bytes" }
        require(dstMac.size == 6) { "dstMac must be 6 bytes" }
        require(packetLen in MIN_IPV4_HDR_LEN..rawIpv4Packet.size) { "invalid IPv4 packet length" }

        val llcLen = Mt7601uDhcpFrames.LLC_SNAP_IPV4.size
        val mpdu = ByteArray(24 + llcLen + packetLen)
        mpdu[0] = (Mt7601uWpa2CompleteFrames.FC_DATA_TODS_PROTECTED and 0xFF).toByte()
        mpdu[1] = ((Mt7601uWpa2CompleteFrames.FC_DATA_TODS_PROTECTED ushr 8) and 0xFF).toByte()
        mpdu[2] = 0x00
        mpdu[3] = 0x00
        apBssid.copyInto(mpdu, destinationOffset = 4)   // A1 = BSSID
        chipMac.copyInto(mpdu, destinationOffset = 10)  // A2 = our STA MAC
        dstMac.copyInto(mpdu, destinationOffset = 16)   // A3 = dest / gateway MAC
        mpdu[22] = 0x00
        mpdu[23] = 0x00
        Mt7601uDhcpFrames.LLC_SNAP_IPV4.copyInto(mpdu, destinationOffset = 24)
        rawIpv4Packet.copyInto(mpdu, destinationOffset = 24 + llcLen, startIndex = 0, endIndex = packetLen)
        return mpdu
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
        private val maxPendingPerIp: Int = 4,
    ) {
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
            var dropped = 0
            var pq = pending[ipKey]
            if (pq == null) {
                while (pending.size >= maxPendingIps) {
                    val eldestKey = pending.entries.iterator().next().key
                    val removed = pending.remove(eldestKey)
                    if (removed != null) dropped += removed.packets.size
                }
                pq = PendingQueue(createdAtMs = nowMs)
                pending[ipKey] = pq
            }
            while (pq.packets.size >= maxPendingPerIp) {
                pq.packets.removeFirst()
                dropped++
            }
            pq.packets.addLast(packet)

            val shouldProbe = pq.lastProbeAtMs == 0L || (nowMs - pq.lastProbeAtMs >= probeCooldownMs)
            if (shouldProbe) {
                pq.lastProbeAtMs = nowMs
            }
            return shouldProbe to dropped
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
}
