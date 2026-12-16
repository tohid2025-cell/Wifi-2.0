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
     * Classifies an 802.11 Data MPDU (24B MAC header + 8B LLC/SNAP + payload).
     */
    fun classifyProtectedMpduPriority(mpdu: ByteArray): TxPacketPriority {
        if (mpdu.size < 32) return TxPacketPriority.SMALL_CONTROL
        val etherType = ((mpdu[30].toInt() and 0xFF) shl 8) or (mpdu[31].toInt() and 0xFF)
        if (etherType == 0x0806 || etherType == 0x888E) { // ARP or EAPOL
            return TxPacketPriority.TCP_ACK
        }
        if (etherType == 0x0800) {
            return classifyIpv4PacketPriority(mpdu, offset = 32, len = mpdu.size - 32)
        }
        return if (mpdu.size <= 32 + SMALL_PACKET_THRESHOLD_BYTES) {
            TxPacketPriority.SMALL_CONTROL
        } else {
            TxPacketPriority.NORMAL
        }
    }

    /**
     * Thread-safe priority-aware bounded TX queue (default capacity = 512).
     *
     * Drains TCP_ACK -> SMALL_CONTROL -> NORMAL.
     * On overflow at [capacity]:
     * - Evicts oldest NORMAL (large) packet first so ACKs/small packets are preserved.
     * - If NORMAL is empty and incoming is TCP_ACK, evicts oldest SMALL_CONTROL packet.
     * - NEVER drops an incoming TCP_ACK unless all [capacity] slots are already TCP_ACK.
     */
    class PrioritizedTxQueue<T>(
        val capacity: Int = 512,
        private val onEvict: ((T) -> Unit)? = null,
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
                if (total >= capacity) {
                    when {
                        normalQueue.isNotEmpty() -> {
                            val dropped = normalQueue.removeFirst()
                            onEvict?.invoke(dropped)
                            evictedLarge = true
                        }
                        priority == TxPacketPriority.TCP_ACK && smallQueue.isNotEmpty() -> {
                            val dropped = smallQueue.removeFirst()
                            onEvict?.invoke(dropped)
                            evictedLarge = true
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
