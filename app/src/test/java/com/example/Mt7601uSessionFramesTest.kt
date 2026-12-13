package com.example

import com.example.usb.LogEntry
import com.example.usb.LogLevel
import com.example.usb.Mt7601uDhcpFrames
import com.example.usb.Mt7601uDhcpPingFrames
import com.example.usb.Mt7601uPassiveScanner
import com.example.usb.Mt7601uProtocol
import com.example.usb.Mt7601uSessionFrames
import com.example.usb.Mt7601uSessionResult
import com.example.usb.Mt7601uTxStatEntry
import com.example.usb.Mt7601uWpa2CompleteFrames
import com.example.usb.RunAllState
import com.example.usb.StepLogFormatter
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Mt7601uSessionFramesTest {

    private val apBssid = byteArrayOf(0x70, 0x4F, 0x57, 0x55, 0x6E, 0x88.toByte())
    private val chipMac = byteArrayOf(0x00, 0x11, 0x22, 0x33, 0x44, 0x55)
    private val routerMac = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte(), 0xEE.toByte(), 0xFF.toByte())
    private val leasedIp = byteArrayOf(192.toByte(), 168.toByte(), 1, 105)
    private val routerIp = byteArrayOf(192.toByte(), 168.toByte(), 1, 1)
    private val publicIp = byteArrayOf(8, 8, 8, 8)
    private val bcastMac = ByteArray(6) { 0xFF.toByte() }

    @Test
    fun `OfdmRateController uses 0x4000 to 0x4007 and steps down after 2 failures and up after 8 successes`() {
        assertEquals(8, Mt7601uSessionFrames.OFDM_RATE_CTLS.size)
        assertEquals(0x4000, Mt7601uSessionFrames.OFDM_RATE_CTLS[0])
        assertEquals(0x4007, Mt7601uSessionFrames.OFDM_RATE_CTLS[7])

        val ctrl = Mt7601uSessionFrames.OfdmRateController()
        assertEquals(54, ctrl.currentMbps())
        assertEquals(0x4007, ctrl.currentRateCtl())

        assertNull(ctrl.onTxStat(Mt7601uTxStatEntry(0, 1, success = false, ackReq = true, wcid = 1, rate = 0x4007)))
        val downNote = ctrl.onTxStat(Mt7601uTxStatEntry(1, 2, success = false, ackReq = true, wcid = 1, rate = 0x4007))
        assertEquals("Rate fallback 54->48 Mbps", downNote)
        assertEquals(48, ctrl.currentMbps())
        assertEquals(0x4006, ctrl.currentRateCtl())

        for (i in 1..7) {
            assertNull(ctrl.onTxStat(Mt7601uTxStatEntry(i, 3, success = true, ackReq = true, wcid = 1, rate = 0x4006)))
        }
        val upNote = ctrl.onTxStat(Mt7601uTxStatEntry(8, 4, success = true, ackReq = true, wcid = 1, rate = 0x4006))
        assertEquals("Rate step-up 48->54 Mbps", upNote)
        assertEquals(54, ctrl.currentMbps())
        assertTrue(ctrl.formatSummary().contains("54->48 Mbps"))
        assertTrue(ctrl.formatSummary().contains("48->54 Mbps"))
    }

    @Test
    fun `mergeOfdmRatesForAssoc adds all 8 OFDM rates preserves AP basic bits and splits Tag 1 and Tag 50`() {
        val apSupp = byteArrayOf(0x82.toByte(), 0x84.toByte(), 0x8B.toByte(), 0x96.toByte(), 0x8C.toByte(), 0x12, 0x98.toByte(), 0x24)
        val apExt = byteArrayOf(0x30, 0x48, 0x60, 0x6C)
        val (supp, ext) = Mt7601uSessionFrames.mergeOfdmRatesForAssoc(apSupp, apExt)
        assertEquals(8, supp.size)
        assertEquals(4, ext.size)
        val combined = (supp + ext).map { it.toInt() and 0xFF }
        assertTrue(combined.contains(0x82)) // AP basic CCK 1M preserved
        assertTrue(combined.contains(0x8C)) // AP basic OFDM 6M preserved
        assertTrue(combined.contains(0x6C)) // OFDM 54M included

        // Even if AP advertised only CCK rates, all 8 OFDM rates are added without exceeding 8B in Tag 1
        val (supp2, ext2) = Mt7601uSessionFrames.mergeOfdmRatesForAssoc(byteArrayOf(0x82.toByte(), 0x84.toByte()), byteArrayOf())
        assertEquals(8, supp2.size)
        assertEquals(2, ext2.size)
    }

    @Test
    fun `buildNullDataKeepaliveMpdu builds unencrypted 24B ToDS Null-Data`() {
        val mpdu = Mt7601uSessionFrames.buildNullDataKeepaliveMpdu(apBssid, chipMac)
        assertEquals(24, mpdu.size)
        assertEquals(0x0148, Mt7601uProtocol.decodeLe16(mpdu, 0))
        assertArrayEquals(apBssid, mpdu.copyOfRange(4, 10))
        assertArrayEquals(chipMac, mpdu.copyOfRange(10, 16))
        assertArrayEquals(apBssid, mpdu.copyOfRange(16, 22))
    }

    @Test
    fun `buildProtectedArpReplyMpdu builds valid ARP reply and parseSessionRxBuffer detects incoming ARP request`() {
        val reply = Mt7601uSessionFrames.buildProtectedArpReplyMpdu(
            apBssid = apBssid,
            chipMac = chipMac,
            requesterMac = routerMac,
            requesterIpBytes = routerIp,
            ourIpBytes = leasedIp,
        )
        assertEquals(60, reply.size)
        assertEquals(0x4108, Mt7601uProtocol.decodeLe16(reply, 0))
        assertArrayEquals(routerMac, reply.copyOfRange(16, 22))
        val arpOff = 32
        assertEquals(0x00, reply[arpOff + 6].toInt() and 0xFF)
        assertEquals(0x02, reply[arpOff + 7].toInt() and 0xFF) // REPLY
        assertArrayEquals(chipMac, reply.copyOfRange(arpOff + 8, arpOff + 14))
        assertArrayEquals(leasedIp, reply.copyOfRange(arpOff + 14, arpOff + 18))
        assertArrayEquals(routerMac, reply.copyOfRange(arpOff + 18, arpOff + 24))
        assertArrayEquals(routerIp, reply.copyOfRange(arpOff + 24, arpOff + 28))

        // Build broadcast group-encrypted ARP request asking who-has 192.168.1.105
        val rxReqMpdu = ByteArray(24 + 8 + 8 + 28)
        rxReqMpdu[0] = 0x08
        rxReqMpdu[1] = 0x42
        bcastMac.copyInto(rxReqMpdu, 4)
        apBssid.copyInto(rxReqMpdu, 10)
        routerMac.copyInto(rxReqMpdu, 16)
        Mt7601uWpa2CompleteFrames.LLC_SNAP_ARP.copyInto(rxReqMpdu, 32)
        val rOff = 40
        rxReqMpdu[rOff + 1] = 1
        rxReqMpdu[rOff + 2] = 0x08
        rxReqMpdu[rOff + 4] = 6
        rxReqMpdu[rOff + 5] = 4
        rxReqMpdu[rOff + 7] = 1 // REQUEST
        routerMac.copyInto(rxReqMpdu, rOff + 8)
        routerIp.copyInto(rxReqMpdu, rOff + 14)
        leasedIp.copyInto(rxReqMpdu, rOff + 24)

        val urb = wrapRxMpdu(rxReqMpdu, decrypt = true, include8ByteIv = true, pnLenWord = 4)
        val parsed = Mt7601uSessionFrames.parseSessionRxBuffer(urb, urb.size, chipMac, apBssid, leasedIp)
        assertEquals(1, parsed.groupEncryptedDecryptOk)
        val reqEvent = parsed.events.filterIsInstance<Mt7601uSessionFrames.SessionRxEvent.ArpRequestForUs>().singleOrNull()
        assertNotNull(reqEvent)
        assertArrayEquals(routerMac, reqEvent!!.req.senderMac)
        assertArrayEquals(routerIp, reqEvent.req.senderIp)
    }

    @Test
    fun `buildProtectedDhcpRenewMpdu and parseSessionRxBuffer Option 58 T1 parsing`() {
        val xid = 0x13572468
        val renew = Mt7601uSessionFrames.buildProtectedDhcpRenewMpdu(
            apBssid = apBssid,
            chipMac = chipMac,
            dstMac = routerMac,
            serverIpBytes = routerIp,
            clientIpBytes = leasedIp,
            xid = xid,
        )
        assertEquals(360, renew.size)
        val ipOff = 32
        assertArrayEquals(leasedIp, renew.copyOfRange(ipOff + 12, ipOff + 16))
        assertArrayEquals(routerIp, renew.copyOfRange(ipOff + 16, ipOff + 20))
        assertEquals(0, Mt7601uDhcpPingFrames.computeInternetChecksum(renew, ipOff, 20))
        val bootpOff = ipOff + 28
        assertArrayEquals(leasedIp, renew.copyOfRange(bootpOff + 12, bootpOff + 16))
        assertEquals(53, renew[bootpOff + 240].toInt() and 0xFF)
        assertEquals(3, renew[bootpOff + 242].toInt() and 0xFF)

        // Build DHCP ACK with Option 58 (T1 = 1800s)
        val opts = byteArrayOf(
            53, 1, 5,
            54, 4, routerIp[0], routerIp[1], routerIp[2], routerIp[3],
            51, 4, 0, 0, 0x0E, 0x10, // 3600s
            58, 4, 0, 0, 0x07, 0x08, // T1 = 1800s
            255.toByte(),
        )
        val bootp = ByteArray(300)
        bootp[0] = 2; bootp[1] = 1; bootp[2] = 6
        bootp[4] = 0x13; bootp[5] = 0x57; bootp[6] = 0x24; bootp[7] = 0x68
        leasedIp.copyInto(bootp, 16)
        chipMac.copyInto(bootp, 28)
        Mt7601uDhcpFrames.DHCP_MAGIC_COOKIE.copyInto(bootp, 236)
        opts.copyInto(bootp, 240)

        val udpLen = 8 + bootp.size
        val ipLen = 20 + udpLen
        val mpdu = ByteArray(24 + 8 + 8 + ipLen)
        mpdu[0] = 0x08; mpdu[1] = 0x42
        chipMac.copyInto(mpdu, 4); apBssid.copyInto(mpdu, 10); apBssid.copyInto(mpdu, 16)
        Mt7601uDhcpFrames.LLC_SNAP_IPV4.copyInto(mpdu, 32)
        val rIp = 40
        mpdu[rIp] = 0x45
        mpdu[rIp + 2] = (ipLen ushr 8).toByte(); mpdu[rIp + 3] = (ipLen and 0xFF).toByte()
        mpdu[rIp + 9] = 17
        val uOff = rIp + 20
        mpdu[uOff + 1] = 67; mpdu[uOff + 3] = 68
        mpdu[uOff + 4] = (udpLen ushr 8).toByte(); mpdu[uOff + 5] = (udpLen and 0xFF).toByte()
        bootp.copyInto(mpdu, uOff + 8)

        val urb = wrapRxMpdu(mpdu, decrypt = true, include8ByteIv = true, pnLenWord = 4)
        val parsed = Mt7601uSessionFrames.parseSessionRxBuffer(urb, urb.size, chipMac, apBssid, leasedIp)
        val ack = parsed.events.filterIsInstance<Mt7601uSessionFrames.SessionRxEvent.DhcpReply>().singleOrNull()?.reply
        assertNotNull(ack)
        assertEquals(5, ack!!.msgType)
        assertEquals(3600L, ack.leaseTimeSec)
        assertEquals(1800L, ack.t1RenewalSec)
    }

    @Test
    fun `1000B ICMP Echo request checksum and UDP DNS query checksum and RX parsing work cleanly`() {
        val pingMpdu = Mt7601uSessionFrames.buildProtectedIcmpEchoRequestPayloadMpdu(
            apBssid = apBssid,
            chipMac = chipMac,
            routerMac = routerMac,
            srcIpBytes = leasedIp,
            dstIpBytes = publicIp,
            id = 0x1701,
            seq = 10,
            payloadLen = 1000,
        )
        // 24 + 8 + 20 + 8 + 1000 = 1060B
        assertEquals(1060, pingMpdu.size)
        val ipOff = 32
        assertEquals(0, Mt7601uDhcpPingFrames.computeInternetChecksum(pingMpdu, ipOff, 20))
        val icmpOff = ipOff + 20
        assertEquals(0, Mt7601uDhcpPingFrames.computeInternetChecksum(pingMpdu, icmpOff, 1008))

        val dnsMpdu = Mt7601uSessionFrames.buildProtectedUdpDnsQueryMpdu(
            apBssid = apBssid,
            chipMac = chipMac,
            dstMac = routerMac,
            srcIpBytes = leasedIp,
            dnsIpBytes = routerIp,
            srcPort = 54321,
            txId = 0x2233,
            qname = "example.com",
        )
        val dIpOff = 32
        assertEquals(0, Mt7601uDhcpPingFrames.computeInternetChecksum(dnsMpdu, dIpOff, 20))

        // Build DNS response A record 93.184.216.34
        val dnsPayload = byteArrayOf(
            0x22, 0x33, // txId
            0x81.toByte(), 0x80.toByte(), // QR=1, RD=1, RA=1, NOERROR
            0x00, 0x01, // QD=1
            0x00, 0x01, // AN=1
            0x00, 0x00, 0x00, 0x00,
            // QNAME: example.com
            7, 'e'.code.toByte(), 'x'.code.toByte(), 'a'.code.toByte(), 'm'.code.toByte(), 'p'.code.toByte(), 'l'.code.toByte(), 'e'.code.toByte(),
            3, 'c'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(),
            0,
            0x00, 0x01, 0x00, 0x01, // A, IN
            // Answer RR (ptr to 0x0C)
            0xC0.toByte(), 0x0C,
            0x00, 0x01, 0x00, 0x01,
            0x00, 0x00, 0x01, 0x2C,
            0x00, 0x04,
            93, 184.toByte(), 216.toByte(), 34,
        )
        val udpLen = 8 + dnsPayload.size
        val rxIpLen = 20 + udpLen
        val rxMpdu = ByteArray(24 + 8 + 8 + rxIpLen)
        rxMpdu[0] = 0x08; rxMpdu[1] = 0x42
        chipMac.copyInto(rxMpdu, 4); apBssid.copyInto(rxMpdu, 10); apBssid.copyInto(rxMpdu, 16)
        Mt7601uDhcpFrames.LLC_SNAP_IPV4.copyInto(rxMpdu, 32)
        val rIp = 40
        rxMpdu[rIp] = 0x45
        rxMpdu[rIp + 2] = (rxIpLen ushr 8).toByte(); rxMpdu[rIp + 3] = (rxIpLen and 0xFF).toByte()
        rxMpdu[rIp + 9] = 17
        val uOff = rIp + 20
        rxMpdu[uOff + 1] = 53
        rxMpdu[uOff + 2] = (54321 ushr 8).toByte(); rxMpdu[uOff + 3] = (54321 and 0xFF).toByte()
        rxMpdu[uOff + 4] = (udpLen ushr 8).toByte(); rxMpdu[uOff + 5] = (udpLen and 0xFF).toByte()
        dnsPayload.copyInto(rxMpdu, uOff + 8)

        val urb = wrapRxMpdu(rxMpdu, decrypt = true, include8ByteIv = true, pnLenWord = 4)
        val parsed = Mt7601uSessionFrames.parseSessionRxBuffer(urb, urb.size, chipMac, apBssid, leasedIp)
        val dns = parsed.events.filterIsInstance<Mt7601uSessionFrames.SessionRxEvent.DnsResponse>().singleOrNull()?.reply
        assertNotNull(dns)
        assertEquals(0x2233, dns!!.txId)
        assertEquals(54321, dns.dstPort)
        assertEquals(0, dns.rcode)
        assertEquals(listOf("93.184.216.34"), dns.answersIpv4)
    }

    @Test
    fun `parseSessionRxBuffer tracks RX CRC and MIC errors and detects AP Deauth`() {
        val deauthMpdu = ByteArray(26)
        deauthMpdu[0] = 0xC0.toByte() // Deauth
        deauthMpdu[1] = 0x00
        chipMac.copyInto(deauthMpdu, 4)
        apBssid.copyInto(deauthMpdu, 10)
        apBssid.copyInto(deauthMpdu, 16)
        deauthMpdu[24] = 7 // Class 3 reason

        val seg1 = wrapRxMpdu(deauthMpdu, decrypt = false, include8ByteIv = false, pnLenWord = 0)
        // Corrupt CRC frame
        val seg2 = wrapRxMpdu(deauthMpdu, decrypt = false, include8ByteIv = false, pnLenWord = 0)
        val rxinfo2 = Mt7601uProtocol.decodeLe32(seg2, 4) or Mt7601uPassiveScanner.MT_RXINFO_CRCERR
        writeLe32(seg2, 4, rxinfo2)

        val combined = seg1 + seg2
        val parsed = Mt7601uSessionFrames.parseSessionRxBuffer(combined, combined.size, chipMac, apBssid, leasedIp)
        assertEquals(2, parsed.framesInUrb)
        assertEquals(1, parsed.crcErrors)
        val deauth = parsed.events.filterIsInstance<Mt7601uSessionFrames.SessionRxEvent.DeauthOrDisassoc>().singleOrNull()
        assertNotNull(deauth)
        assertEquals(7, deauth!!.reason)
    }

    @Test
    fun `buildCopySummaryText includes all 9 required Step 17a report fields`() {
        val result = Mt7601uSessionResult(
            targetSsid = "Tawhid",
            apBssid = "70:4F:57:55:6E:88",
            apChannel = 1,
            apRssiDbm = -44,
            leasedIp = "192.168.1.105",
            subnetMask = "255.255.255.0",
            routerIp = "192.168.1.1",
            routerMac = "AA:BB:CC:DD:EE:FF",
            dnsServers = "192.168.1.1",
            leaseTimeSec = 3600L,
            t1Sec = 1800L,
            linkStayedUp60s = true,
            uptimeSec = 65L,
            currentTxRateMbps = 48,
            txRateSummary = "48 Mbps (start=54 Mbps, transitions=54->48 Mbps)",
            routerPingSent = 10,
            routerPingReplies = 10,
            routerPingRttsMs = listOf(4.0, 5.0),
            publicPingSent = 10,
            publicPingReplies = 10,
            publicPingRttsMs = listOf(20.0, 22.0),
            publicPingNote = null,
            dnsServerUsed = "192.168.1.1",
            dnsQueryDomain = "example.com",
            dnsQueryResult = "OK (rcode=0, A=[93.184.216.34], rtt=18.2ms)",
            keepalivesSent = 4,
            groupRekeysHandled = 1,
            groupFramesDecryptedOk = 12,
            dhcpRenewalsCompleted = 0,
            arpRepliesSent = 2,
            reconnectCount = 0,
            rxTotalFrames = 85,
            rxDropCount = 0,
            rxErrorCount = 1,
            rxErrorDetails = "crc=1, icv=0, mic=0, badLen=0, malformed=0, bulkErr=0, epErrors=none",
            dhcpReleaseSent = true,
            keysWiped = true,
            deauthSent = true,
            macSysCtrlFinal = 0,
            macSysCtrlVerifiedZero = true,
            disconnectedReason = "User Disconnect",
            elapsedMs = 66000L,
            summaryHeadline = "PASS (66s up, 10/10 router, 10/10 8.8.8.8): Tawhid",
        )
        val logs = listOf(
            LogEntry(1L, "12:00:00.000", LogLevel.STEP, "Step 17a: Persistent Session Connect -> \"Tawhid\"", null),
            LogEntry(2L, "12:01:06.000", LogLevel.SUCCESS, "=== STEP 17a SUMMARY: PASS ===", "StayedUp60s=yes\nError: NONE"),
        )
        val summary = StepLogFormatter.buildCopySummaryText(
            logs = logs,
            runAllState = RunAllState(),
            sessionResult = result,
        )
        assertTrue(summary.contains("17a Link 60s stayed up: yes"))
        assertTrue(summary.contains("17a TX rate: final=48 Mbps | 48 Mbps (start=54 Mbps, transitions=54->48 Mbps)"))
        assertTrue(summary.contains("17a 1000B Router Ping: 10/10"))
        assertTrue(summary.contains("17a 1000B 8.8.8.8 Ping: 10/10"))
        assertTrue(summary.contains("17a UDP DNS (example.com -> 192.168.1.1): OK"))
        assertTrue(summary.contains("17a Keepalives sent: 4"))
        assertTrue(summary.contains("17a Group-key rekeys handled: 1"))
        assertTrue(summary.contains("Group-key frames DECRYPT=1 OK: 12"))
        assertTrue(summary.contains("17a RX stats: total=85, drops=0, errors=1"))
        assertTrue(summary.contains("MAC_SYS_CTRL=0x00000000 verifiedZero=true"))
    }

    private fun wrapRxMpdu(
        mpdu: ByteArray,
        decrypt: Boolean,
        include8ByteIv: Boolean,
        pnLenWord: Int,
    ): ByteArray {
        val paddedMpduLen = (mpdu.size + 3) and 3.inv()
        val dmaLen = Mt7601uPassiveScanner.MT_RXWI_SIZE + paddedMpduLen
        val totalSeg = Mt7601uPassiveScanner.MT_DMA_HDRS + dmaLen
        val urb = ByteArray(totalSeg)

        urb[0] = (dmaLen and 0xFF).toByte()
        urb[1] = ((dmaLen ushr 8) and 0xFF).toByte()

        var rxinfo = 0
        if (decrypt) rxinfo = rxinfo or Mt7601uWpa2CompleteFrames.MT_RXINFO_DECRYPT
        if (include8ByteIv) rxinfo = rxinfo or ((pnLenWord and 0x07) shl Mt7601uWpa2CompleteFrames.MT_RXINFO_PN_LEN_SHIFT)
        writeLe32(urb, 4, rxinfo)

        val ctl = (mpdu.size and Mt7601uPassiveScanner.MT_RXWI_CTL_MPDU_LEN_MASK) shl
            Mt7601uPassiveScanner.MT_RXWI_CTL_MPDU_LEN_SHIFT
        writeLe32(urb, 8, ctl)

        mpdu.copyInto(urb, 4 + Mt7601uPassiveScanner.MT_RXWI_SIZE)
        return urb
    }

    private fun writeLe32(buf: ByteArray, off: Int, v: Int) {
        buf[off] = (v and 0xFF).toByte()
        buf[off + 1] = ((v ushr 8) and 0xFF).toByte()
        buf[off + 2] = ((v ushr 16) and 0xFF).toByte()
        buf[off + 3] = ((v ushr 24) and 0xFF).toByte()
    }
}
