package com.example

import com.example.usb.DiagnosisSeverity
import com.example.usb.DiagnosticsAnalyzer
import com.example.usb.DiagnosticsDnsResult
import com.example.usb.DiagnosticsPingLine
import com.example.usb.DiagnosticsRunner
import com.example.usb.DiagnosticsUiState
import com.example.usb.Mt7601uMgmtFrames
import com.example.usb.Mt7601uPassiveScanner
import com.example.usb.Mt7601uProtocol
import com.example.usb.Mt7601uSessionFrames
import com.example.usb.Mt7601uSessionSnapshot
import com.example.usb.Mt7601uVpnPackets
import com.example.usb.Mt7601uVpnSnapshot
import com.example.usb.Mt7601uWpa2CompleteFrames
import com.example.usb.PingTargetStatus
import com.example.usb.SessionConnectionState
import com.example.usb.SpeedDebugController
import com.example.usb.SpeedDebugTelemetry
import com.example.usb.SpeedTestRunner
import com.example.usb.VpnBridgeState
import com.example.usb.WebHealthSiteResult
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class DiagnosticsAndTxQueueTest {

    @Before
    fun setUp() {
        SpeedDebugController.resetCounters()
    }

    @After
    fun tearDown() {
        SpeedDebugController.resetCounters()
    }

    private fun buildIpv4TcpPacket(totalLen: Int, tcpFlags: Int): ByteArray {
        val pkt = ByteArray(totalLen)
        pkt[0] = 0x45 // IPv4, IHL=20
        pkt[2] = ((totalLen ushr 8) and 0xFF).toByte()
        pkt[3] = (totalLen and 0xFF).toByte()
        pkt[9] = 6 // TCP
        pkt[20 + 12] = 0x50 // TCP data offset = 20 bytes
        pkt[20 + 13] = tcpFlags.toByte()
        return pkt
    }

    private fun buildIpv4UdpPacket(totalLen: Int, srcPort: Int, dstPort: Int): ByteArray {
        val pkt = ByteArray(totalLen)
        pkt[0] = 0x45
        pkt[2] = ((totalLen ushr 8) and 0xFF).toByte()
        pkt[3] = (totalLen and 0xFF).toByte()
        pkt[9] = 17 // UDP
        pkt[20] = ((srcPort ushr 8) and 0xFF).toByte()
        pkt[21] = (srcPort and 0xFF).toByte()
        pkt[22] = ((dstPort ushr 8) and 0xFF).toByte()
        pkt[23] = (dstPort and 0xFF).toByte()
        return pkt
    }

    private fun buildIpv4IcmpPacket(): ByteArray {
        val pkt = ByteArray(48)
        pkt[0] = 0x45
        pkt[2] = 0
        pkt[3] = 48
        pkt[9] = 1 // ICMP
        return pkt
    }

    @Test
    fun classifyIpv4AndMpduPriority_distinguishesTcpAckSmallControlAndBulkData() {
        val pureTcpAck = buildIpv4TcpPacket(totalLen = 40, tcpFlags = 0x10)
        val bulkTcpData = buildIpv4TcpPacket(totalLen = 1400, tcpFlags = 0x18)
        val dnsQuery = buildIpv4UdpPacket(totalLen = 72, srcPort = 45000, dstPort = 53)
        val icmpEcho = buildIpv4IcmpPacket()
        val largeUdp = buildIpv4UdpPacket(totalLen = 900, srcPort = 5000, dstPort = 5001)

        assertEquals(Mt7601uVpnPackets.TxPacketPriority.TCP_ACK, Mt7601uVpnPackets.classifyIpv4PacketPriority(pureTcpAck))
        assertEquals(Mt7601uVpnPackets.TxPacketPriority.NORMAL, Mt7601uVpnPackets.classifyIpv4PacketPriority(bulkTcpData))
        assertEquals(Mt7601uVpnPackets.TxPacketPriority.SMALL_CONTROL, Mt7601uVpnPackets.classifyIpv4PacketPriority(dnsQuery))
        assertEquals(Mt7601uVpnPackets.TxPacketPriority.SMALL_CONTROL, Mt7601uVpnPackets.classifyIpv4PacketPriority(icmpEcho))
        assertEquals(Mt7601uVpnPackets.TxPacketPriority.NORMAL, Mt7601uVpnPackets.classifyIpv4PacketPriority(largeUdp))

        val bssid = ByteArray(6) { 0x11 }
        val sta = ByteArray(6) { 0x22 }
        val dst = ByteArray(6) { 0x33 }
        val ackMpdu = Mt7601uVpnPackets.buildProtectedIpv4DataMpdu(bssid, sta, dst, pureTcpAck)
        val dataMpdu = Mt7601uVpnPackets.buildProtectedIpv4DataMpdu(bssid, sta, dst, bulkTcpData)

        assertEquals(Mt7601uVpnPackets.TxPacketPriority.TCP_ACK, Mt7601uVpnPackets.classifyProtectedMpduPriority(ackMpdu))
        assertEquals(Mt7601uVpnPackets.TxPacketPriority.NORMAL, Mt7601uVpnPackets.classifyProtectedMpduPriority(dataMpdu))
    }

    @Test
    fun prioritizedTxQueue_capacity512_prioritizesTcpAckAndDropsOldestLargeOnOverflow() {
        val evictedItems = mutableListOf<String>()
        val queue = Mt7601uVpnPackets.PrioritizedTxQueue<String>(
            capacity = 512,
            onEvict = { evictedItems += it },
        )
        assertEquals(512, queue.capacity)

        // Fill queue completely with 512 large NORMAL packets
        for (i in 0 until 512) {
            val out = queue.offer("bulk-$i", Mt7601uVpnPackets.TxPacketPriority.NORMAL)
            assertTrue(out.accepted)
            assertFalse(out.evictedOldest)
        }
        assertEquals(512, queue.size())

        // Incoming SMALL_CONTROL and TCP_ACK must evict oldest NORMAL packets and NEVER be dropped
        val smallOut = queue.offer("dns-0", Mt7601uVpnPackets.TxPacketPriority.SMALL_CONTROL)
        assertTrue(smallOut.accepted)
        assertTrue(smallOut.evictedOldest)
        assertEquals(512, queue.size())

        val ackOut1 = queue.offer("ack-1", Mt7601uVpnPackets.TxPacketPriority.TCP_ACK)
        val ackOut2 = queue.offer("ack-2", Mt7601uVpnPackets.TxPacketPriority.TCP_ACK)
        assertTrue(ackOut1.accepted && ackOut1.evictedOldest)
        assertTrue(ackOut2.accepted && ackOut2.evictedOldest)
        assertEquals(listOf("bulk-0", "bulk-1", "bulk-2"), evictedItems)

        // Draining order must yield TCP_ACK first, then SMALL_CONTROL, then remaining NORMAL starting at bulk-3
        assertEquals("ack-1", queue.pollImmediate())
        assertEquals("ack-2", queue.pollImmediate())
        assertEquals("dns-0", queue.pollImmediate())
        assertEquals("bulk-3", queue.pollImmediate())
    }

    @Test
    fun speedDebugController_recordsLatenciesQueueDepthDropsAndAuthFailure() {
        SpeedDebugController.recordTxQueueFullDrops(7)
        SpeedDebugController.recordQueueDepth(12)
        SpeedDebugController.recordQueueDepth(48)
        SpeedDebugController.recordUsbReadLatencyNs(1_500_000L)
        SpeedDebugController.recordUsbWriteLatencyNs(2_500_000L)
        SpeedDebugController.recordPacketProcessingLatencyNs(500_000L)
        SpeedDebugController.recordVpnTunLatencyNs(3_000_000L)
        SpeedDebugController.reportDeauthOrHandshakeFailure("M3_MIC: fail")

        val snap = SpeedDebugController.tickMbpsWindow(nowMs = 2_000L)
        assertEquals(7L, snap.txQueueFullDrops)
        assertEquals(7L, snap.drops)
        assertEquals(30.0, snap.queueDepthAvg, 0.01)
        assertEquals(48, snap.queueDepthMax)
        assertEquals(1.5, snap.usbReadAvgMs, 0.05)
        assertEquals(2.5, snap.usbWriteMaxMs, 0.05)
        assertEquals(0.5, snap.packetProcAvgMs, 0.05)
        assertEquals(3.0, snap.vpnTunAvgMs, 0.05)
        assertTrue(snap.deauthOrHandshakeFailed)
        assertEquals("M3_MIC: fail", snap.lastAuthFailureDetail)
    }

    @Test
    fun diagnosticsAnalyzer_evaluatesAllRulesAndFormatsCopyReport() {
        val diag = DiagnosticsUiState(
            running = false,
            phase = "Completed",
            downloadMbps = 12.4,
            uploadMbps = 3.1,
            routerPing = DiagnosticsPingLine("Router", "192.168.1.1", sent = 5, received = 5, lossPercent = 0.0, minMs = 8.0, avgMs = 15.0, maxMs = 24.0, status = PingTargetStatus.PASS),
            cloudflarePing = DiagnosticsPingLine("Cloudflare DNS", "1.1.1.1", sent = 5, received = 5, lossPercent = 0.0, minMs = 20.0, avgMs = 25.0, maxMs = 30.0, status = PingTargetStatus.PASS),
            googlePing = DiagnosticsPingLine("Google DNS", "8.8.8.8", sent = 5, received = 0, lossPercent = 100.0, status = PingTargetStatus.FAIL),
            dnsResult = DiagnosticsDnsResult(status = PingTargetStatus.FAIL, detail = "timeout"),
        )
        val session = Mt7601uSessionSnapshot(
            state = SessionConnectionState.CONNECTED,
            ssid = "OfficeWifi",
            apRssiDbm = -58,
            currentTxRateMbps = 54,
            uptimeSec = 42L,
        )
        val vpn = Mt7601uVpnSnapshot(
            state = VpnBridgeState.ACTIVE,
            txDropQueueFull = 5L,
            txErrors = 1L,
            uptimeSec = 40L,
        )
        val telemetry = SpeedDebugTelemetry(
            totalTxPackets = 200L,
            txRetries = 9L,
            rxErrors = 2L,
            drops = 560L,
            txQueueFullDrops = 5L,
            rxDropBroadcastOther = 320L,
            rxDropIpv6 = 180L,
            rxDropDecrypt = 45L,
            rxDropQueue = 10L,
            rxDropMalformed = 5L,
            queueDepthAvg = 14.5,
            queueDepthMax = 64,
            usbReadAvgMs = 0.25,
            usbReadMaxMs = 0.90,
            usbReadIdleWaitAvgMs = 42.5,
            usbReadIdleWaitMaxMs = 120.0,
            usbWriteAvgMs = 2.1,
            usbWriteMaxMs = 8.0,
            usbWritePerTransferAvgMs = 4.2,
            usbWritePerTransferMaxMs = 9.5,
            txPacketsPerTransferAvg = 5.4,
            packetProcAvgMs = 6.5,
            packetProcMaxMs = 18.0,
            vpnTunAvgMs = 1.1,
            vpnTunMaxMs = 3.5,
            deauthOrHandshakeFailed = true,
            lastAuthFailureDetail = "AUTH: status=15",
            activePhyLabel = "OFDM",
            activeRateMbps = 54,
        )

        // At -58 dBm, high router ping + full queue must diagnose bufferbloat, NOT weak_wifi
        val issues = DiagnosticsAnalyzer.analyze(diag, session, vpn, telemetry)
        val ids = issues.map { it.id }
        assertTrue(ids.contains("auth_or_deauth"))
        assertTrue(ids.contains("usb_errors"))
        assertTrue(ids.contains("router_no_internet"))
        assertTrue(ids.contains("tx_queue_full"))
        assertTrue(ids.contains("dns_problem"))
        assertTrue(ids.contains("bufferbloat"))
        assertFalse(ids.contains("weak_wifi"))
        assertTrue(ids.contains("phone_processing_slow"))
        assertTrue(ids.contains("legacy_54m"))
        assertEquals(1, issues.count { it.isBiggestBottleneck })
        assertEquals("auth_or_deauth", issues.first { it.isBiggestBottleneck }.id)

        // When signal drops below -75 dBm, weak_wifi IS diagnosed
        val weakSignalIssues = DiagnosticsAnalyzer.analyze(
            diag,
            session.copy(apRssiDbm = -80),
            vpn,
            telemetry,
        )
        assertTrue(weakSignalIssues.any { it.id == "weak_wifi" })
        assertFalse(weakSignalIssues.any { it.id == "bufferbloat" })

        val report = DiagnosticsAnalyzer.formatCopyReport(diag, session, vpn, telemetry, issues)
        assertTrue(report.contains("12.40 Mbps"))
        assertTrue(report.contains("3.10 Mbps"))
        assertTrue(report.contains("TX queueFull drops=5"))
        assertTrue(report.contains("Packets per transfer (avg)=5.4 (1.0 means aggregation is off)"))
        assertTrue(report.contains("RX drops breakdown: broadcast/other-network=320 | IPv6=180 | decrypt=45 | queue=10 (TX queue=5) | malformed=5"))
        assertTrue(report.contains("USB read (data processing): 0.25 ms avg / 0.90 ms max"))
        assertTrue(report.contains("USB read idle wait: 42.50 ms avg / 120.00 ms max"))
        assertTrue(report.contains("USB write time per transfer: 4.20 ms avg / 9.50 ms max"))
        assertTrue(report.contains("[BIGGEST BOTTLENECK]"))
        assertTrue(report.contains("Wrong password or router rejected the connection."))
        assertTrue(report.contains("Sending to the dongle is too slow, packets are being dropped."))
        assertTrue(report.contains("Router ping is high because the send queue is full (bufferbloat), not weak signal."))

        // Healthy case
        val healthyDiag = DiagnosticsUiState(
            routerPing = DiagnosticsPingLine("Router", "192.168.1.1", sent = 5, received = 5, lossPercent = 0.0, minMs = 2.0, avgMs = 3.5, maxMs = 5.0, status = PingTargetStatus.PASS),
            cloudflarePing = DiagnosticsPingLine("Cloudflare DNS", "1.1.1.1", sent = 5, received = 5, lossPercent = 0.0, minMs = 12.0, avgMs = 15.0, maxMs = 19.0, status = PingTargetStatus.PASS),
            googlePing = DiagnosticsPingLine("Google DNS", "8.8.8.8", sent = 5, received = 5, lossPercent = 0.0, minMs = 14.0, avgMs = 16.0, maxMs = 21.0, status = PingTargetStatus.PASS),
            dnsResult = DiagnosticsDnsResult(status = PingTargetStatus.PASS, detail = "resolved"),
        )
        val healthyIssues = DiagnosticsAnalyzer.analyze(
            healthyDiag,
            session.copy(currentTxRateMbps = 65),
            Mt7601uVpnSnapshot(state = VpnBridgeState.ACTIVE),
            SpeedDebugTelemetry(activePhyLabel = "HT MCS 7 (20MHz)", activeRateMbps = 65),
        )
        assertEquals(1, healthyIssues.size)
        assertEquals(DiagnosisSeverity.OK, healthyIssues.first().severity)
        assertFalse(healthyIssues.first().isBiggestBottleneck)
    }

    @Test
    fun packAggregatedTxBatch_chainsNextVldAndRespectsMaxTransferSize() {
        val bssid = byteArrayOf(0x70, 0x4F, 0x57, 0x55, 0x6E, 0x88.toByte())
        val sta = byteArrayOf(0x02, 0x11, 0x22, 0x33, 0x44, 0x55)
        val dst = byteArrayOf(0x70, 0x4F, 0x57, 0x55, 0x6E, 0x88.toByte())

        val pkts = (1..5).map { idx ->
            val ipv4 = buildIpv4TcpPacket(totalLen = 1400, tcpFlags = 0x18)
            val mpdu = Mt7601uVpnPackets.buildProtectedIpv4DataMpdu(bssid, sta, dst, ipv4)
            Mt7601uWpa2CompleteFrames.buildProtectedTxPacketWithAck(
                mpdu = mpdu,
                wcid = 1,
                pktId = idx,
                rateCtl = 0x4007,
            )
        }

        // Pack 3 packets inside 5000 B cap
        val packed = Mt7601uSessionFrames.packAggregatedTxBatch(pkts, maxTransferBytes = 5000)
        assertEquals(3, packed.packetCount)
        val expectedLen = (pkts[0].size - 4) + (pkts[1].size - 4) + (pkts[2].size - 4) + 4
        assertEquals(expectedLen, packed.transferBytes.size)
        assertTrue(packed.transferBytes.size <= 5000)

        // Walk each descriptor in the packed USB transfer and verify NEXT_VLD + length chaining
        var off = 0
        for (i in 0 until 3) {
            val txInfo = Mt7601uProtocol.decodeLe32(packed.transferBytes, off)
            val dmaBodyLen = txInfo and 0xFFFF
            val hasNextVld = (txInfo and Mt7601uSessionFrames.MT_TXD_PKT_INFO_NEXT_VLD) != 0
            assertEquals(i < 2, hasNextVld)
            assertEquals(pkts[i].size - 8, dmaBodyLen)
            off += 4 + dmaBodyLen
        }
        assertEquals(expectedLen - 4, off)
        // Final 4 bytes must be the zero terminator
        assertEquals(0, Mt7601uProtocol.decodeLe32(packed.transferBytes, off))
    }

    @Test
    fun prioritizedTxQueue_drainWhileFits_preservesPriorityAndByteCap() {
        val queue = Mt7601uVpnPackets.PrioritizedTxQueue<ByteArray>(capacity = 512)
        queue.offer(ByteArray(1400), Mt7601uVpnPackets.TxPacketPriority.NORMAL)
        queue.offer(ByteArray(1400), Mt7601uVpnPackets.TxPacketPriority.NORMAL)
        queue.offer(ByteArray(80), Mt7601uVpnPackets.TxPacketPriority.TCP_ACK)

        val drained = mutableListOf<ByteArray>()
        val count = queue.drainWhileFits(
            maxAdditionalItems = 10,
            remainingSegmentBudget = 1600,
            segmentSizeOf = { it.size },
            dest = drained,
        )
        // Fits TCP_ACK (80 B) + one NORMAL (1400 B) = 1480 <= 1600; second NORMAL stays queued
        assertEquals(2, count)
        assertEquals(80, drained[0].size)
        assertEquals(1400, drained[1].size)
        assertEquals(1, queue.size())
    }

    @Test
    fun parseSessionRxBuffer_parsesMultipleConcatenatedSegmentsInLargeRead() {
        val chipMac = byteArrayOf(0x02, 0x11, 0x22, 0x33, 0x44, 0x55)
        val apBssid = byteArrayOf(0x70, 0x4F, 0x57, 0x55, 0x6E, 0x88.toByte())
        val ipv4 = buildIpv4TcpPacket(totalLen = 40, tcpFlags = 0x10)

        fun buildRxSegment(): ByteArray {
            // Unencrypted decrypted-marked Data frame (FromDS=1, Protected=1) with LLC/SNAP IPv4
            val mpdu = ByteArray(24 + 8 + ipv4.size)
            mpdu[0] = 0x08
            mpdu[1] = 0x42 // FromDS=1, Protected=1
            chipMac.copyInto(mpdu, destinationOffset = 4)  // RA=chipMac
            apBssid.copyInto(mpdu, destinationOffset = 10) // TA=apBssid
            apBssid.copyInto(mpdu, destinationOffset = 16) // SA=apBssid
            Mt7601uWpa2CompleteFrames.formatIpv4(byteArrayOf(8, 8, 8, 8), 0) // no-op
            byteArrayOf(0xAA.toByte(), 0xAA.toByte(), 0x03, 0x00, 0x00, 0x00, 0x08, 0x00)
                .copyInto(mpdu, destinationOffset = 24)
            ipv4.copyInto(mpdu, destinationOffset = 32)

            val mpduPadded = (mpdu.size + 3) and 3.inv()
            val segLen = 4 + Mt7601uPassiveScanner.MT_RXWI_SIZE + mpduPadded + 4
            val dmaLen = segLen - Mt7601uPassiveScanner.MT_DMA_HDRS
            val seg = ByteArray(segLen)
            // DMA len at 0..1
            Mt7601uProtocol.writeLe32(seg, 0, dmaLen and 0xFFFF)
            // rxinfo at offset 4: DECRYPT (BIT(16))
            val rxinfo = Mt7601uWpa2CompleteFrames.MT_RXINFO_DECRYPT
            Mt7601uProtocol.writeLe32(seg, 4, rxinfo)
            // rxwi ctl at offset 8: mpdu_len in bits 27:16
            Mt7601uProtocol.writeLe32(seg, 8, (mpdu.size and 0xFFF) shl 16)
            mpdu.copyInto(seg, destinationOffset = 4 + Mt7601uPassiveScanner.MT_RXWI_SIZE)
            // FCE info at segLen - 4 is 0 (DMA_PACKET)
            return seg
        }

        val seg = buildRxSegment()
        val bigUrb = ByteArray(32768)
        var pos = 0
        repeat(3) {
            seg.copyInto(bigUrb, destinationOffset = pos)
            pos += seg.size
        }
        // Append 64-byte all-zero trailing padding
        val totalLen = pos + 64

        val parsed = Mt7601uSessionFrames.parseSessionRxBuffer(
            buffer = bigUrb,
            length = totalLen,
            chipMac = chipMac,
            apBssid = apBssid,
            ourIpBytes = byteArrayOf(192.toByte(), 168.toByte(), 1, 50),
        )
        assertEquals(3, parsed.framesInUrb)
        assertEquals(0, parsed.malformedSegments)
        assertEquals(3, parsed.tunIpv4Packets.size)
    }

    @Test
    fun speedTestRunner_alwaysResolvesHttpsPublicUrls() {
        val (dlDefault, ulDefault) = SpeedTestRunner.resolveHttpsSpeedTestUrls("")
        assertEquals("https://speed.cloudflare.com/__down?bytes=25000000", dlDefault)
        assertEquals("https://speed.cloudflare.com/__up", ulDefault)

        val (dlRouter, ulRouter) = SpeedTestRunner.resolveHttpsSpeedTestUrls("http://192.168.1.1/")
        assertTrue(dlRouter.startsWith("https://"))
        assertFalse(dlRouter.contains("192.168.1.1"))
        assertEquals("https://speed.cloudflare.com/__up", ulRouter)

        val (dlBare, ulBare) = SpeedTestRunner.resolveHttpsSpeedTestUrls("speed.cloudflare.com/__down?bytes=10000000")
        assertEquals("https://speed.cloudflare.com/__down?bytes=10000000", dlBare)
        assertEquals("https://speed.cloudflare.com/__up", ulBare)
    }

    @Test
    fun speedDebugController_tracksPerTransferLatencyAndPacketsPerTransfer() {
        SpeedDebugController.recordTxTransferMetrics(durationNs = 4_000_000L, packetCount = 4)
        SpeedDebugController.recordTxTransferMetrics(durationNs = 8_000_000L, packetCount = 8)
        val snap = SpeedDebugController.tickMbpsWindow(nowMs = 1_500L)
        assertEquals(6.0, snap.usbWritePerTransferAvgMs, 0.05)
        assertEquals(8.0, snap.usbWritePerTransferMaxMs, 0.05)
        assertEquals(6.0, snap.txPacketsPerTransferAvg, 0.05)
        assertEquals(12L, snap.totalTxPackets)
    }

    @Test
    fun diagnosticsAnalyzer_smallBurstDropsWithFastUsb_diagnosesBurstStartNotSlowSending() {
        val diag = DiagnosticsUiState(
            routerPing = DiagnosticsPingLine("Router", "192.168.1.1", sent = 5, received = 5, lossPercent = 0.0, minMs = 2.0, avgMs = 4.0, maxMs = 6.0, status = PingTargetStatus.PASS),
            cloudflarePing = DiagnosticsPingLine("Cloudflare DNS", "1.1.1.1", sent = 5, received = 5, lossPercent = 0.0, minMs = 10.0, avgMs = 12.0, maxMs = 15.0, status = PingTargetStatus.PASS),
            googlePing = DiagnosticsPingLine("Google DNS", "8.8.8.8", sent = 5, received = 5, lossPercent = 0.0, minMs = 11.0, avgMs = 13.0, maxMs = 16.0, status = PingTargetStatus.PASS),
            dnsResult = DiagnosticsDnsResult(status = PingTargetStatus.PASS, detail = "resolved"),
        )
        val session = Mt7601uSessionSnapshot(
            state = SessionConnectionState.CONNECTED,
            currentTxRateMbps = 65,
        )
        val vpn = Mt7601uVpnSnapshot(
            state = VpnBridgeState.ACTIVE,
            txPackets = 5_000L,
            txDropQueueFull = 5L, // 0.1% <= 1.0%
        )
        val fastUsbTelemetry = SpeedDebugTelemetry(
            totalTxPackets = 5_000L,
            txQueueFullDrops = 5L,
            usbWritePerTransferAvgMs = 0.8, // <= 2.0 ms
            activePhyLabel = "HT MCS 7 (20MHz)",
            activeRateMbps = 65,
        )

        val burstIssues = DiagnosticsAnalyzer.analyze(diag, session, vpn, fastUsbTelemetry)
        assertFalse(burstIssues.any { it.id == "tx_queue_full" })
        val burst = burstIssues.firstOrNull { it.id == "tx_queue_burst_start" }
        assertTrue(burst != null)
        assertEquals("Short burst overflow at test start.", burst!!.headline)

        // When drop ratio exceeds 1%, even with fast USB it flags tx_queue_full
        val highRatioIssues = DiagnosticsAnalyzer.analyze(
            diag,
            session,
            vpn.copy(txPackets = 200L, txDropQueueFull = 5L),
            fastUsbTelemetry.copy(totalTxPackets = 200L),
        )
        assertTrue(highRatioIssues.any { it.id == "tx_queue_full" })
        assertFalse(highRatioIssues.any { it.id == "tx_queue_burst_start" })
    }

    @Test
    fun speedDebugController_tracksUsbReadIdleWaitSeparatelyAndRxDropBreakdown() {
        SpeedDebugController.recordUsbReadLatencyNs(300_000L)       // 0.3 ms processing
        SpeedDebugController.recordUsbReadIdleWaitNs(95_000_000L) // 95 ms idle wait
        SpeedDebugController.recordRxDropBreakdown(
            broadcastOrOther = 320L,
            ipv6 = 180L,
            decrypt = 45L,
            rxQueue = 10L,
            malformed = 5L,
        )

        val snap = SpeedDebugController.tickMbpsWindow(nowMs = 3_000L)
        assertEquals(0.3, snap.usbReadAvgMs, 0.05)
        assertEquals(95.0, snap.usbReadIdleWaitAvgMs, 0.5)
        assertEquals(560L, snap.drops)
        assertEquals(320L, snap.rxDropBroadcastOther)
        assertEquals(180L, snap.rxDropIpv6)
        assertEquals(45L, snap.rxDropDecrypt)
        assertEquals(10L, snap.rxDropQueue)
        assertEquals(5L, snap.rxDropMalformed)
    }

    @Test
    fun speedTestRunner_uses4ParallelConnectionsAnd25MbTarget() {
        assertEquals(4, SpeedTestRunner.PARALLEL_CONNECTIONS)
        assertEquals(25_000_000L, SpeedTestRunner.TARGET_TRANSFER_BYTES)
    }

    @Test
    fun diagnosticsAnalyzer_doesNotDiagnoseBufferbloatWhenQueueAvgIsZero() {
        val diag = DiagnosticsUiState(
            routerPing = DiagnosticsPingLine("Router", "192.168.1.1", sent = 5, received = 5, lossPercent = 0.0, minMs = 12.0, avgMs = 18.0, maxMs = 25.0, status = PingTargetStatus.PASS),
            cloudflarePing = DiagnosticsPingLine("Cloudflare DNS", "1.1.1.1", sent = 5, received = 5, lossPercent = 0.0, minMs = 20.0, avgMs = 25.0, maxMs = 30.0, status = PingTargetStatus.PASS),
            googlePing = DiagnosticsPingLine("Google DNS", "8.8.8.8", sent = 5, received = 5, lossPercent = 0.0, minMs = 21.0, avgMs = 26.0, maxMs = 31.0, status = PingTargetStatus.PASS),
            dnsResult = DiagnosticsDnsResult(status = PingTargetStatus.PASS, detail = "resolved"),
        )
        val session = Mt7601uSessionSnapshot(
            state = SessionConnectionState.CONNECTED,
            ssid = "OfficeWifi",
            apRssiDbm = -55,
            currentTxRateMbps = 65,
            currentPhyMode = "HT MCS7",
        )
        val vpn = Mt7601uVpnSnapshot(state = VpnBridgeState.ACTIVE, txPackets = 5_000L, txDropQueueFull = 2L)

        // Even if queueDepthMax >= 16 or txQueueFullDrops > 0, queueDepthAvg == 0.0 must NOT report bufferbloat
        val zeroAvgIssues = DiagnosticsAnalyzer.analyze(
            diag = diag,
            session = session,
            vpn = vpn,
            telemetry = SpeedDebugTelemetry(
                totalTxPackets = 5_000L,
                txQueueFullDrops = 2L,
                queueDepthAvg = 0.0,
                queueDepthMax = 32,
                activePhyLabel = "HT MCS7",
                activeRateMbps = 65,
            ),
        )
        assertFalse(zeroAvgIssues.any { it.id == "bufferbloat" })

        // When queueDepthAvg is genuinely high (>= 4.0), bufferbloat IS reported
        val highAvgIssues = DiagnosticsAnalyzer.analyze(
            diag = diag,
            session = session,
            vpn = vpn,
            telemetry = SpeedDebugTelemetry(
                totalTxPackets = 5_000L,
                txQueueFullDrops = 2L,
                queueDepthAvg = 6.5,
                queueDepthMax = 32,
                activePhyLabel = "HT MCS7",
                activeRateMbps = 65,
            ),
        )
        assertTrue(highAvgIssues.any { it.id == "bufferbloat" })
    }

    @Test
    fun diagnosticsAnalyzer_linkInfoAndLegacyRuleUseSessionCurrentPhyMode() {
        val diag = DiagnosticsUiState(
            routerPing = DiagnosticsPingLine("Router", "192.168.1.1", sent = 5, received = 5, lossPercent = 0.0, minMs = 2.0, avgMs = 3.0, maxMs = 4.0, status = PingTargetStatus.PASS),
            cloudflarePing = DiagnosticsPingLine("Cloudflare DNS", "1.1.1.1", sent = 5, received = 5, lossPercent = 0.0, minMs = 10.0, avgMs = 12.0, maxMs = 15.0, status = PingTargetStatus.PASS),
            googlePing = DiagnosticsPingLine("Google DNS", "8.8.8.8", sent = 5, received = 5, lossPercent = 0.0, minMs = 11.0, avgMs = 13.0, maxMs = 16.0, status = PingTargetStatus.PASS),
            dnsResult = DiagnosticsDnsResult(status = PingTargetStatus.PASS, detail = "resolved"),
        )
        val htSession = Mt7601uSessionSnapshot(
            state = SessionConnectionState.CONNECTED,
            ssid = "OfficeWifi",
            apRssiDbm = -52,
            currentTxRateMbps = 65,
            currentPhyMode = "HT MCS7",
        )
        val htIssues = DiagnosticsAnalyzer.analyze(
            diag = diag,
            session = htSession,
            vpn = Mt7601uVpnSnapshot(state = VpnBridgeState.ACTIVE),
            telemetry = SpeedDebugTelemetry(activePhyLabel = "OFDM", activeRateMbps = 54),
        )
        assertFalse(htIssues.any { it.id == "legacy_54m" })
        val htReport = DiagnosticsAnalyzer.formatCopyReport(
            diag = diag,
            session = htSession,
            vpn = Mt7601uVpnSnapshot(state = VpnBridgeState.ACTIVE),
            telemetry = SpeedDebugTelemetry(activePhyLabel = "OFDM", activeRateMbps = 54),
            issues = htIssues,
        )
        assertTrue(htReport.contains("TX Rate: 65 Mbps (HT MCS7)"))

        val ofdmSession = htSession.copy(currentTxRateMbps = 54, currentPhyMode = "OFDM")
        val ofdmIssues = DiagnosticsAnalyzer.analyze(
            diag = diag,
            session = ofdmSession,
            vpn = Mt7601uVpnSnapshot(state = VpnBridgeState.ACTIVE),
            telemetry = SpeedDebugTelemetry(activePhyLabel = "OFDM", activeRateMbps = 54),
        )
        assertTrue(ofdmIssues.any { it.id == "legacy_54m" })
        val ofdmReport = DiagnosticsAnalyzer.formatCopyReport(
            diag = diag,
            session = ofdmSession.copy(
                htTag45Sent = true,
                apHtSummary = "20MHz 1x1 no-SGI mcs0=0xFF",
                assocStatusText = "0 (OK, Tag 45+61)",
                activeRateCtlHex = "0x4007",
                rateFallbackReason = "MCS3 ack fail",
                htRatesEnabledRuntime = true,
                perRateTxStats = "HT MCS5: 12 ok / 6 fail | OFDM 54: 20 ok / 0 fail",
            ),
            vpn = Mt7601uVpnSnapshot(state = VpnBridgeState.ACTIVE),
            telemetry = SpeedDebugTelemetry(activePhyLabel = "OFDM", activeRateMbps = 54),
            issues = ofdmIssues,
        )
        assertTrue(ofdmReport.contains("TX Rate: 54 Mbps (OFDM)"))
        assertTrue(ofdmReport.contains("Tag 45 sent: yes"))
        assertTrue(ofdmReport.contains("apHtSummary: 20MHz 1x1 no-SGI mcs0=0xFF"))
        assertTrue(ofdmReport.contains("assoc status: 0 (OK, Tag 45+61)"))
        assertTrue(ofdmReport.contains("rate_ctl: 0x4007"))
        assertTrue(ofdmReport.contains("fallback reason: MCS3 ack fail"))
        assertTrue(ofdmReport.contains("htRatesEnabled: true"))
        assertTrue(ofdmReport.contains("Per-rate TX stats: HT MCS5: 12 ok / 6 fail | OFDM 54: 20 ok / 0 fail"))
    }

    @Test
    fun shortTxQueuePreservesTcpAcksAndDnsUnderBulkFlood() {
        val queue = Mt7601uVpnPackets.PrioritizedTxQueue<Int>(
            capacity = 64,
            isProtected = { it in 1000..1999 },
            criticalOverflowSlack = 32,
        )
        // Flood with 64 bulk frames
        for (i in 1..64) {
            val res = queue.offer(i, Mt7601uVpnPackets.TxPacketPriority.NORMAL)
            assertTrue(res.accepted)
        }
        assertEquals(64, queue.size())

        // Incoming DNS & TCP ACK evict oldest bulk packets (1, 2) and are accepted without drop
        val dnsOffer = queue.offer(1001, Mt7601uVpnPackets.TxPacketPriority.SMALL_CONTROL)
        assertTrue(dnsOffer.accepted)
        assertTrue(dnsOffer.evictedOldest)

        val ackOffer = queue.offer(1002, Mt7601uVpnPackets.TxPacketPriority.TCP_ACK)
        assertTrue(ackOffer.accepted)
        assertTrue(ackOffer.evictedOldest)

        // When only critical items fill capacity, new critical items still enter bounded slack; bulk is rejected
        val queueOnlyCritical = Mt7601uVpnPackets.PrioritizedTxQueue<Int>(
            capacity = 2,
            isProtected = { it in 1000..1999 },
            criticalOverflowSlack = 2,
        )
        assertTrue(queueOnlyCritical.offer(1001, Mt7601uVpnPackets.TxPacketPriority.TCP_ACK).accepted)
        assertTrue(queueOnlyCritical.offer(1002, Mt7601uVpnPackets.TxPacketPriority.SMALL_CONTROL).accepted)
        val slackOffer = queueOnlyCritical.offer(1003, Mt7601uVpnPackets.TxPacketPriority.TCP_ACK)
        assertTrue(slackOffer.accepted)
        assertFalse(slackOffer.evictedOldest)
        assertFalse(queueOnlyCritical.offer(2001, Mt7601uVpnPackets.TxPacketPriority.NORMAL).accepted)

        // Poll order: TCP_ACK (1002), SMALL_CONTROL/DNS (1001), remaining oldest NORMAL (3)
        assertEquals(1002, queue.pollImmediate())
        assertEquals(1001, queue.pollImmediate())
        assertEquals(3, queue.pollImmediate())
    }

    @Test
    fun diagnosticsReportIncludesWebTrafficAndRxAnomalyCounters() {
        val diag = DiagnosticsUiState(
            routerPing = DiagnosticsPingLine("Router", "192.168.1.1", sent = 5, received = 5, lossPercent = 0.0, minMs = 2.0, avgMs = 3.0, maxMs = 4.0, status = PingTargetStatus.PASS),
            cloudflarePing = DiagnosticsPingLine("Cloudflare DNS", "1.1.1.1", sent = 5, received = 5, lossPercent = 0.0, minMs = 12.0, avgMs = 15.0, maxMs = 19.0, status = PingTargetStatus.PASS),
            googlePing = DiagnosticsPingLine("Google DNS", "8.8.8.8", sent = 5, received = 5, lossPercent = 0.0, minMs = 14.0, avgMs = 16.0, maxMs = 21.0, status = PingTargetStatus.PASS),
            dnsResult = DiagnosticsDnsResult(status = PingTargetStatus.PASS, detail = "resolved"),
        )
        val session = Mt7601uSessionSnapshot(
            state = SessionConnectionState.CONNECTED,
            ssid = "OpenCafe",
            apRssiDbm = -55,
            currentTxRateMbps = 65,
            currentPhyMode = "HT MCS7",
        )
        val telemetry = SpeedDebugTelemetry(
            activeRateMbps = 65,
            activePhyLabel = "HT MCS7",
            txDnsPackets = 12L,
            rxDnsPackets = 11L,
            txQuicUdp443 = 44L,
            rxQuicUdp443 = 40L,
            txMssClamped = 8L,
            rxMssClamped = 7L,
            txIpv4Fragmented = 2L,
            rxIpv4Fragments = 3L,
            txIcmpFragNeededSent = 1L,
            txAckOrDnsDrops = 0L,
            txDropIpv6 = 5L,
            rxAmsduDecoded = 6L,
            rxAmsduSubframes = 14L,
            rxFragReassembled = 1L,
            rxFragDrops = 0L,
            rxDupDrops = 2L,
            rxChecksumErrors = 0L,
        )
        val report = DiagnosticsAnalyzer.formatCopyReport(
            diag = diag,
            session = session,
            vpn = Mt7601uVpnSnapshot(state = VpnBridgeState.ACTIVE),
            telemetry = telemetry,
            issues = DiagnosticsAnalyzer.analyze(diag, session, Mt7601uVpnSnapshot(state = VpnBridgeState.ACTIVE), telemetry),
        )
        assertTrue(report.contains("DNS tx/rx=12/11"))
        assertTrue(report.contains("QUIC(443) tx/rx=44/40"))
        assertTrue(report.contains("MSS clamped tx/rx=8/7"))
        assertTrue(report.contains("RX A-MSDU=6(14 sub)"))
        assertTrue(report.contains("RX fragReasm=1 fragDrops=0 dupDrops=2"))
    }

    private fun finalizeIpv4AndTcpChecksums(pkt: ByteArray) {
        val ihl = (pkt[0].toInt() and 0x0F) * 4
        val totalLen = ((pkt[2].toInt() and 0xFF) shl 8) or (pkt[3].toInt() and 0xFF)
        pkt[10] = 0
        pkt[11] = 0
        var ipSum = 0
        var i = 0
        while (i + 1 < ihl) {
            ipSum += ((pkt[i].toInt() and 0xFF) shl 8) or (pkt[i + 1].toInt() and 0xFF)
            i += 2
        }
        while ((ipSum ushr 16) != 0) ipSum = (ipSum and 0xFFFF) + (ipSum ushr 16)
        val ipCsum = ipSum.inv() and 0xFFFF
        pkt[10] = ((ipCsum ushr 8) and 0xFF).toByte()
        pkt[11] = (ipCsum and 0xFF).toByte()

        val proto = pkt[9].toInt() and 0xFF
        val l4Len = totalLen - ihl
        if (proto == 6 && l4Len >= 20) {
            pkt[ihl + 16] = 0
            pkt[ihl + 17] = 0
            var sum = 0
            for (k in 0 until 4 step 2) {
                sum += ((pkt[12 + k].toInt() and 0xFF) shl 8) or (pkt[13 + k].toInt() and 0xFF)
                sum += ((pkt[16 + k].toInt() and 0xFF) shl 8) or (pkt[17 + k].toInt() and 0xFF)
            }
            sum += 6 + l4Len
            var p = ihl
            while (p + 1 < totalLen) {
                sum += ((pkt[p].toInt() and 0xFF) shl 8) or (pkt[p + 1].toInt() and 0xFF)
                p += 2
            }
            if (p < totalLen) {
                sum += (pkt[p].toInt() and 0xFF) shl 8
            }
            while ((sum ushr 16) != 0) sum = (sum and 0xFFFF) + (sum ushr 16)
            val tcpCsum = sum.inv() and 0xFFFF
            pkt[ihl + 16] = ((tcpCsum ushr 8) and 0xFF).toByte()
            pkt[ihl + 17] = (tcpCsum and 0xFF).toByte()
        }
    }

    private fun buildRxSegmentForTest(
        ipv4: ByteArray,
        rxInfoFlags: Int,
        fceInfo: Int = 0,
        chipMac: ByteArray = byteArrayOf(0x02, 0x11, 0x22, 0x33, 0x44, 0x55),
        apBssid: ByteArray = byteArrayOf(0x70, 0x4F, 0x57, 0x55, 0x6E, 0x88.toByte()),
    ): ByteArray {
        val mpdu = ByteArray(24 + 8 + ipv4.size)
        mpdu[0] = 0x08
        mpdu[1] = 0x42
        chipMac.copyInto(mpdu, destinationOffset = 4)
        apBssid.copyInto(mpdu, destinationOffset = 10)
        apBssid.copyInto(mpdu, destinationOffset = 16)
        byteArrayOf(0xAA.toByte(), 0xAA.toByte(), 0x03, 0x00, 0x00, 0x00, 0x08, 0x00)
            .copyInto(mpdu, destinationOffset = 24)
        ipv4.copyInto(mpdu, destinationOffset = 32)

        val mpduPadded = (mpdu.size + 3) and 3.inv()
        val segLen = 4 + Mt7601uPassiveScanner.MT_RXWI_SIZE + mpduPadded + 4
        val dmaLen = segLen - Mt7601uPassiveScanner.MT_DMA_HDRS
        val seg = ByteArray(segLen)
        Mt7601uProtocol.writeLe32(seg, 0, dmaLen and 0xFFFF)
        Mt7601uProtocol.writeLe32(seg, 4, Mt7601uWpa2CompleteFrames.MT_RXINFO_DECRYPT or rxInfoFlags)
        Mt7601uProtocol.writeLe32(seg, 8, (mpdu.size and 0xFFF) shl 16)
        mpdu.copyInto(seg, destinationOffset = 4 + Mt7601uPassiveScanner.MT_RXWI_SIZE)
        Mt7601uProtocol.writeLe32(seg, segLen - 4, fceInfo)
        return seg
    }

    @Test
    fun diagnosticsAnalyzer_usbHealthCheckDetectsFailuresWithoutConfusingSoftwareQueueDrops() {
        val diag = DiagnosticsUiState(
            routerPing = DiagnosticsPingLine("Router", "192.168.1.1", sent = 5, received = 5, lossPercent = 0.0, minMs = 2.0, avgMs = 3.1, maxMs = 4.5, status = PingTargetStatus.PASS),
            cloudflarePing = DiagnosticsPingLine("Cloudflare DNS", "1.1.1.1", sent = 5, received = 5, lossPercent = 0.0, minMs = 10.0, avgMs = 12.0, maxMs = 15.0, status = PingTargetStatus.PASS),
            googlePing = DiagnosticsPingLine("Google DNS", "8.8.8.8", sent = 5, received = 5, lossPercent = 0.0, minMs = 11.0, avgMs = 13.0, maxMs = 16.0, status = PingTargetStatus.PASS),
            dnsResult = DiagnosticsDnsResult(status = PingTargetStatus.PASS, detail = "resolved"),
        )
        val session = Mt7601uSessionSnapshot(
            state = SessionConnectionState.CONNECTED,
            ssid = "HomeWiFi",
            apRssiDbm = -54,
            currentTxRateMbps = 65,
            currentPhyMode = "HT MCS7",
        )

        // Pure software queue drops (queueFull=5148, ackDrops=5025) with healthy HS 512/512B USB must NOT claim USB cable/power error
        val swOnlyIssues = DiagnosticsAnalyzer.analyze(
            diag = diag,
            session = session,
            vpn = Mt7601uVpnSnapshot(state = VpnBridgeState.ACTIVE, txPackets = 20_000L, txDropQueueFull = 5148L, txErrors = 0L),
            telemetry = SpeedDebugTelemetry(
                totalTxPackets = 20_000L,
                txQueueFullDrops = 5148L,
                txAckOrDnsDrops = 5025L,
                usbRxMaxPacketSize = 512,
                usbTxMaxPacketSize = 512,
                usbSpeedModeLabel = "HS (512/512B)",
                activeRateMbps = 65,
                activePhyLabel = "HT MCS7",
            ),
        )
        assertFalse(swOnlyIssues.any { it.id == "usb_errors" })

        // Real USB transfer failure spike or Full-Speed downgrade DOES trigger Possible USB cable or power issue
        val usbSpikeTelemetry = SpeedDebugTelemetry(
            usbRxMaxPacketSize = 64,
            usbTxMaxPacketSize = 64,
            usbSpeedModeLabel = "FS (64/64B) - slow!",
            usbRxFailuresTotal = 4L,
            usbTxFailuresTotal = 2L,
            usbShortReadsTotal = 1L,
            usbUnexpectedResets = 1L,
            usbRxFailuresPerSec = 3.0,
            usbPeakFailuresPerSec = 5.0,
            activeRateMbps = 65,
            activePhyLabel = "HT MCS7",
        )
        val usbIssues = DiagnosticsAnalyzer.analyze(
            diag = diag,
            session = session,
            vpn = Mt7601uVpnSnapshot(state = VpnBridgeState.ACTIVE),
            telemetry = usbSpikeTelemetry,
        )
        val usbItem = usbIssues.firstOrNull { it.id == "usb_errors" }
        assertTrue(usbItem != null)
        assertEquals("Possible USB cable or power issue.", usbItem!!.headline)
        assertTrue(usbItem.explanation.contains("FS (64/64B)"))
        val report = DiagnosticsAnalyzer.formatCopyReport(
            diag = diag,
            session = session,
            vpn = Mt7601uVpnSnapshot(state = VpnBridgeState.ACTIVE),
            telemetry = usbSpikeTelemetry,
            issues = usbIssues,
        )
        assertTrue(report.contains("USB Health: mode=FS (64/64B) - slow! | RX fail=4 (3.0/s) | TX fail=2"))
    }

    @Test
    fun rxChecksumVerification_rescuesHwFalsePositives_dropsGenuineCorrupt_andMasksIps() {
        val chipMac = byteArrayOf(0x02, 0x11, 0x22, 0x33, 0x44, 0x55)
        val apBssid = byteArrayOf(0x70, 0x4F, 0x57, 0x55, 0x6E, 0x88.toByte())

        // 1. Valid TCP ACK with private-ish IPs 192.168.1.50 -> 93.184.216.34, flagged by MT7601U HW as bad checksum
        val validTcp = buildIpv4TcpPacket(totalLen = 40, tcpFlags = 0x10)
        byteArrayOf(192.toByte(), 168.toByte(), 1, 50).copyInto(validTcp, destinationOffset = 16)
        byteArrayOf(93, 184.toByte(), 216.toByte(), 34).copyInto(validTcp, destinationOffset = 12)
        finalizeIpv4AndTcpChecksums(validTcp)

        // 2. Valid UDP packet with csum == 0x0000 (allowed per RFC 768), flagged via FCE L3L4_DONE | UDP_ERR
        val validUdpZero = buildIpv4UdpPacket(totalLen = 33, srcPort = 443, dstPort = 51000)
        byteArrayOf(192.toByte(), 168.toByte(), 1, 50).copyInto(validUdpZero, destinationOffset = 16)
        byteArrayOf(8, 8, 4, 4).copyInto(validUdpZero, destinationOffset = 12)
        validUdpZero[24] = 0
        validUdpZero[25] = 13 // UDP length = 13 bytes (odd byte tail check)
        finalizeIpv4AndTcpChecksums(validUdpZero)

        // 3. Valid non-first IPv4 fragment with HW error flag -> L4 check skipped, delivered
        val validFrag = buildIpv4TcpPacket(totalLen = 40, tcpFlags = 0x10)
        validFrag[6] = 0x00
        validFrag[7] = 0x20 // frag offset = 32 (*8 bytes)
        finalizeIpv4AndTcpChecksums(validFrag)

        val seg1 = buildRxSegmentForTest(validTcp, rxInfoFlags = Mt7601uSessionFrames.MT_RXINFO_TCP_SUM_ERR, chipMac = chipMac, apBssid = apBssid)
        val seg2 = buildRxSegmentForTest(
            validUdpZero,
            rxInfoFlags = 0,
            fceInfo = Mt7601uSessionFrames.MT_RXD_PKT_INFO_L3L4_DONE or Mt7601uSessionFrames.MT_RXD_PKT_INFO_UDP_ERR,
            chipMac = chipMac,
            apBssid = apBssid,
        )
        val seg3 = buildRxSegmentForTest(validFrag, rxInfoFlags = Mt7601uSessionFrames.MT_RXINFO_IP_SUM_ERR, chipMac = chipMac, apBssid = apBssid)

        val combinedFalsePos = seg1 + seg2 + seg3
        val fpResult = Mt7601uSessionFrames.parseSessionRxBuffer(
            buffer = combinedFalsePos,
            length = combinedFalsePos.size,
            chipMac = chipMac,
            apBssid = apBssid,
            ourIpBytes = byteArrayOf(192.toByte(), 168.toByte(), 1, 50),
        )
        assertEquals(3, fpResult.checksumHwFlagged)
        assertEquals(3, fpResult.checksumHwFalsePositives)
        assertEquals(0, fpResult.checksumSwCorruptDrops)
        assertEquals(0, fpResult.checksumErrors)
        assertEquals(3, fpResult.tunIpv4Packets.size)
        assertTrue(fpResult.checksumSamples.all { it.startsWith("[HW_FALSE_POS]") && it.contains("********") })
        // Privacy check: real source/dest IP octets must be masked
        assertFalse(fpResult.checksumSamples.any { it.contains("c0a80132", ignoreCase = true) || it.contains("5db8d822", ignoreCase = true) })

        // Now corrupt TCP checksum on seg1 (keep IP header valid) + corrupt IP header checksum on seg2 -> both dropped
        val corruptTcp = validTcp.copyOf()
        corruptTcp[20 + 16] = (corruptTcp[20 + 16].toInt() xor 0xFF).toByte()
        val corruptIpHdr = validTcp.copyOf()
        corruptIpHdr[10] = (corruptIpHdr[10].toInt() xor 0xAA).toByte()

        val segBadTcp = buildRxSegmentForTest(corruptTcp, rxInfoFlags = Mt7601uSessionFrames.MT_RXINFO_TCP_SUM_ERR, chipMac = chipMac, apBssid = apBssid)
        val segBadIp = buildRxSegmentForTest(corruptIpHdr, rxInfoFlags = Mt7601uSessionFrames.MT_RXINFO_IP_SUM_ERR, chipMac = chipMac, apBssid = apBssid)
        val combinedCorrupt = segBadTcp + segBadIp
        val badResult = Mt7601uSessionFrames.parseSessionRxBuffer(
            buffer = combinedCorrupt,
            length = combinedCorrupt.size,
            chipMac = chipMac,
            apBssid = apBssid,
            ourIpBytes = byteArrayOf(192.toByte(), 168.toByte(), 1, 50),
        )
        assertEquals(2, badResult.checksumHwFlagged)
        assertEquals(0, badResult.checksumHwFalsePositives)
        assertEquals(2, badResult.checksumSwCorruptDrops)
        assertEquals(2, badResult.checksumErrors)
        assertEquals(0, badResult.tunIpv4Packets.size)
        assertEquals(2, badResult.checksumSamples.size)
        assertTrue(badResult.checksumSamples.all { it.startsWith("[SW_CORRUPT]") })
    }

    @Test
    fun speedDebugController_sustained60sRollingWindowAndUsbFailurePerSec() {
        var snap = SpeedDebugTelemetry()
        for (sec in 1..65) {
            SpeedDebugController.recordQueueDepth(if (sec % 10 == 0) 20 else 4)
            SpeedDebugController.recordTxTransferMetrics(durationNs = 800_000L, packetCount = 4)
            if (sec == 5) {
                SpeedDebugController.recordTxQueueFullDrops(2)
            }
            if (sec == 60) {
                SpeedDebugController.recordUsbRxFailure(1)
            }
            snap = SpeedDebugController.tickMbpsWindow(nowMs = sec * 1_000L)
        }
        // Only the last 60 1s buckets are kept in the rolling sustained window (sec 6..65 -> sec 5 drop rotated out, sec 60 failure retained)
        assertEquals(60, snap.sustainedWindowSec)
        assertEquals(20, snap.sustainedQueueDepthMax)
        assertTrue(snap.sustainedQueueDepthAvg in 5.0..6.5)
        assertEquals(4.0, snap.sustainedTxPacketsPerTransferAvg, 0.05)
        assertEquals(0L, snap.sustainedTxCriticalDrops)
        assertEquals(0L, snap.sustainedTxQueueDrops)
        assertEquals(1L, snap.sustainedUsbFailures)
        assertTrue(snap.usbPeakFailuresPerSec >= 1.0)
    }

    @Test
    fun arpCacheAndUrgentTxQueue_preserveCriticalPacketsUnderBurstLoad() {
        val cache = Mt7601uVpnPackets.ArpResolutionCache()
        val ipBytes = byteArrayOf(192.toByte(), 168.toByte(), 1, 99)
        val ipKey = Mt7601uVpnPackets.ipv4ToKey(ipBytes)
        val routerMac = byteArrayOf(0x70, 0x4F, 0x57, 0x55, 0x6E, 0x88.toByte())

        // Enqueue 16 bulk UDP packets followed by 8 critical TCP ACK & DNS packets
        for (i in 0 until 16) {
            val bulk = buildIpv4UdpPacket(totalLen = 1200, srcPort = 40000 + i, dstPort = 443)
            val res = cache.enqueueAndShouldSendProbeDetailed(ipKey, bulk, nowMs = 1000L)
            assertEquals(0, res.criticalDroppedCount)
        }
        for (i in 0 until 8) {
            val ack = buildIpv4TcpPacket(totalLen = 40, tcpFlags = 0x10)
            val res = cache.enqueueAndShouldSendProbeDetailed(ipKey, ack, nowMs = 1000L + i)
            assertEquals(1, res.droppedCount)
            assertEquals(0, res.criticalDroppedCount)
        }
        val drained = cache.put(ipBytes, routerMac, nowMs = 1050L)
        assertEquals(16, drained.size)
        val ackCount = drained.count { Mt7601uVpnPackets.isCriticalNonDroppableIpv4(it) }
        assertEquals(8, ackCount)

        // Expanded urgent queue (256 + 256 slack = 512) admits 512 TCP ACK / DNS burst with zero critical drops
        val urgentQueue = Mt7601uVpnPackets.PrioritizedTxQueue<Int>(
            capacity = 256,
            isProtected = { true },
            criticalOverflowSlack = 256,
        )
        var dropped = 0
        for (i in 1..512) {
            if (!urgentQueue.offer(i, Mt7601uVpnPackets.TxPacketPriority.TCP_ACK).accepted) {
                dropped++
            }
        }
        assertEquals(0, dropped)
        assertEquals(512, urgentQueue.size())
    }

    @Test
    fun webHealthProbeAndCopyReport_captureSiteStatusTcpBreakdownAndDefaultToggles() {
        SpeedDebugController.resetSettingsToDefaults()
        val defaults = SpeedDebugController.currentSettings()
        assertTrue(defaults.blockDnsAaaaEnabled)
        assertFalse(defaults.dropQuicUdp443)
        assertFalse(defaults.txAggregationEnabled)
        assertFalse(defaults.rxAggregationEnabled)
        assertFalse(defaults.ampduAggregationEnabled)

        val mockWebResults = runBlocking {
            DiagnosticsRunner.probeWebHealthSites { url ->
                val code = if (url.host.contains("youtube") && url.path.contains("results")) 500 else 204
                object : HttpURLConnection(url) {
                    override fun disconnect() {}
                    override fun usingProxy(): Boolean = false
                    override fun connect() {}
                    override fun getResponseCode(): Int = code
                    override fun getInputStream(): InputStream = ByteArrayInputStream(ByteArray(0))
                    override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))
                }
            }
        }
        assertEquals(4, mockWebResults.size)
        assertEquals(PingTargetStatus.PASS, mockWebResults.first { it.label == "Google" }.status)
        assertEquals(PingTargetStatus.FAIL, mockWebResults.first { it.label == "YouTube Search" }.status)

        val diag = DiagnosticsUiState(
            phase = "Completed",
            routerPing = DiagnosticsPingLine("Router", "192.168.1.1", 5, 5, 0.0, 2.0, 3.0, 4.0, PingTargetStatus.PASS),
            cloudflarePing = DiagnosticsPingLine("Cloudflare DNS", "1.1.1.1", 5, 5, 0.0, 12.0, 15.0, 19.0, PingTargetStatus.PASS),
            googlePing = DiagnosticsPingLine("Google DNS", "8.8.8.8", 5, 5, 0.0, 14.0, 16.0, 21.0, PingTargetStatus.PASS),
            dnsResult = DiagnosticsDnsResult(PingTargetStatus.PASS, "resolved"),
            webHealthResults = mockWebResults,
        )
        val telemetry = SpeedDebugTelemetry(
            dnsAaaaBlockedCount = 19L,
            dnsAaaaStrippedCount = 4L,
            txQuicDropped = 3L,
            tcpTxRstCount = 1L,
            tcpRxRstCount = 2L,
            tcpSynTimeoutCount = 1L,
            tcpDataTimeoutCount = 1L,
            tcpFailPortsSummary = "443x5",
            tcpFailSizesSummary = "<=80Bx3, >1200Bx2",
            activeRateMbps = 65,
            activePhyLabel = "HT MCS7",
        )
        val session = Mt7601uSessionSnapshot(
            state = SessionConnectionState.CONNECTED,
            ssid = "Tawhid",
            apRssiDbm = -52,
            currentTxRateMbps = 65,
            currentPhyMode = "HT MCS7",
        )
        val vpn = Mt7601uVpnSnapshot(state = VpnBridgeState.ACTIVE)
        val issues = DiagnosticsAnalyzer.analyze(diag, session, vpn, telemetry)
        assertTrue(issues.any { it.id == "web_health_partial" })

        val report = DiagnosticsAnalyzer.formatCopyReport(diag, session, vpn, telemetry, issues, defaults)
        assertTrue(report.contains("3b. Web Health (VPN HTTPS)"))
        assertTrue(report.contains("Google: PASS"))
        assertTrue(report.contains("YouTube Search: FAIL"))
        assertTrue(report.contains("TCP breakdown: txRst=1 | rxRst=2 | synTO=1 | dataTO=1 | finTO=0 | ports=443x5"))
        assertTrue(report.contains("DNS AAAA blk/strip=19/4"))
        assertTrue(report.contains("QUIC(443) tx/rx=0/0 drop=3 (blkAAAA=true, drop443=false)"))
    }
}
