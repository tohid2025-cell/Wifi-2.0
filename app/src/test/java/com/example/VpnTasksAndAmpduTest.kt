package com.example

import com.example.usb.DiagnosticsAnalyzer
import com.example.usb.DiagnosticsDnsResult
import com.example.usb.DiagnosticsPingLine
import com.example.usb.DiagnosticsUiState
import com.example.usb.Mt7601uActiveScanner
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
import com.example.usb.VpnBridgeState
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class VpnTasksAndAmpduTest {

    private val bssid = byteArrayOf(0x70, 0x4F, 0x57, 0x55, 0x6E, 0x88.toByte())
    private val staMac = byteArrayOf(0x00, 0x11, 0x22, 0x33, 0x44, 0x55)
    private val dstMac = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte(), 0xEE.toByte(), 0xFF.toByte())

    @Before
    fun setUp() {
        SpeedDebugController.resetCounters()
    }

    @After
    fun tearDown() {
        SpeedDebugController.resetCounters()
    }

    private fun buildIpv6TcpSyn(
        src: ByteArray = byteArrayOf(0x20, 0x01, 0x0d, 0xb8.toByte(), 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1),
        dst: ByteArray = byteArrayOf(0x26, 0x07, 0xf8.toByte(), 0xb0.toByte(), 0x40, 0x05, 0x08, 0x0b, 0, 0, 0, 0, 0, 0, 0x20, 0x0e),
    ): ByteArray {
        val pkt = ByteArray(60)
        pkt[0] = 0x60
        pkt[4] = 0x00
        pkt[5] = 20 // payload length 20
        pkt[6] = 6 // TCP
        pkt[7] = 64
        src.copyInto(pkt, 8)
        dst.copyInto(pkt, 24)
        pkt[40] = 0xD0.toByte()
        pkt[41] = 0x12
        pkt[42] = 0x01
        pkt[43] = 0xBB.toByte() // dst port 443
        pkt[53] = 0x02 // SYN
        return pkt
    }

    private fun verifyIpv6Checksum(pkt: ByteArray): Int {
        val upperLen = ((pkt[4].toInt() and 0xFF) shl 8) or (pkt[5].toInt() and 0xFF)
        var sum = 0
        for (i in 0 until 16 step 2) {
            sum += ((pkt[8 + i].toInt() and 0xFF) shl 8) or (pkt[9 + i].toInt() and 0xFF)
            sum += ((pkt[24 + i].toInt() and 0xFF) shl 8) or (pkt[25 + i].toInt() and 0xFF)
        }
        sum += upperLen
        sum += pkt[6].toInt() and 0xFF
        var p = 40
        val end = 40 + upperLen
        while (p + 1 < end) {
            sum += ((pkt[p].toInt() and 0xFF) shl 8) or (pkt[p + 1].toInt() and 0xFF)
            if ((sum and 0xFFFF0000.toInt()) != 0) sum = (sum and 0xFFFF) + (sum ushr 16)
            p += 2
        }
        if (p < end) sum += (pkt[p].toInt() and 0xFF) shl 8
        while ((sum ushr 16) != 0) sum = (sum and 0xFFFF) + (sum ushr 16)
        return sum and 0xFFFF
    }

    @Test
    fun `buildIcmpv6DestUnreachablePacket generates valid Type 1 Code 1 with valid checksum`() {
        val syn = buildIpv6TcpSyn()
        val reply = Mt7601uVpnPackets.buildIcmpv6DestUnreachablePacket(syn)
        assertNotNull(reply)
        val pkt = reply!!
        assertEquals(6, (pkt[0].toInt() ushr 4) and 0x0F)
        assertEquals(58, pkt[6].toInt() and 0xFF) // ICMPv6
        assertEquals(1, pkt[40].toInt() and 0xFF) // Destination Unreachable
        assertEquals(1, pkt[41].toInt() and 0xFF) // Admin Prohibited
        // Src/Dst swapped relative to invoking packet
        assertArrayEquals(syn.copyOfRange(24, 40), pkt.copyOfRange(8, 24))
        assertArrayEquals(syn.copyOfRange(8, 24), pkt.copyOfRange(24, 40))
        // Quoted original packet intact
        assertArrayEquals(syn, pkt.copyOfRange(48, 48 + syn.size))
        // 1's complement sum across pseudo-header + ICMPv6 body == 0xFFFF
        assertEquals(0xFFFF, verifyIpv6Checksum(pkt))
    }

    @Test
    fun `buildIcmpv6DestUnreachablePacket ignores multicast dst, unspecified src, and ICMPv6 errors`() {
        val mcastDst = ByteArray(16).apply { this[0] = 0xFF.toByte(); this[1] = 0x02; this[15] = 0xFB.toByte() }
        assertNull(Mt7601uVpnPackets.buildIcmpv6DestUnreachablePacket(buildIpv6TcpSyn(dst = mcastDst)))

        val unspecSrc = ByteArray(16)
        assertNull(Mt7601uVpnPackets.buildIcmpv6DestUnreachablePacket(buildIpv6TcpSyn(src = unspecSrc)))

        val icmpErr = buildIpv6TcpSyn().apply {
            this[6] = 58
            this[40] = 1 // ICMPv6 error (<128)
        }
        assertNull(Mt7601uVpnPackets.buildIcmpv6DestUnreachablePacket(icmpErr))
    }

    private fun buildUdpDnsPacket(srcPort: Int, dstPort: Int, txId: Int, flags: Int): ByteArray {
        val pkt = ByteArray(20 + 8 + 12)
        pkt[0] = 0x45
        pkt[2] = 0
        pkt[3] = pkt.size.toByte()
        pkt[9] = 17 // UDP
        // src 192.168.1.50 -> dst 8.8.8.8
        pkt[12] = 192.toByte(); pkt[13] = 168.toByte(); pkt[14] = 1; pkt[15] = 50
        pkt[16] = 8; pkt[17] = 8; pkt[18] = 8; pkt[19] = 8
        pkt[20] = (srcPort ushr 8).toByte(); pkt[21] = srcPort.toByte()
        pkt[22] = (dstPort ushr 8).toByte(); pkt[23] = dstPort.toByte()
        pkt[28] = (txId ushr 8).toByte(); pkt[29] = txId.toByte()
        pkt[30] = (flags ushr 8).toByte(); pkt[31] = flags.toByte()
        return pkt
    }

    private fun buildTcpPacket(srcPort: Int, dstPort: Int, flags: Int, reverseIps: Boolean = false): ByteArray {
        val pkt = ByteArray(40)
        pkt[0] = 0x45
        pkt[2] = 0
        pkt[3] = 40
        pkt[9] = 6
        if (!reverseIps) {
            pkt[12] = 192.toByte(); pkt[13] = 168.toByte(); pkt[14] = 1; pkt[15] = 50
            pkt[16] = 1; pkt[17] = 1; pkt[18] = 1; pkt[19] = 1
        } else {
            pkt[12] = 1; pkt[13] = 1; pkt[14] = 1; pkt[15] = 1
            pkt[16] = 192.toByte(); pkt[17] = 168.toByte(); pkt[18] = 1; pkt[19] = 50
        }
        pkt[20] = (srcPort ushr 8).toByte(); pkt[21] = srcPort.toByte()
        pkt[22] = (dstPort ushr 8).toByte(); pkt[23] = dstPort.toByte()
        pkt[32] = 0x50
        pkt[33] = flags.toByte()
        return pkt
    }

    @Test
    fun `connectionFailureTracker detects DNS timeout, RCODE error, DoT RST, and TCP SYN timeout`() {
        val tracker = Mt7601uVpnPackets.ConnectionFailureTracker(dnsTimeoutMs = 1000L, synTimeoutMs = 1500L)

        // 1. UDP DNS timeout
        val dnsQuery = buildUdpDnsPacket(srcPort = 51001, dstPort = 53, txId = 0x1234, flags = 0x0100)
        assertEquals(0L, tracker.onTxIpv4(dnsQuery, nowMs = 100L).dnsFail)
        val expired = tracker.expireStale(nowMs = 1200L)
        assertEquals(1L, expired.dnsFail)

        // 2. UDP DNS SERVFAIL (RCODE=2) -> counted immediately on RX
        tracker.onTxIpv4(buildUdpDnsPacket(51002, 53, 0x2222, 0x0100), nowMs = 1300L)
        val rxServFail = ByteArray(20 + 8 + 12).apply {
            this[0] = 0x45; this[3] = size.toByte(); this[9] = 17
            this[12] = 8; this[13] = 8; this[14] = 8; this[15] = 8
            this[16] = 192.toByte(); this[17] = 168.toByte(); this[18] = 1; this[19] = 50
            this[20] = 0; this[21] = 53
            this[22] = (51002 ushr 8).toByte(); this[23] = (51002 and 0xFF).toByte()
            this[28] = 0x22; this[29] = 0x22
            this[30] = 0x81.toByte(); this[31] = 0x02 // QR=1, RCODE=2
        }
        assertEquals(1L, tracker.onRxIpv4(rxServFail).dnsFail)

        // 3. Private DNS DoT (853) RST counts as both DNS fail and TCP reset
        val dotRst = buildTcpPacket(srcPort = 853, dstPort = 44000, flags = 0x14, reverseIps = true)
        val dotDelta = tracker.onRxIpv4(dotRst)
        assertEquals(1L, dotDelta.dnsFail)
        assertEquals(1L, dotDelta.tcpResetOrTimeout)

        // 4. Stale TCP SYN timeout vs resolved SYN+ACK
        tracker.onTxIpv4(buildTcpPacket(srcPort = 44001, dstPort = 443, flags = 0x02), nowMs = 2000L)
        tracker.onTxIpv4(buildTcpPacket(srcPort = 44002, dstPort = 443, flags = 0x02), nowMs = 2000L)
        tracker.onRxIpv4(buildTcpPacket(srcPort = 443, dstPort = 44001, flags = 0x12, reverseIps = true))
        val synExp = tracker.expireStale(nowMs = 4000L)
        assertEquals(1L, synExp.tcpResetOrTimeout)

        // 5. Port 853 DoT classified as non-droppable SMALL_CONTROL
        val dotSyn = buildTcpPacket(srcPort = 44100, dstPort = 853, flags = 0x02)
        assertEquals(Mt7601uVpnPackets.TxPacketPriority.SMALL_CONTROL, Mt7601uVpnPackets.classifyIpv4PacketPriority(dotSyn))
        assertTrue(Mt7601uVpnPackets.isCriticalNonDroppableIpv4(dotSyn))
    }

    @Test
    fun `blockAck action frames build and parse cleanly for ADDBA Req, Resp, and DELBA`() {
        val req = Mt7601uSessionFrames.buildAddbaRequestMpdu(
            apBssid = bssid,
            chipMac = staMac,
            dialogToken = 7,
            tid = 0,
            bufSize = 16,
            amsduSupported = true,
            startSeqNum = 42,
        )
        assertEquals(33, req.size)
        assertEquals(0x00D0, Mt7601uProtocol.decodeLe16(req, 0))
        val parsedReq = Mt7601uSessionFrames.parseBlockAckActionBody(req, 24, req.size - 24)
        assertTrue(parsedReq is Mt7601uSessionFrames.SessionRxEvent.AddbaRequest)
        val reqInfo = (parsedReq as Mt7601uSessionFrames.SessionRxEvent.AddbaRequest).info
        assertEquals(7, reqInfo.dialogToken)
        assertEquals(0, reqInfo.tid)
        assertEquals(16, reqInfo.bufSize)
        assertTrue(reqInfo.immediatePolicy)
        assertTrue(reqInfo.amsduSupported)
        assertEquals(42, reqInfo.startSeqNum)

        val resp = Mt7601uSessionFrames.buildAddbaResponseMpdu(
            apBssid = bssid,
            chipMac = staMac,
            dialogToken = 7,
            statusCode = 0,
            tid = 0,
            bufSize = 16,
        )
        val parsedResp = Mt7601uSessionFrames.parseBlockAckActionBody(resp, 24, resp.size - 24)
        assertTrue(parsedResp is Mt7601uSessionFrames.SessionRxEvent.AddbaResponse)
        val respInfo = (parsedResp as Mt7601uSessionFrames.SessionRxEvent.AddbaResponse).info
        assertEquals(0, respInfo.statusCode)
        assertEquals(16, respInfo.bufSize)

        val delba = Mt7601uSessionFrames.buildDelbaMpdu(bssid, staMac, isInitiator = true, tid = 2, reasonCode = 39)
        val parsedDelba = Mt7601uSessionFrames.parseBlockAckActionBody(delba, 24, delba.size - 24)
        assertTrue(parsedDelba is Mt7601uSessionFrames.SessionRxEvent.Delba)
        val delbaInfo = (parsedDelba as Mt7601uSessionFrames.SessionRxEvent.Delba).info
        assertTrue(delbaInfo.isInitiator)
        assertEquals(2, delbaInfo.tid)
        assertEquals(39, delbaInfo.reasonCode)
    }

    @Test
    fun `qosDataAmpduMpdu builds 26B QoS header, preserves priority, and sets TXWI AMPDU flags`() {
        val ackPkt = buildTcpPacket(srcPort = 50000, dstPort = 443, flags = 0x10)
        val qosAckMpdu = Mt7601uVpnPackets.buildProtectedIpv4DataMpdu(
            apBssid = bssid,
            chipMac = staMac,
            dstMac = dstMac,
            rawIpv4Packet = ackPkt,
            protectedBit = true,
            qosTid = 0,
        )
        // 26B QoS header + 8B LLC/SNAP + 40B IPv4 = 74B
        assertEquals(74, qosAckMpdu.size)
        assertEquals(0x4188, Mt7601uProtocol.decodeLe16(qosAckMpdu, 0))
        assertEquals(0x0000, Mt7601uProtocol.decodeLe16(qosAckMpdu, 24))
        assertEquals(Mt7601uVpnPackets.TxPacketPriority.TCP_ACK, Mt7601uVpnPackets.classifyProtectedMpduPriority(qosAckMpdu))

        val ampduFlags = Mt7601uSessionFrames.MT_TXWI_FLAGS_AMPDU or (4 shl Mt7601uSessionFrames.MT_TXWI_FLAGS_MPDU_DENSITY_SHIFT)
        val ackCtlVal = Mt7601uActiveScanner.MT_TXWI_ACK_CTL_REQ or
            (16 shl Mt7601uSessionFrames.MT_TXWI_ACK_CTL_BA_WINDOW_SHIFT)
        val txFrame = Mt7601uWpa2CompleteFrames.buildProtectedTxPacketWithAck(
            mpdu = qosAckMpdu,
            rateCtl = 0x8007,
            wcid = 1,
            ackCtl = ackCtlVal,
            flags = ampduFlags,
            hdrLen = 26,
            wiv = false,
        )
        val txwiFlags = Mt7601uProtocol.decodeLe16(txFrame, 4 + 0)
        val txwiAckCtl = txFrame[4 + 4].toInt() and 0xFF
        val txwiMpduBytes = Mt7601uProtocol.decodeLe16(txFrame, 4 + 6) and 0x0FFF
        assertEquals(ampduFlags, txwiFlags)
        assertTrue((txwiAckCtl and Mt7601uActiveScanner.MT_TXWI_ACK_CTL_REQ) != 0)
        assertEquals(16, (txwiAckCtl ushr Mt7601uSessionFrames.MT_TXWI_ACK_CTL_BA_WINDOW_SHIFT) and 0x3F)
        assertEquals(74, txwiMpduBytes)
        // 4B TXINFO + 20B TXWI + 26B QoS hdr + 2B L2PAD = offset 52 starts LLC
        assertEquals(0xAA, txFrame[52].toInt() and 0xFF)
    }

    @Test
    fun `usbDmaConfig toggles RX bulk aggregation bit and diagnostics report includes v1_37 fields`() {
        val aggOn = Mt7601uPassiveScanner.buildUsbDmaConfigValue(inMaxPacket = 512, rxAggregationEnabled = true)
        val aggOff = Mt7601uPassiveScanner.buildUsbDmaConfigValue(inMaxPacket = 512, rxAggregationEnabled = false)
        assertTrue((aggOn and Mt7601uPassiveScanner.MT_USB_DMA_CFG_RX_BULK_AGG_EN) != 0)
        assertFalse((aggOff and Mt7601uPassiveScanner.MT_USB_DMA_CFG_RX_BULK_AGG_EN) != 0)

        SpeedDebugController.recordDnsFailure(2)
        SpeedDebugController.recordTcpResetOrTimeout(3)
        SpeedDebugController.recordIpv6Rejected(5)
        SpeedDebugController.updateAmpduStatus(txActive = true, txWindow = 16, rxActive = true)

        val report = DiagnosticsAnalyzer.formatCopyReport(
            diag = DiagnosticsUiState(
                routerHost = "192.168.1.1",
                routerPing = DiagnosticsPingLine("Router", "192.168.1.1", status = PingTargetStatus.PASS, avgMs = 2.5),
                dnsResult = DiagnosticsDnsResult(PingTargetStatus.PASS, "Resolved"),
            ),
            session = Mt7601uSessionSnapshot(state = SessionConnectionState.CONNECTED, ssid = "LabNet"),
            vpn = Mt7601uVpnSnapshot(state = VpnBridgeState.ACTIVE),
            telemetry = SpeedDebugController.telemetry.value,
            issues = emptyList(),
            settings = SpeedDebugController.currentSettings(),
        )
        assertTrue(report.contains("A-MPDU / Block Ack: tx=active(win=16) | rx=active | enabled=false"))
        val enabledReport = DiagnosticsAnalyzer.formatCopyReport(
            diag = DiagnosticsUiState(
                routerHost = "192.168.1.1",
                routerPing = DiagnosticsPingLine("Router", "192.168.1.1", status = PingTargetStatus.PASS, avgMs = 2.5),
                dnsResult = DiagnosticsDnsResult(PingTargetStatus.PASS, "Resolved"),
            ),
            session = Mt7601uSessionSnapshot(state = SessionConnectionState.CONNECTED, ssid = "LabNet"),
            vpn = Mt7601uVpnSnapshot(state = VpnBridgeState.ACTIVE),
            telemetry = SpeedDebugController.telemetry.value,
            issues = emptyList(),
            settings = SpeedDebugController.currentSettings().copy(ampduAggregationEnabled = true),
        )
        assertTrue(enabledReport.contains("A-MPDU / Block Ack: tx=active(win=16) | rx=active | enabled=true"))
        assertTrue(report.contains("Connection failures: DNS fail=2 | TCP reset/timeout=3 | IPv6 rejected=5"))
    }
}
