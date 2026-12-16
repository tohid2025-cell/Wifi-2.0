package com.example

import com.example.ui.AppsTrafficFormatters
import com.example.usb.AppTrafficInspector
import com.example.usb.AppTrafficTracker
import com.example.usb.BlockedAppsPolicy
import com.example.usb.ConnUidCache
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Mt7601uAppTrafficTest {

    @Test
    fun symmetricIpv4TupleParsingMatchesBetweenTxAndRx() {
        val localIp = byteArrayOf(192.toByte(), 168.toByte(), 1, 50)
        val remoteIp = byteArrayOf(93.toByte(), 184.toByte(), 216.toByte(), 34)
        val txTcpPacket = buildIpv4TcpPacket(
            srcIp = localIp,
            dstIp = remoteIp,
            srcPort = 54321,
            dstPort = 443,
            payload = byteArrayOf(0x16, 0x03, 0x01, 0x00),
        )
        val rxTcpPacket = buildIpv4TcpPacket(
            srcIp = remoteIp,
            dstIp = localIp,
            srcPort = 443,
            dstPort = 54321,
            payload = byteArrayOf(0x16, 0x03, 0x03, 0x00),
        )

        val txScratch = AppTrafficInspector.Ipv4TupleScratch()
        val rxScratch = AppTrafficInspector.Ipv4TupleScratch()

        assertTrue(AppTrafficInspector.parseIpv4Packet(txTcpPacket, 0, txTcpPacket.size, isTx = true, out = txScratch))
        assertTrue(AppTrafficInspector.parseIpv4Packet(rxTcpPacket, 0, rxTcpPacket.size, isTx = false, out = rxScratch))

        assertEquals(AppTrafficInspector.PROTO_TCP, txScratch.protocol)
        assertEquals(txScratch.protocol, rxScratch.protocol)
        assertEquals(txScratch.localIp, rxScratch.localIp)
        assertEquals(txScratch.localPort, rxScratch.localPort)
        assertEquals(txScratch.remoteIp, rxScratch.remoteIp)
        assertEquals(txScratch.remotePort, rxScratch.remotePort)
        assertEquals(54321, txScratch.localPort)
        assertEquals(443, txScratch.remotePort)
        assertEquals(4, txScratch.payloadLen)
    }

    @Test
    fun dnsQueryDomainExtractionHandlesValidQueriesResponsesAndTruncatedPointers() {
        val dnsPayload = buildDnsQueryPayload("Api.GitHub.COM")
        val parsed = AppTrafficInspector.extractDnsQueryDomain(dnsPayload, 0, dnsPayload.size)
        assertEquals("api.github.com", parsed)

        // Response packet (QR=1) must return null
        val responsePayload = dnsPayload.copyOf()
        responsePayload[2] = (responsePayload[2].toInt() or 0x80).toByte()
        assertNull(AppTrafficInspector.extractDnsQueryDomain(responsePayload, 0, responsePayload.size))

        // Compression pointer in QNAME must fail safely
        val pointerPayload = byteArrayOf(
            0x12, 0x34, 0x01, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
            0xC0.toByte(), 0x0C, 0x00, 0x01, 0x00, 0x01,
        )
        assertNull(AppTrafficInspector.extractDnsQueryDomain(pointerPayload, 0, pointerPayload.size))

        // Truncated packet must return null cleanly
        assertNull(AppTrafficInspector.extractDnsQueryDomain(dnsPayload, 0, 15))
    }

    @Test
    fun tlsClientHelloSniExtractionParsesHostAndIgnoresMalformedPayloads() {
        val sniHost = "streaming.example.org"
        val clientHello = buildTlsClientHelloWithSni(sniHost)
        val extracted = AppTrafficInspector.extractTlsClientHelloSni(clientHello, 0, clientHello.size)
        assertEquals(sniHost, extracted)

        // Non-ClientHello handshake (e.g., ServerHello 0x02) -> null
        val serverHello = clientHello.copyOf()
        serverHello[5] = 0x02
        assertNull(AppTrafficInspector.extractTlsClientHelloSni(serverHello, 0, serverHello.size))

        // Truncated ClientHello -> null
        assertNull(AppTrafficInspector.extractTlsClientHelloSni(clientHello, 0, 50))
    }

    @Test
    fun connUidCacheCachesHitsTtlExpiryAndEviction() {
        val cache = ConnUidCache(bucketCount = 4, ways = 2, validTtlMs = 5000L, invalidTtlMs = 500L)
        val now = 10_000L

        assertEquals(
            ConnUidCache.CACHE_MISS,
            cache.get(6, 0x0A000002, 40000, 0x01010101, 443, now),
        )

        cache.put(6, 0x0A000002, 40000, 0x01010101, 443, 10245, now)
        assertEquals(10245, cache.get(6, 0x0A000002, 40000, 0x01010101, 443, now + 1000L))

        // Valid UID expires after validTtlMs
        assertEquals(
            ConnUidCache.CACHE_MISS,
            cache.get(6, 0x0A000002, 40000, 0x01010101, 443, now + 7000L),
        )

        // INVALID_UID (-1) expires quickly after invalidTtlMs
        cache.put(17, 0x0A000002, 50000, 0x08080808, 53, -1, now)
        assertEquals(-1, cache.get(17, 0x0A000002, 50000, 0x08080808, 53, now + 200L))
        assertEquals(
            ConnUidCache.CACHE_MISS,
            cache.get(17, 0x0A000002, 50000, 0x08080808, 53, now + 800L),
        )
    }

    @Test
    fun blockedAppsPolicyProtectsSelfAppAndPreservesOthers() {
        val selfPkg = "com.aistudio.usbswitcher.mtkxqp"
        val selfUid = 10100

        assertTrue(BlockedAppsPolicy.isSelfApp(selfUid, "other.pkg", selfUid, selfPkg))
        assertTrue(BlockedAppsPolicy.isSelfApp(10222, selfPkg, selfUid, selfPkg))
        assertFalse(BlockedAppsPolicy.isSelfApp(10222, "com.android.chrome", selfUid, selfPkg))

        val sanitized = BlockedAppsPolicy.sanitizeBlockedPackages(
            setOf(selfPkg, " com.android.chrome ", "", "org.mozilla.firefox"),
            selfPackageName = selfPkg,
        )
        assertEquals(setOf("com.android.chrome", "org.mozilla.firefox"), sanitized)

        // Attempting to block self-app is rejected
        val afterSelfAttempt = BlockedAppsPolicy.resolveBlockedPackageChange(
            currentBlocked = sanitized,
            packageName = selfPkg,
            uid = selfUid,
            blocked = true,
            selfUid = selfUid,
            selfPackageName = selfPkg,
        )
        assertEquals(sanitized, afterSelfAttempt)

        // Blocking another app succeeds, unblocking removes it
        val afterBlockOther = BlockedAppsPolicy.resolveBlockedPackageChange(
            currentBlocked = sanitized,
            packageName = "com.example.video",
            uid = 10250,
            blocked = true,
            selfUid = selfUid,
            selfPackageName = selfPkg,
        )
        assertTrue(afterBlockOther.contains("com.example.video"))

        val afterUnblock = BlockedAppsPolicy.resolveBlockedPackageChange(
            currentBlocked = afterBlockOther,
            packageName = "com.example.video",
            uid = 10250,
            blocked = false,
            selfUid = selfUid,
            selfPackageName = selfPkg,
        )
        assertFalse(afterUnblock.contains("com.example.video"))
    }

    @Test
    fun appTrafficTrackerComputes1HzRatesTopDomainsFallbackIpAndSortOrder() {
        val tracker = AppTrafficTracker()
        val metaMap = mapOf(
            10100 to AppTrafficTracker.AppMetadata(10100, "com.self.app", "USB Switcher", isSelfApp = true, canBlock = false),
            10201 to AppTrafficTracker.AppMetadata(10201, "com.browser.app", "Browser", isSelfApp = false, canBlock = true),
            10202 to AppTrafficTracker.AppMetadata(10202, "com.chat.app", "Chat", isSelfApp = false, canBlock = true),
            10203 to AppTrafficTracker.AppMetadata(10203, "com.blocked.idle", "Idle Blocked", isSelfApp = false, canBlock = true),
        )
        val persistedBlocked = listOf(
            metaMap.getValue(10203),
        )

        val remoteIp1 = (1 shl 24) or (1 shl 16) or (1 shl 8) or 1 // 1.1.1.1
        val remoteIp2 = (8 shl 24) or (8 shl 16) or (4 shl 8) or 4 // 8.8.4.4

        // First baseline snapshot at t = 1000 ms
        tracker.recordObservedRemote(10201, remoteIp1, "news.example.com")
        tracker.recordObservedRemote(10201, remoteIp1, "news.example.com")
        tracker.recordObservedRemote(10201, remoteIp1, "cdn.example.com")
        tracker.recordTx(10201, 1000L, remoteIp1)
        tracker.recordRx(10201, 4000L, remoteIp1)

        // Chat app has no domain yet -> falls back to remote IPv4
        tracker.recordTx(10202, 500L, remoteIp2)
        tracker.recordRx(10202, 500L, remoteIp2)

        val snap1 = tracker.buildSnapshot(
            nowMs = 1000L,
            blockedPackages = setOf("com.blocked.idle"),
            uidLookupSupported = true,
            vpnActive = true,
            metadataResolver = { uid -> metaMap.getValue(uid) },
            persistedBlockedEntries = persistedBlocked,
        )

        // Order: Browser (5000B) -> Chat (1000B) -> Idle Blocked (0B, blocked)
        assertEquals(listOf("com.browser.app", "com.chat.app", "com.blocked.idle"), snap1.entries.map { it.packageName })
        assertEquals(listOf("news.example.com", "cdn.example.com"), snap1.entries[0].topDomains)
        assertEquals(listOf("8.8.4.4"), snap1.entries[1].topDomains)
        assertTrue(snap1.entries[2].isBlocked)

        // Second snapshot at t = 2000 ms (1 second later): +2048 B TX, +10240 B RX on Browser
        tracker.recordTx(10201, 2048L, remoteIp1)
        tracker.recordRx(10201, 10240L, remoteIp1)
        tracker.recordBlockedDrop(10203)

        val snap2 = tracker.buildSnapshot(
            nowMs = 2000L,
            blockedPackages = setOf("com.blocked.idle"),
            uidLookupSupported = true,
            vpnActive = true,
            metadataResolver = { uid -> metaMap.getValue(uid) },
            persistedBlockedEntries = persistedBlocked,
        )

        val browser = snap2.entries.first { it.packageName == "com.browser.app" }
        assertEquals(3048L, browser.txBytes)
        assertEquals(14240L, browser.rxBytes)
        assertEquals(2048L, browser.txBytesPerSec)
        assertEquals(10240L, browser.rxBytesPerSec)
        assertEquals(1L, snap2.totalBlockedDrops)

        // Verify formatter helpers
        assertEquals("2.0 KB/s", AppsTrafficFormatters.formatSpeed(2048L))
        assertEquals("13.9 KB", AppsTrafficFormatters.formatBytes(14240L))
        assertNotNull(snap2.entries.firstOrNull { it.packageName == "com.blocked.idle" })
    }

    private fun buildIpv4TcpPacket(
        srcIp: ByteArray,
        dstIp: ByteArray,
        srcPort: Int,
        dstPort: Int,
        payload: ByteArray,
    ): ByteArray {
        val totalLen = 20 + 20 + payload.size
        val pkt = ByteArray(totalLen)
        pkt[0] = 0x45 // v4, IHL=20
        pkt[2] = ((totalLen ushr 8) and 0xFF).toByte()
        pkt[3] = (totalLen and 0xFF).toByte()
        pkt[8] = 64
        pkt[9] = 6 // TCP
        srcIp.copyInto(pkt, 12)
        dstIp.copyInto(pkt, 16)
        pkt[20] = ((srcPort ushr 8) and 0xFF).toByte()
        pkt[21] = (srcPort and 0xFF).toByte()
        pkt[22] = ((dstPort ushr 8) and 0xFF).toByte()
        pkt[23] = (dstPort and 0xFF).toByte()
        pkt[32] = 0x50 // 20B TCP header
        payload.copyInto(pkt, 40)
        return pkt
    }

    private fun buildDnsQueryPayload(domain: String): ByteArray {
        val labels = domain.split('.')
        val qnameBytes = mutableListOf<Byte>()
        for (lbl in labels) {
            qnameBytes.add(lbl.length.toByte())
            lbl.encodeToByteArray().forEach { qnameBytes.add(it) }
        }
        qnameBytes.add(0)

        val out = ByteArray(12 + qnameBytes.size + 4)
        out[0] = 0x12
        out[1] = 0x34
        out[2] = 0x01 // RD=1, QR=0
        out[5] = 0x01 // QDCOUNT=1
        qnameBytes.forEachIndexed { idx, b -> out[12 + idx] = b }
        val qTypeOff = 12 + qnameBytes.size
        out[qTypeOff + 1] = 1 // A
        out[qTypeOff + 3] = 1 // IN
        return out
    }

    private fun buildTlsClientHelloWithSni(host: String): ByteArray {
        val hostBytes = host.encodeToByteArray()
        val sniEntryLen = 1 + 2 + hostBytes.size
        val sniListLen = sniEntryLen
        val sniExtDataLen = 2 + sniListLen
        val extTotalLen = 4 + sniExtDataLen

        val bodyLen = 2 + 32 + 1 + 2 + 2 + 1 + 1 + 2 + extTotalLen
        val recordPayloadLen = 4 + bodyLen
        val out = ByteArray(5 + recordPayloadLen)

        out[0] = 0x16 // Handshake
        out[1] = 0x03
        out[2] = 0x01
        out[3] = ((recordPayloadLen ushr 8) and 0xFF).toByte()
        out[4] = (recordPayloadLen and 0xFF).toByte()

        out[5] = 0x01 // ClientHello
        out[6] = ((bodyLen ushr 16) and 0xFF).toByte()
        out[7] = ((bodyLen ushr 8) and 0xFF).toByte()
        out[8] = (bodyLen and 0xFF).toByte()

        var pos = 9
        out[pos++] = 0x03
        out[pos++] = 0x03 // TLS 1.2
        pos += 32 // random
        out[pos++] = 0 // sessionIdLen = 0
        out[pos++] = 0
        out[pos++] = 2 // cipherSuitesLen = 2
        out[pos++] = 0x13
        out[pos++] = 0x01
        out[pos++] = 1 // compMethodsLen = 1
        out[pos++] = 0 // null compression

        out[pos++] = ((extTotalLen ushr 8) and 0xFF).toByte()
        out[pos++] = (extTotalLen and 0xFF).toByte()

        // SNI extension (0x0000)
        out[pos++] = 0x00
        out[pos++] = 0x00
        out[pos++] = ((sniExtDataLen ushr 8) and 0xFF).toByte()
        out[pos++] = (sniExtDataLen and 0xFF).toByte()

        out[pos++] = ((sniListLen ushr 8) and 0xFF).toByte()
        out[pos++] = (sniListLen and 0xFF).toByte()
        out[pos++] = 0x00 // host_name
        out[pos++] = ((hostBytes.size ushr 8) and 0xFF).toByte()
        out[pos++] = (hostBytes.size and 0xFF).toByte()
        hostBytes.copyInto(out, pos)
        return out
    }
}
