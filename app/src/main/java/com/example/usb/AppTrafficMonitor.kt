package com.example.usb

import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.os.Build
import android.os.Process
import android.system.OsConstants
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.min

/**
 * Pure-JVM, zero-hot-path-allocation packet tuple, DNS query QNAME, and TLS ClientHello SNI
 * extractor for per-app VPN traffic monitoring and firewall enforcement.
 *
 * Privacy rule: Extracted domains and remote IPs are kept strictly in memory for UI display
 * and MUST NEVER be written to logs or persisted to disk.
 */
object AppTrafficInspector {

    const val PROTO_ICMP = 1
    const val PROTO_TCP = 6
    const val PROTO_UDP = 17

    class Ipv4TupleScratch {
        var protocol: Int = 0
        var localIp: Int = 0
        var localPort: Int = 0
        var remoteIp: Int = 0
        var remotePort: Int = 0
        var payloadOffset: Int = 0
        var payloadLen: Int = 0
    }

    fun parseIpv4Packet(
        buf: ByteArray,
        offset: Int,
        len: Int,
        isTx: Boolean,
        out: Ipv4TupleScratch,
    ): Boolean {
        if (offset < 0 || len < Mt7601uVpnPackets.MIN_IPV4_HDR_LEN || offset + len > buf.size) {
            return false
        }
        val ver = (buf[offset].toInt() ushr 4) and 0x0F
        if (ver != 4) return false

        val ihl = (buf[offset].toInt() and 0x0F) * 4
        if (ihl < Mt7601uVpnPackets.MIN_IPV4_HDR_LEN || ihl > len) return false

        val ipTotalLen = ((buf[offset + 2].toInt() and 0xFF) shl 8) or (buf[offset + 3].toInt() and 0xFF)
        if (ipTotalLen < ihl || ipTotalLen > len) return false

        val proto = buf[offset + 9].toInt() and 0xFF
        val fragWord = ((buf[offset + 6].toInt() and 0xFF) shl 8) or (buf[offset + 7].toInt() and 0xFF)
        val fragOffsetUnits = fragWord and 0x1FFF

        val srcIp = readInt32Be(buf, offset + 12)
        val dstIp = readInt32Be(buf, offset + 16)

        var srcPort = 0
        var dstPort = 0
        var l4HdrLen = 0
        val l4Offset = offset + ihl

        if (fragOffsetUnits == 0) {
            when (proto) {
                PROTO_TCP -> {
                    if (ihl + 20 <= ipTotalLen) {
                        srcPort = readU16Be(buf, l4Offset)
                        dstPort = readU16Be(buf, l4Offset + 2)
                        val tcpHdrLen = ((buf[l4Offset + 12].toInt() ushr 4) and 0x0F) * 4
                        l4HdrLen = if (tcpHdrLen >= 20 && ihl + tcpHdrLen <= ipTotalLen) tcpHdrLen else 20
                    }
                }
                PROTO_UDP -> {
                    if (ihl + 8 <= ipTotalLen) {
                        srcPort = readU16Be(buf, l4Offset)
                        dstPort = readU16Be(buf, l4Offset + 2)
                        l4HdrLen = 8
                    }
                }
            }
        }

        out.protocol = proto
        if (isTx) {
            out.localIp = srcIp
            out.localPort = srcPort
            out.remoteIp = dstIp
            out.remotePort = dstPort
        } else {
            out.localIp = dstIp
            out.localPort = dstPort
            out.remoteIp = srcIp
            out.remotePort = srcPort
        }
        out.payloadOffset = offset + ihl + l4HdrLen
        out.payloadLen = (ipTotalLen - ihl - l4HdrLen).coerceAtLeast(0)
        return true
    }

    /**
     * Extracts QNAME from a DNS query packet (UDP/53 TX payload).
     * Bounded and pointer-safe; returns null for DNS responses or malformed headers.
     */
    fun extractDnsQueryDomain(
        buf: ByteArray,
        payloadOffset: Int,
        payloadLen: Int,
    ): String? {
        if (payloadOffset < 0 || payloadLen < 14 || payloadOffset + payloadLen > buf.size) {
            return null
        }
        val end = payloadOffset + payloadLen
        val flagsHigh = buf[payloadOffset + 2].toInt() and 0xFF
        val isResponse = (flagsHigh and 0x80) != 0
        if (isResponse) return null

        val qdCount = readU16Be(buf, payloadOffset + 4)
        if (qdCount < 1) return null

        var pos = payloadOffset + 12
        val sb = StringBuilder(64)
        var labelCount = 0
        while (pos < end) {
            val labelLen = buf[pos].toInt() and 0xFF
            pos++
            if (labelLen == 0) {
                break
            }
            // Reject compression pointers / reserved label types in QNAME
            if ((labelLen and 0xC0) != 0 || labelLen > 63 || pos + labelLen > end) {
                return null
            }
            if (sb.isNotEmpty()) {
                if (sb.length + 1 + labelLen > 253) return null
                sb.append('.')
            } else if (labelLen > 253) {
                return null
            }
            for (i in 0 until labelLen) {
                val c = buf[pos + i].toInt() and 0xFF
                if (!isValidHostnameChar(c)) return null
                sb.append(toAsciiLower(c))
            }
            pos += labelLen
            labelCount++
            if (labelCount > 64) return null
        }

        if (labelCount == 0 || sb.isEmpty()) return null
        val host = sb.toString()
        return if (isPlausibleDomain(host)) host else null
    }

    /**
     * Extracts server_name (SNI) host_name from a TLS ClientHello record payload.
     */
    fun extractTlsClientHelloSni(
        buf: ByteArray,
        payloadOffset: Int,
        payloadLen: Int,
    ): String? {
        if (payloadOffset < 0 || payloadLen < 43 || payloadOffset + payloadLen > buf.size) {
            return null
        }
        val end = payloadOffset + payloadLen
        // TLS Record: ContentType=0x16 (Handshake), Major=0x03
        if ((buf[payloadOffset].toInt() and 0xFF) != 0x16) return null
        if ((buf[payloadOffset + 1].toInt() and 0xFF) != 0x03) return null
        val recordLen = readU16Be(buf, payloadOffset + 3)
        val recordEnd = min(end, payloadOffset + 5 + recordLen)
        if (payloadOffset + 9 >= recordEnd) return null

        // Handshake header: HandshakeType=0x01 (ClientHello)
        if ((buf[payloadOffset + 5].toInt() and 0xFF) != 0x01) return null

        // Skip ClientVersion (2B) + Random (32B)
        var pos = payloadOffset + 9 + 2 + 32
        if (pos >= recordEnd) return null

        // Session ID
        val sessionIdLen = buf[pos].toInt() and 0xFF
        pos += 1 + sessionIdLen
        if (pos + 2 > recordEnd) return null

        // Cipher Suites
        val cipherSuitesLen = readU16Be(buf, pos)
        pos += 2 + cipherSuitesLen
        if (pos + 1 > recordEnd) return null

        // Compression Methods
        val compMethodsLen = buf[pos].toInt() and 0xFF
        pos += 1 + compMethodsLen
        if (pos + 2 > recordEnd) return null

        // Extensions
        val extensionsLen = readU16Be(buf, pos)
        pos += 2
        val extEnd = min(recordEnd, pos + extensionsLen)

        while (pos + 4 <= extEnd) {
            val extType = readU16Be(buf, pos)
            val extLen = readU16Be(buf, pos + 2)
            pos += 4
            if (pos + extLen > extEnd) break

            if (extType == 0x0000 && extLen >= 5) { // server_name extension
                val sniListLen = readU16Be(buf, pos)
                var p = pos + 2
                val sniEnd = min(pos + extLen, p + sniListLen)
                while (p + 3 <= sniEnd) {
                    val nameType = buf[p].toInt() and 0xFF
                    val nameLen = readU16Be(buf, p + 1)
                    p += 3
                    if (p + nameLen > sniEnd) break
                    if (nameType == 0x00 && nameLen in 1..253) {
                        val sb = StringBuilder(nameLen)
                        var valid = true
                        for (i in 0 until nameLen) {
                            val c = buf[p + i].toInt() and 0xFF
                            if (!isValidHostnameChar(c)) {
                                valid = false
                                break
                            }
                            sb.append(toAsciiLower(c))
                        }
                        if (valid) {
                            val sni = sb.toString()
                            if (isPlausibleDomain(sni)) return sni
                        }
                    }
                    p += nameLen
                }
            }
            pos += extLen
        }
        return null
    }

    fun formatIpv4(ipInt: Int): String {
        val b0 = (ipInt ushr 24) and 0xFF
        val b1 = (ipInt ushr 16) and 0xFF
        val b2 = (ipInt ushr 8) and 0xFF
        val b3 = ipInt and 0xFF
        return "$b0.$b1.$b2.$b3"
    }

    fun intToIpv4Bytes(ipInt: Int, out: ByteArray) {
        out[0] = ((ipInt ushr 24) and 0xFF).toByte()
        out[1] = ((ipInt ushr 16) and 0xFF).toByte()
        out[2] = ((ipInt ushr 8) and 0xFF).toByte()
        out[3] = (ipInt and 0xFF).toByte()
    }

    private fun readInt32Be(buf: ByteArray, offset: Int): Int {
        return ((buf[offset].toInt() and 0xFF) shl 24) or
            ((buf[offset + 1].toInt() and 0xFF) shl 16) or
            ((buf[offset + 2].toInt() and 0xFF) shl 8) or
            (buf[offset + 3].toInt() and 0xFF)
    }

    private fun readU16Be(buf: ByteArray, offset: Int): Int {
        return ((buf[offset].toInt() and 0xFF) shl 8) or (buf[offset + 1].toInt() and 0xFF)
    }

    private fun isValidHostnameChar(c: Int): Boolean {
        return (c in 'a'.code..'z'.code) ||
            (c in 'A'.code..'Z'.code) ||
            (c in '0'.code..'9'.code) ||
            c == '-'.code ||
            c == '_'.code ||
            c == '.'.code
    }

    private fun toAsciiLower(c: Int): Char {
        return if (c in 'A'.code..'Z'.code) (c + 32).toChar() else c.toChar()
    }

    private fun isPlausibleDomain(host: String): Boolean {
        if (host.isEmpty() || host.length > 253) return false
        if (host.startsWith('.') || host.endsWith('.')) return false
        return host.contains('.') || host == "localhost"
    }
}

/**
 * Bounded, primitive-array-backed 4-way set-associative 5-tuple -> UID cache.
 * Zero heap allocations per lookup or insertion.
 */
class ConnUidCache(
    private val bucketCount: Int = 256,
    private val ways: Int = 4,
    private val validTtlMs: Long = 60_000L,
    private val invalidTtlMs: Long = 1_000L,
) {
    companion object {
        const val CACHE_MISS = Int.MIN_VALUE
    }

    private val capacity = bucketCount * ways
    private val bucketMask = bucketCount - 1
    private val protos = IntArray(capacity)
    private val localIps = IntArray(capacity)
    private val localPorts = IntArray(capacity)
    private val remoteIps = IntArray(capacity)
    private val remotePorts = IntArray(capacity)
    private val uids = IntArray(capacity) { CACHE_MISS }
    private val timestamps = LongArray(capacity)
    private val lock = Any()

    init {
        require(bucketCount > 0 && (bucketCount and (bucketCount - 1)) == 0) {
            "bucketCount must be a power of 2"
        }
    }

    fun get(
        protocol: Int,
        localIp: Int,
        localPort: Int,
        remoteIp: Int,
        remotePort: Int,
        nowMs: Long,
    ): Int {
        val base = bucketIndex(protocol, localIp, localPort, remoteIp, remotePort) * ways
        synchronized(lock) {
            for (w in 0 until ways) {
                val idx = base + w
                val cachedUid = uids[idx]
                if (cachedUid == CACHE_MISS) continue
                if (protos[idx] == protocol &&
                    localPorts[idx] == localPort &&
                    remotePorts[idx] == remotePort &&
                    localIps[idx] == localIp &&
                    remoteIps[idx] == remoteIp
                ) {
                    val ttl = if (cachedUid >= 0) validTtlMs else invalidTtlMs
                    if (nowMs - timestamps[idx] <= ttl) {
                        timestamps[idx] = nowMs
                        return cachedUid
                    } else {
                        uids[idx] = CACHE_MISS
                        return CACHE_MISS
                    }
                }
            }
            return CACHE_MISS
        }
    }

    fun put(
        protocol: Int,
        localIp: Int,
        localPort: Int,
        remoteIp: Int,
        remotePort: Int,
        uid: Int,
        nowMs: Long,
    ) {
        val base = bucketIndex(protocol, localIp, localPort, remoteIp, remotePort) * ways
        synchronized(lock) {
            var targetIdx = -1
            var oldestTs = Long.MAX_VALUE
            for (w in 0 until ways) {
                val idx = base + w
                val existingUid = uids[idx]
                if (existingUid != CACHE_MISS &&
                    protos[idx] == protocol &&
                    localPorts[idx] == localPort &&
                    remotePorts[idx] == remotePort &&
                    localIps[idx] == localIp &&
                    remoteIps[idx] == remoteIp
                ) {
                    targetIdx = idx
                    break
                }
                if (existingUid == CACHE_MISS) {
                    targetIdx = idx
                    break
                }
                if (timestamps[idx] < oldestTs) {
                    oldestTs = timestamps[idx]
                    targetIdx = idx
                }
            }
            if (targetIdx < 0) targetIdx = base
            protos[targetIdx] = protocol
            localIps[targetIdx] = localIp
            localPorts[targetIdx] = localPort
            remoteIps[targetIdx] = remoteIp
            remotePorts[targetIdx] = remotePort
            uids[targetIdx] = uid
            timestamps[targetIdx] = nowMs
        }
    }

    fun clear() {
        synchronized(lock) {
            uids.fill(CACHE_MISS)
            timestamps.fill(0L)
        }
    }

    private fun bucketIndex(
        protocol: Int,
        localIp: Int,
        localPort: Int,
        remoteIp: Int,
        remotePort: Int,
    ): Int {
        var h = protocol * 0x9E3779B1.toInt()
        h = (h * 31) xor localIp
        h = (h * 31) xor remoteIp
        h = (h * 31) xor ((localPort shl 16) or (remotePort and 0xFFFF))
        h = h xor (h ushr 16)
        return h and bucketMask
    }
}

/**
 * Pure-JVM per-app traffic accumulator, 1 Hz rate calculator, domain/IP tracker, and snapshot builder.
 */
class AppTrafficTracker(
    private val maxDomainsPerUid: Int = 32,
    private val maxExposedDomains: Int = 4,
    private val maxFallbackIps: Int = 2,
) {
    data class AppMetadata(
        val uid: Int,
        val packageName: String,
        val appName: String,
        val isSelfApp: Boolean,
        val canBlock: Boolean,
    )

    private class UidBucket {
        val txBytes = AtomicLong(0L)
        val rxBytes = AtomicLong(0L)
        val blockedDrops = AtomicLong(0L)
        var prevTxBytes: Long = 0L
        var prevRxBytes: Long = 0L

        val metaLock = Any()
        val domainCounts = LinkedHashMap<String, Int>(16, 0.75f, true)
        val recentIps = IntArray(8)
        var recentIpCount = 0
        var recentIpCursor = 0
    }

    private val buckets = ConcurrentHashMap<Int, UidBucket>()
    private val totalBlockedDrops = AtomicLong(0L)
    @Volatile
    private var prevSnapshotAtMs: Long = 0L

    fun recordObservedRemote(uid: Int, remoteIp: Int, domain: String?) {
        val bucket = buckets.getOrPut(uid) { UidBucket() }
        synchronized(bucket.metaLock) {
            if (remoteIp != 0) {
                var alreadyPresent = false
                val count = bucket.recentIpCount
                for (i in 0 until count) {
                    if (bucket.recentIps[i] == remoteIp) {
                        alreadyPresent = true
                        break
                    }
                }
                if (!alreadyPresent) {
                    bucket.recentIps[bucket.recentIpCursor] = remoteIp
                    bucket.recentIpCursor = (bucket.recentIpCursor + 1) % bucket.recentIps.size
                    if (bucket.recentIpCount < bucket.recentIps.size) {
                        bucket.recentIpCount++
                    }
                }
            }
            if (!domain.isNullOrBlank()) {
                val cur = bucket.domainCounts[domain] ?: 0
                bucket.domainCounts[domain] = cur + 1
                while (bucket.domainCounts.size > maxDomainsPerUid) {
                    val eldest = bucket.domainCounts.entries.iterator().next().key
                    bucket.domainCounts.remove(eldest)
                }
            }
        }
    }

    fun recordTx(uid: Int, bytes: Long, remoteIp: Int) {
        val bucket = buckets.getOrPut(uid) { UidBucket() }
        if (bytes > 0L) bucket.txBytes.addAndGet(bytes)
        if (remoteIp != 0) {
            synchronized(bucket.metaLock) {
                val count = bucket.recentIpCount
                var present = false
                for (i in 0 until count) {
                    if (bucket.recentIps[i] == remoteIp) {
                        present = true
                        break
                    }
                }
                if (!present) {
                    bucket.recentIps[bucket.recentIpCursor] = remoteIp
                    bucket.recentIpCursor = (bucket.recentIpCursor + 1) % bucket.recentIps.size
                    if (bucket.recentIpCount < bucket.recentIps.size) {
                        bucket.recentIpCount++
                    }
                }
            }
        }
    }

    fun recordRx(uid: Int, bytes: Long, remoteIp: Int) {
        val bucket = buckets.getOrPut(uid) { UidBucket() }
        if (bytes > 0L) bucket.rxBytes.addAndGet(bytes)
        if (remoteIp != 0) {
            synchronized(bucket.metaLock) {
                val count = bucket.recentIpCount
                var present = false
                for (i in 0 until count) {
                    if (bucket.recentIps[i] == remoteIp) {
                        present = true
                        break
                    }
                }
                if (!present) {
                    bucket.recentIps[bucket.recentIpCursor] = remoteIp
                    bucket.recentIpCursor = (bucket.recentIpCursor + 1) % bucket.recentIps.size
                    if (bucket.recentIpCount < bucket.recentIps.size) {
                        bucket.recentIpCount++
                    }
                }
            }
        }
    }

    fun recordBlockedDrop(uid: Int) {
        totalBlockedDrops.incrementAndGet()
        if (uid >= 0) {
            val bucket = buckets.getOrPut(uid) { UidBucket() }
            bucket.blockedDrops.incrementAndGet()
        }
    }

    @Synchronized
    fun buildSnapshot(
        nowMs: Long,
        blockedPackages: Set<String>,
        uidLookupSupported: Boolean,
        vpnActive: Boolean,
        metadataResolver: (Int) -> AppMetadata,
        persistedBlockedEntries: List<AppMetadata> = emptyList(),
    ): AppsTrafficSnapshot {
        val prevMs = prevSnapshotAtMs
        val elapsedMs = if (prevMs > 0L) (nowMs - prevMs).coerceAtLeast(250L) else 1000L
        prevSnapshotAtMs = nowMs

        val seenPackages = HashSet<String>(buckets.size + persistedBlockedEntries.size)
        val entries = ArrayList<AppTrafficEntry>(buckets.size + persistedBlockedEntries.size)

        for ((uid, bucket) in buckets) {
            val meta = metadataResolver(uid)
            seenPackages.add(meta.packageName)

            val tx = bucket.txBytes.get()
            val rx = bucket.rxBytes.get()
            val drops = bucket.blockedDrops.get()

            val txDelta = if (prevMs > 0L) (tx - bucket.prevTxBytes).coerceAtLeast(0L) else 0L
            val rxDelta = if (prevMs > 0L) (rx - bucket.prevRxBytes).coerceAtLeast(0L) else 0L
            bucket.prevTxBytes = tx
            bucket.prevRxBytes = rx

            val txRate = (txDelta * 1000L) / elapsedMs
            val rxRate = (rxDelta * 1000L) / elapsedMs

            val topDomains = synchronized(bucket.metaLock) {
                if (bucket.domainCounts.isNotEmpty()) {
                    bucket.domainCounts.entries
                        .sortedByDescending { it.value }
                        .take(maxExposedDomains)
                        .map { it.key }
                } else if (bucket.recentIpCount > 0) {
                    val out = ArrayList<String>(min(maxFallbackIps, bucket.recentIpCount))
                    val total = bucket.recentIpCount
                    val size = bucket.recentIps.size
                    val startIdx = if (total < size) 0 else bucket.recentIpCursor
                    val takeCount = min(maxFallbackIps, total)
                    for (i in 0 until takeCount) {
                        val pos = (startIdx + total - 1 - i + size) % size
                        val ip = bucket.recentIps[pos]
                        if (ip != 0) out.add(AppTrafficInspector.formatIpv4(ip))
                    }
                    out
                } else {
                    emptyList()
                }
            }

            val isBlocked = meta.canBlock && !meta.isSelfApp && blockedPackages.contains(meta.packageName)
            entries.add(
                AppTrafficEntry(
                    uid = meta.uid,
                    packageName = meta.packageName,
                    appName = meta.appName,
                    isSelfApp = meta.isSelfApp,
                    canBlock = meta.canBlock,
                    isBlocked = isBlocked,
                    txBytes = tx,
                    rxBytes = rx,
                    txBytesPerSec = txRate,
                    rxBytesPerSec = rxRate,
                    blockedDrops = drops,
                    topDomains = topDomains,
                ),
            )
        }

        // Include persisted blocked apps even before they generate packets in the current run
        for (blockedMeta in persistedBlockedEntries) {
            if (!blockedMeta.isSelfApp &&
                blockedMeta.canBlock &&
                !seenPackages.contains(blockedMeta.packageName) &&
                blockedPackages.contains(blockedMeta.packageName)
            ) {
                seenPackages.add(blockedMeta.packageName)
                entries.add(
                    AppTrafficEntry(
                        uid = blockedMeta.uid,
                        packageName = blockedMeta.packageName,
                        appName = blockedMeta.appName,
                        isSelfApp = false,
                        canBlock = true,
                        isBlocked = true,
                        txBytes = 0L,
                        rxBytes = 0L,
                        txBytesPerSec = 0L,
                        rxBytesPerSec = 0L,
                        blockedDrops = 0L,
                        topDomains = emptyList(),
                    ),
                )
            }
        }

        val sorted = entries.sortedWith(
            compareByDescending<AppTrafficEntry> { it.totalBytes }
                .thenByDescending { it.isBlocked }
                .thenByDescending { it.blockedDrops }
                .thenBy { it.appName.lowercase() },
        )

        return AppsTrafficSnapshot(
            entries = sorted,
            blockedPackages = blockedPackages,
            totalBlockedDrops = totalBlockedDrops.get(),
            uidLookupSupported = uidLookupSupported,
            vpnActive = vpnActive,
            updatedAtMs = nowMs,
        )
    }

    @Synchronized
    fun reset() {
        buckets.clear()
        totalBlockedDrops.set(0L)
        prevSnapshotAtMs = 0L
    }
}

/**
 * Android runtime traffic monitor bridging [ConnectivityManager.getConnectionOwnerUid],
 * [PackageManager] metadata resolution, [BlockedAppsStore] enforcement, and 1 Hz [AppsTrafficSnapshot] publishing.
 */
class AndroidAppTrafficMonitor(context: Context) {

    private val appContext: Context = context.applicationContext
    private val pm: PackageManager = appContext.packageManager
    private val cm: ConnectivityManager? =
        appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    private val selfUid: Int = appContext.applicationInfo?.uid ?: -1
    private val selfPkg: String = appContext.packageName.orEmpty()
    private val uidLookupSupported: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

    private val uidCache = ConnUidCache()
    private val tracker = AppTrafficTracker()
    private val metadataCache = ConcurrentHashMap<Int, AppTrafficTracker.AppMetadata>()

    private class WorkerScratch {
        val tuple = AppTrafficInspector.Ipv4TupleScratch()
        val localIpBytes = ByteArray(4)
        val remoteIpBytes = ByteArray(4)
        var lastUid: Int = Process.INVALID_UID
        var lastRemoteIp: Int = 0
        var lastValid: Boolean = false
    }

    private val txReaderScratch = ThreadLocal.withInitial { WorkerScratch() }
    private val txSenderScratch = ThreadLocal.withInitial { WorkerScratch() }
    private val rxDongleScratch = ThreadLocal.withInitial { WorkerScratch() }

    init {
        BlockedAppsStore.ensureInitialized(appContext)
    }

    /**
     * Called on TUN reader thread BEFORE enqueuing a TX packet.
     * Returns true if the owning app is blocked (caller must drop immediately).
     */
    fun inspectTxAndCheckBlocked(packet: ByteArray, offset: Int, len: Int): Boolean {
        val s = txReaderScratch.get()!!
        if (!AppTrafficInspector.parseIpv4Packet(packet, offset, len, isTx = true, out = s.tuple)) {
            return false
        }
        val uid = resolveUidFast(s)
        if (BlockedAppsStore.isUidBlockedFast(uid)) {
            tracker.recordBlockedDrop(uid)
            return true
        }

        var domain: String? = null
        val t = s.tuple
        if (t.protocol == AppTrafficInspector.PROTO_UDP && t.remotePort == 53 && t.payloadLen >= 14) {
            domain = AppTrafficInspector.extractDnsQueryDomain(packet, t.payloadOffset, t.payloadLen)
        } else if (t.protocol == AppTrafficInspector.PROTO_TCP &&
            t.payloadLen >= 43 &&
            (packet[t.payloadOffset].toInt() and 0xFF) == 0x16 &&
            (packet[t.payloadOffset + 5].toInt() and 0xFF) == 0x01
        ) {
            domain = AppTrafficInspector.extractTlsClientHelloSni(packet, t.payloadOffset, t.payloadLen)
        }
        tracker.recordObservedRemote(uid, t.remoteIp, domain)
        return false
    }

    /**
     * Called on VPN TX sender thread right before sending a queued packet.
     * Returns true if allowed to transmit, false if the owning app became blocked while queued.
     */
    fun prepareTxForSend(packet: ByteArray, offset: Int, len: Int): Boolean {
        val s = txSenderScratch.get()!!
        if (!AppTrafficInspector.parseIpv4Packet(packet, offset, len, isTx = true, out = s.tuple)) {
            s.lastValid = false
            return true
        }
        val uid = resolveUidFast(s)
        if (BlockedAppsStore.isUidBlockedFast(uid)) {
            s.lastValid = false
            tracker.recordBlockedDrop(uid)
            return false
        }
        s.lastUid = uid
        s.lastRemoteIp = s.tuple.remoteIp
        s.lastValid = true
        return true
    }

    fun recordPreparedTxSuccess(bytes: Long) {
        val s = txSenderScratch.get() ?: return
        if (!s.lastValid) return
        tracker.recordTx(s.lastUid, bytes, s.lastRemoteIp)
    }

    /**
     * Called on dongle RX thread BEFORE writing decrypted IPv4 packet to TUN.
     * Returns true if the owning app is blocked (caller must drop immediately).
     */
    fun prepareRxAndCheckBlocked(packet: ByteArray, len: Int): Boolean {
        val s = rxDongleScratch.get()!!
        if (!AppTrafficInspector.parseIpv4Packet(packet, 0, len, isTx = false, out = s.tuple)) {
            s.lastValid = false
            return false
        }
        val uid = resolveUidFast(s)
        if (BlockedAppsStore.isUidBlockedFast(uid)) {
            s.lastValid = false
            tracker.recordBlockedDrop(uid)
            return true
        }
        s.lastUid = uid
        s.lastRemoteIp = s.tuple.remoteIp
        s.lastValid = true
        return false
    }

    fun recordPreparedRxSuccess(bytes: Long) {
        val s = rxDongleScratch.get() ?: return
        if (!s.lastValid) return
        tracker.recordRx(s.lastUid, bytes, s.lastRemoteIp)
    }

    fun buildSnapshot(vpnActive: Boolean): AppsTrafficSnapshot {
        val blocked = BlockedAppsStore.currentBlockedPackages(appContext)
        val persistedEntries = resolvePersistedBlockedMetadata(appContext, blocked)
        return tracker.buildSnapshot(
            nowMs = System.currentTimeMillis(),
            blockedPackages = blocked,
            uidLookupSupported = uidLookupSupported,
            vpnActive = vpnActive,
            metadataResolver = ::resolveMetadataForUid,
            persistedBlockedEntries = persistedEntries,
        )
    }

    fun reset() {
        uidCache.clear()
        tracker.reset()
        metadataCache.clear()
    }

    private fun resolveUidFast(s: WorkerScratch): Int {
        val t = s.tuple
        val proto = t.protocol
        if (proto != AppTrafficInspector.PROTO_TCP && proto != AppTrafficInspector.PROTO_UDP) {
            return Process.INVALID_UID
        }
        val now = System.currentTimeMillis()
        val cached = uidCache.get(proto, t.localIp, t.localPort, t.remoteIp, t.remotePort, now)
        if (cached != ConnUidCache.CACHE_MISS) {
            return cached
        }
        val uid = queryConnectivityOwnerUid(s)
        uidCache.put(proto, t.localIp, t.localPort, t.remoteIp, t.remotePort, uid, now)
        if (uid >= 0) {
            // Ensure blockedUidSet knows about this uid immediately if its package was blocked
            val meta = resolveMetadataForUid(uid)
            BlockedAppsStore.registerResolvedUid(uid, meta.packageName)
        }
        return uid
    }

    private fun queryConnectivityOwnerUid(s: WorkerScratch): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return Process.INVALID_UID
        }
        val mgr = cm ?: return Process.INVALID_UID
        val t = s.tuple
        val osProto = when (t.protocol) {
            AppTrafficInspector.PROTO_TCP -> OsConstants.IPPROTO_TCP
            AppTrafficInspector.PROTO_UDP -> OsConstants.IPPROTO_UDP
            else -> return Process.INVALID_UID
        }
        return runCatching {
            AppTrafficInspector.intToIpv4Bytes(t.localIp, s.localIpBytes)
            AppTrafficInspector.intToIpv4Bytes(t.remoteIp, s.remoteIpBytes)
            val localAddr = InetSocketAddress(InetAddress.getByAddress(s.localIpBytes), t.localPort)
            val remoteAddr = InetSocketAddress(InetAddress.getByAddress(s.remoteIpBytes), t.remotePort)
            mgr.getConnectionOwnerUid(osProto, localAddr, remoteAddr)
        }.getOrDefault(Process.INVALID_UID)
    }

    private fun resolveMetadataForUid(uid: Int): AppTrafficTracker.AppMetadata {
        return metadataCache.getOrPut(uid) {
            resolveMetadataUncached(appContext, pm, uid, selfUid, selfPkg)
        }
    }

    companion object {
        fun buildOfflineSnapshot(context: Context): AppsTrafficSnapshot {
            val appCtx = context.applicationContext
            BlockedAppsStore.ensureInitialized(appCtx)
            val blocked = BlockedAppsStore.currentBlockedPackages(appCtx)
            val persisted = resolvePersistedBlockedMetadata(appCtx, blocked)
            val entries = persisted
                .filter { !it.isSelfApp && it.canBlock && blocked.contains(it.packageName) }
                .map { meta ->
                    AppTrafficEntry(
                        uid = meta.uid,
                        packageName = meta.packageName,
                        appName = meta.appName,
                        isSelfApp = false,
                        canBlock = true,
                        isBlocked = true,
                    )
                }
                .sortedBy { it.appName.lowercase() }

            return AppsTrafficSnapshot(
                entries = entries,
                blockedPackages = blocked,
                totalBlockedDrops = 0L,
                uidLookupSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q,
                vpnActive = false,
                updatedAtMs = System.currentTimeMillis(),
            )
        }

        private fun resolvePersistedBlockedMetadata(
            appCtx: Context,
            blockedPackages: Set<String>,
        ): List<AppTrafficTracker.AppMetadata> {
            if (blockedPackages.isEmpty()) return emptyList()
            val pm = appCtx.packageManager
            val selfUid = appCtx.applicationInfo?.uid ?: -1
            val selfPkg = appCtx.packageName.orEmpty()
            return blockedPackages.mapNotNull { pkg ->
                if (pkg == selfPkg) return@mapNotNull null
                if (pkg.startsWith("uid:")) {
                    val uid = pkg.removePrefix("uid:").toIntOrNull() ?: return@mapNotNull null
                    resolveMetadataUncached(appCtx, pm, uid, selfUid, selfPkg)
                } else {
                    val appInfo = runCatching {
                        @Suppress("DEPRECATION")
                        pm.getApplicationInfo(pkg, 0)
                    }.getOrNull()
                    val uid = appInfo?.uid ?: -1
                    val label = appInfo?.let { runCatching { it.loadLabel(pm).toString() }.getOrNull() }
                        ?.takeIf { it.isNotBlank() }
                        ?: pkg
                    AppTrafficTracker.AppMetadata(
                        uid = uid,
                        packageName = pkg,
                        appName = label,
                        isSelfApp = BlockedAppsPolicy.isSelfApp(uid, pkg, selfUid, selfPkg),
                        canBlock = !BlockedAppsPolicy.isSelfApp(uid, pkg, selfUid, selfPkg),
                    )
                }
            }
        }

        private fun resolveMetadataUncached(
            appCtx: Context,
            pm: PackageManager,
            uid: Int,
            selfUid: Int,
            selfPkg: String,
        ): AppTrafficTracker.AppMetadata {
            if (uid < 0) {
                return AppTrafficTracker.AppMetadata(
                    uid = Process.INVALID_UID,
                    packageName = "unattributed",
                    appName = "System / Unattributed",
                    isSelfApp = false,
                    canBlock = false,
                )
            }
            if (uid == selfUid) {
                val selfLabel = runCatching {
                    appCtx.applicationInfo.loadLabel(pm).toString()
                }.getOrNull()?.takeIf { it.isNotBlank() } ?: selfPkg
                return AppTrafficTracker.AppMetadata(
                    uid = uid,
                    packageName = selfPkg,
                    appName = selfLabel,
                    isSelfApp = true,
                    canBlock = false,
                )
            }

            val pkgs = runCatching { pm.getPackagesForUid(uid) }.getOrNull()
            val primaryPkg = pkgs?.firstOrNull()?.takeIf { it.isNotBlank() }
            if (primaryPkg != null) {
                val label = runCatching {
                    @Suppress("DEPRECATION")
                    val info = pm.getApplicationInfo(primaryPkg, 0)
                    info.loadLabel(pm).toString()
                }.getOrNull()?.takeIf { it.isNotBlank() } ?: primaryPkg

                val isSelf = BlockedAppsPolicy.isSelfApp(uid, primaryPkg, selfUid, selfPkg)
                return AppTrafficTracker.AppMetadata(
                    uid = uid,
                    packageName = primaryPkg,
                    appName = label,
                    isSelfApp = isSelf,
                    canBlock = !isSelf,
                )
            }

            val wellKnownLabel = when (uid) {
                0 -> "System (root)"
                1000 -> "Android System"
                1001 -> "Phone / Radio"
                1010 -> "Wi-Fi Subsystem"
                1051 -> "DNS Resolver (netd)"
                else -> runCatching { pm.getNameForUid(uid) }.getOrNull()?.takeIf { it.isNotBlank() }
                    ?: "UID $uid"
            }
            val syntheticPkg = "uid:$uid"
            return AppTrafficTracker.AppMetadata(
                uid = uid,
                packageName = syntheticPkg,
                appName = wellKnownLabel,
                isSelfApp = false,
                canBlock = uid > 0,
            )
        }
    }
}
