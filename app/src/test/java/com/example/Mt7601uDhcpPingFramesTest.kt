package com.example

import com.example.usb.LogEntry
import com.example.usb.LogLevel
import com.example.usb.Mt7601uDhcpFrames
import com.example.usb.Mt7601uDhcpPingFrames
import com.example.usb.Mt7601uDhcpPingResult
import com.example.usb.Mt7601uPassiveScanner
import com.example.usb.Mt7601uProtocol
import com.example.usb.Mt7601uTxStatEntry
import com.example.usb.Mt7601uWpa2CompleteFrames
import com.example.usb.RunAllState
import com.example.usb.StepLogFormatter
import com.example.usb.StepRunStatus
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Mt7601uDhcpPingFramesTest {

    private val apBssid = byteArrayOf(0x70, 0x4F, 0x57, 0x55, 0x6E, 0x88.toByte())
    private val chipMac = byteArrayOf(0x00, 0x11, 0x22, 0x33, 0x44, 0x55)
    private val routerMac = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte(), 0xEE.toByte(), 0xFF.toByte())
    private val leasedIp = byteArrayOf(192.toByte(), 168.toByte(), 1, 105)
    private val routerIp = byteArrayOf(192.toByte(), 168.toByte(), 1, 1)
    private val publicIp = byteArrayOf(8, 8, 8, 8)

    @Test
    fun `buildProtectedDhcpRequestMpdu builds valid REQUEST with opts 53 50 54 55 and flags=0`() {
        val xid = 0x2468ACE0
        val mpdu = Mt7601uDhcpPingFrames.buildProtectedDhcpRequestMpdu(
            apBssid = apBssid,
            chipMac = chipMac,
            xid = xid,
            offeredIpBytes = leasedIp,
            serverIdBytes = routerIp,
        )
        assertEquals(360, mpdu.size)
        assertEquals(0x4108, Mt7601uProtocol.decodeLe16(mpdu, 0))
        assertArrayEquals(apBssid, mpdu.copyOfRange(4, 10))
        assertArrayEquals(chipMac, mpdu.copyOfRange(10, 16))
        assertArrayEquals(ByteArray(6) { 0xFF.toByte() }, mpdu.copyOfRange(16, 22))
        assertArrayEquals(Mt7601uDhcpFrames.LLC_SNAP_IPV4, mpdu.copyOfRange(24, 32))

        val ipOff = 32
        assertArrayEquals(ByteArray(4), mpdu.copyOfRange(ipOff + 12, ipOff + 16))
        assertArrayEquals(ByteArray(4) { 0xFF.toByte() }, mpdu.copyOfRange(ipOff + 16, ipOff + 20))
        val csum = Mt7601uDhcpFrames.computeIpv4HeaderChecksum(mpdu, ipOff, 20)
        val storedCsum = ((mpdu[ipOff + 10].toInt() and 0xFF) shl 8) or (mpdu[ipOff + 11].toInt() and 0xFF)
        assertEquals(csum, storedCsum)

        val bootpOff = ipOff + 28
        assertEquals(1, mpdu[bootpOff].toInt() and 0xFF)
        assertEquals(0, mpdu[bootpOff + 10].toInt() and 0xFF)
        assertEquals(0, mpdu[bootpOff + 11].toInt() and 0xFF)
        assertArrayEquals(chipMac, mpdu.copyOfRange(bootpOff + 28, bootpOff + 34))

        var opt = bootpOff + 240
        // 53=3
        assertEquals(53, mpdu[opt++].toInt() and 0xFF)
        assertEquals(1, mpdu[opt++].toInt() and 0xFF)
        assertEquals(3, mpdu[opt++].toInt() and 0xFF)
        // 50=offeredIp
        assertEquals(50, mpdu[opt++].toInt() and 0xFF)
        assertEquals(4, mpdu[opt++].toInt() and 0xFF)
        assertArrayEquals(leasedIp, mpdu.copyOfRange(opt, opt + 4))
        opt += 4
        // 54=serverId
        assertEquals(54, mpdu[opt++].toInt() and 0xFF)
        assertEquals(4, mpdu[opt++].toInt() and 0xFF)
        assertArrayEquals(routerIp, mpdu.copyOfRange(opt, opt + 4))
        opt += 4
        // 55=(1,3,6,51,54)
        assertEquals(55, mpdu[opt++].toInt() and 0xFF)
        assertEquals(5, mpdu[opt++].toInt() and 0xFF)
        assertArrayEquals(byteArrayOf(1, 3, 6, 51, 54), mpdu.copyOfRange(opt, opt + 5))
        opt += 5
        assertEquals(255, mpdu[opt].toInt() and 0xFF)
    }

    @Test
    fun `buildProtectedDhcpReleaseMpdu sets option 53=7 and ciaddr=leasedIp`() {
        val xid = 0x11223344
        val mpdu = Mt7601uDhcpPingFrames.buildProtectedDhcpReleaseMpdu(
            apBssid = apBssid,
            chipMac = chipMac,
            dstMac = routerMac,
            xid = xid,
            leasedIpBytes = leasedIp,
            serverIdBytes = routerIp,
        )
        assertEquals(360, mpdu.size)
        assertArrayEquals(routerMac, mpdu.copyOfRange(16, 22))
        val ipOff = 32
        assertArrayEquals(leasedIp, mpdu.copyOfRange(ipOff + 12, ipOff + 16))
        assertArrayEquals(routerIp, mpdu.copyOfRange(ipOff + 16, ipOff + 20))
        val bootpOff = ipOff + 28
        assertArrayEquals(leasedIp, mpdu.copyOfRange(bootpOff + 12, bootpOff + 16))
        val opt = bootpOff + 240
        assertEquals(53, mpdu[opt].toInt() and 0xFF)
        assertEquals(1, mpdu[opt + 1].toInt() and 0xFF)
        assertEquals(7, mpdu[opt + 2].toInt() and 0xFF)
    }

    @Test
    fun `buildProtectedIcmpEchoRequestMpdu sets A3=routerMac valid IP and ICMP checksums and 32B payload`() {
        val mpdu = Mt7601uDhcpPingFrames.buildProtectedIcmpEchoRequestMpdu(
            apBssid = apBssid,
            chipMac = chipMac,
            routerMac = routerMac,
            srcIpBytes = leasedIp,
            dstIpBytes = publicIp,
            id = 0x7601,
            seq = 2,
        )
        // 24B 802.11 + 8B LLC + 20B IPv4 + 8B ICMP hdr + 32B payload = 92B
        assertEquals(92, mpdu.size)
        assertEquals(0x4108, Mt7601uProtocol.decodeLe16(mpdu, 0))
        assertArrayEquals(apBssid, mpdu.copyOfRange(4, 10))
        assertArrayEquals(chipMac, mpdu.copyOfRange(10, 16))
        assertArrayEquals(routerMac, mpdu.copyOfRange(16, 22))
        assertArrayEquals(Mt7601uDhcpFrames.LLC_SNAP_IPV4, mpdu.copyOfRange(24, 32))

        val ipOff = 32
        assertEquals(60, ((mpdu[ipOff + 2].toInt() and 0xFF) shl 8) or (mpdu[ipOff + 3].toInt() and 0xFF))
        assertEquals(1, mpdu[ipOff + 9].toInt() and 0xFF)
        assertArrayEquals(leasedIp, mpdu.copyOfRange(ipOff + 12, ipOff + 16))
        assertArrayEquals(publicIp, mpdu.copyOfRange(ipOff + 16, ipOff + 20))
        assertEquals(0, Mt7601uDhcpPingFrames.computeInternetChecksum(mpdu, ipOff, 20))

        val icmpOff = ipOff + 20
        assertEquals(8, mpdu[icmpOff].toInt() and 0xFF)
        assertEquals(0, mpdu[icmpOff + 1].toInt() and 0xFF)
        assertEquals(0x7601, ((mpdu[icmpOff + 4].toInt() and 0xFF) shl 8) or (mpdu[icmpOff + 5].toInt() and 0xFF))
        assertEquals(2, ((mpdu[icmpOff + 6].toInt() and 0xFF) shl 8) or (mpdu[icmpOff + 7].toInt() and 0xFF))
        assertEquals(0, Mt7601uDhcpPingFrames.computeInternetChecksum(mpdu, icmpOff, 40))
    }

    @Test
    fun `parsePostM4DhcpPingRxBuffer parses ACK filtering 0_0_0_0 DNS and parses NAK`() {
        val xid = 0xABCDEF01.toInt()
        val ackUrb = buildDhcpReplyUrb(
            xid = xid,
            msgType = 5,
            yiaddr = leasedIp,
            serverId = routerIp,
            mask = byteArrayOf(255.toByte(), 255.toByte(), 255.toByte(), 0),
            routers = listOf(byteArrayOf(0, 0, 0, 0), routerIp),
            dnsList = listOf(byteArrayOf(0, 0, 0, 0), byteArrayOf(1, 1, 1, 1), byteArrayOf(0, 0, 0, 0), publicIp),
            leaseTimeSec = 7200L,
            nakMsg = null,
            include8ByteIv = true,
            pnLenWord = 4,
        )
        val ackOut = Mt7601uDhcpPingFrames.parsePostM4DhcpPingRxBuffer(
            buffer = ackUrb,
            length = ackUrb.size,
            chipMac = chipMac,
            apBssid = apBssid,
            expectedXid = xid,
            wantDhcpAckOrNak = true,
        )
        val ack = ackOut.dhcpAckOrNak
        assertNotNull(ack)
        assertEquals(5, ack!!.msgType)
        assertEquals("192.168.1.105", ack.leasedIp)
        assertEquals("192.168.1.1", ack.serverId)
        assertEquals("255.255.255.0", ack.subnetMask)
        assertEquals(listOf("192.168.1.1"), ack.routers)
        assertEquals(listOf("1.1.1.1", "8.8.8.8"), ack.dnsServers)
        assertEquals(7200L, ack.leaseTimeSec)

        val nakUrb = buildDhcpReplyUrb(
            xid = xid,
            msgType = 6,
            yiaddr = ByteArray(4),
            serverId = routerIp,
            mask = null,
            routers = emptyList(),
            dnsList = emptyList(),
            leaseTimeSec = null,
            nakMsg = "requested address not available",
            include8ByteIv = false,
            pnLenWord = 0,
        )
        val nakOut = Mt7601uDhcpPingFrames.parsePostM4DhcpPingRxBuffer(
            buffer = nakUrb,
            length = nakUrb.size,
            chipMac = chipMac,
            apBssid = apBssid,
            expectedXid = xid,
            wantDhcpAckOrNak = true,
        )
        val nak = nakOut.dhcpAckOrNak
        assertNotNull(nak)
        assertEquals(6, nak!!.msgType)
        assertEquals("requested address not available", nak.nakMessage)
    }

    @Test
    fun `parsePostM4DhcpPingRxBuffer parses Router ARP reply and ICMP Echo reply`() {
        val arpReplyUrb = wrapRxDataMpdu(
            mpdu = buildRxArpReplyMpdu(
                senderMac = routerMac,
                senderIp = routerIp,
                targetMac = chipMac,
                targetIp = leasedIp,
            ),
            decrypt = true,
            include8ByteIv = true,
            pnLenWord = 4,
        )
        val arpOut = Mt7601uDhcpPingFrames.parsePostM4DhcpPingRxBuffer(
            buffer = arpReplyUrb,
            length = arpReplyUrb.size,
            chipMac = chipMac,
            apBssid = apBssid,
            expectedXid = 1,
            wantRouterArpFromIp = routerIp,
            clientLeasedIpBytes = leasedIp,
        )
        assertNotNull(arpOut.routerArpReply)
        assertEquals("AA:BB:CC:DD:EE:FF", arpOut.routerArpReply!!.routerMacString)
        assertArrayEquals(routerMac, arpOut.routerArpReply!!.routerMac)

        val echoReplyUrb = wrapRxDataMpdu(
            mpdu = buildRxIcmpEchoReplyMpdu(
                srcIp = publicIp,
                dstIp = leasedIp,
                id = 0x7601,
                seq = 3,
            ),
            decrypt = true,
            include8ByteIv = true,
            pnLenWord = 4,
        )
        val echoMatch = Mt7601uDhcpPingFrames.parsePostM4DhcpPingRxBuffer(
            buffer = echoReplyUrb,
            length = echoReplyUrb.size,
            chipMac = chipMac,
            apBssid = apBssid,
            expectedXid = 1,
            clientLeasedIpBytes = leasedIp,
            wantIcmpSrcIp = publicIp,
            wantIcmpId = 0x7601,
            wantIcmpSeq = 3,
        ).icmpEchoReply
        assertNotNull(echoMatch)
        assertEquals("8.8.8.8", echoMatch!!.srcIp)
        assertEquals("192.168.1.105", echoMatch.dstIp)
        assertEquals(0x7601, echoMatch.id)
        assertEquals(3, echoMatch.seq)

        // Wrong seq must not match
        assertNull(
            Mt7601uDhcpPingFrames.parsePostM4DhcpPingRxBuffer(
                buffer = echoReplyUrb,
                length = echoReplyUrb.size,
                chipMac = chipMac,
                apBssid = apBssid,
                expectedXid = 1,
                clientLeasedIpBytes = leasedIp,
                wantIcmpSrcIp = publicIp,
                wantIcmpId = 0x7601,
                wantIcmpSeq = 1,
            ).icmpEchoReply,
        )
    }

    @Test
    fun `buildCopySummaryText includes Step 16b+16c stages and clean no-internet note`() {
        val result = Mt7601uDhcpPingResult(
            targetSsid = "Tawhid",
            apFound = true,
            apBssid = "70:4F:57:55:6E:88",
            apChannel = 1,
            apRssiDbm = -44,
            authStatusCode = 0,
            assocStatusCode = 0,
            assocAid = 4,
            m3MicOk = true,
            m4Sent = true,
            m4Acked = true,
            ptkInstalled = true,
            gtkInstalled = true,
            gtkKeyId = 1,
            gtkCipherLabel = "CCMP",
            groupM1Received = false,
            groupM2Sent = false,
            xidHex = "0x2468ACE0",
            discoverSentCount = 1,
            offerReceived = true,
            offeredIp = "192.168.1.105",
            requestSentCount = 1,
            dhcpAcked = true,
            dhcpNakReceived = false,
            nakMessage = null,
            leasedIp = "192.168.1.105",
            serverId = "192.168.1.1",
            subnetMask = "255.255.255.0",
            routerIp = "192.168.1.1",
            dnsServers = "1.1.1.1, 8.8.8.8",
            leaseTimeSec = 7200L,
            routerArpSentCount = 1,
            routerMac = "AA:BB:CC:DD:EE:FF",
            routerPingSent = 3,
            routerPingReplies = 3,
            routerPingRttsMs = listOf(4.2, 3.8, 4.0),
            publicPingSent = 3,
            publicPingReplies = 0,
            publicPingRttsMs = emptyList(),
            publicPingStatusNote = "no reply (router may have no internet)",
            txDataFramesSent = 10,
            maxTxDataFramesCap = 12,
            dhcpReleaseSent = true,
            totalRxFrames = 9,
            dataFrames = 8,
            protectedDataFrames = 8,
            decryptCount = 8,
            icvErrCount = 0,
            micErrCount = 0,
            rxFlagLogs = listOf("RX len=92 DECRYPT=1 ICVERR=0 MICERR=0 prot=1"),
            keysWiped = true,
            deauthSent = true,
            txStatEntries = listOf(Mt7601uTxStatEntry(0, 12, success = true, ackReq = true, wcid = 1, rate = 0)),
            macSysCtrlFinal = 0,
            elapsedMs = 1850L,
            bbpVersionByte = 0x76,
            summaryHeadline = "ACK 192.168.1.105 | Router 3/3 | 8.8.8.8 0/3: Tawhid (1850ms)",
        )
        val logs = listOf(
            LogEntry(1L, "12:00:00.000", LogLevel.STEP, "Step 16b+16c: DHCP Lease + Ping", null),
            LogEntry(2L, "12:00:02.000", LogLevel.SUCCESS, "=== STEP 16b+16c SUMMARY: PASS ===", "DHCP ACK=yes (192.168.1.105)\nError: NONE"),
        )
        val summary = StepLogFormatter.buildCopySummaryText(
            logs = logs,
            runAllState = RunAllState(step16bcStatus = StepRunStatus.PASS),
            dhcpPingResult = result,
        )
        assertTrue(summary.contains("=== STEP 16b+16c SUMMARY: PASS ==="))
        assertTrue(summary.contains("16b+16c DHCP ACK: yes"))
        assertTrue(summary.contains("16b+16c Lease: ip=192.168.1.105 | mask=255.255.255.0 | router=192.168.1.1 | dns=1.1.1.1, 8.8.8.8 | lease=7200s"))
        assertTrue(summary.contains("16b+16c Router MAC=AA:BB:CC:DD:EE:FF (ARP sent=1) | Router Ping=3/3"))
        assertTrue(summary.contains("16b+16c Public Ping (8.8.8.8)=0/3 (no reply (router may have no internet))"))
        assertTrue(summary.contains("16b+16c TX=10/12 | Release=true | KeysWiped=true | Deauth=true"))
    }

    private fun buildDhcpReplyUrb(
        xid: Int,
        msgType: Int,
        yiaddr: ByteArray,
        serverId: ByteArray?,
        mask: ByteArray?,
        routers: List<ByteArray>,
        dnsList: List<ByteArray>,
        leaseTimeSec: Long?,
        nakMsg: String?,
        include8ByteIv: Boolean,
        pnLenWord: Int,
    ): ByteArray {
        val opts = buildList<Byte> {
            add(53); add(1); add(msgType.toByte())
            if (serverId != null) {
                add(54); add(4); serverId.forEach { add(it) }
            }
            if (mask != null) {
                add(1); add(4); mask.forEach { add(it) }
            }
            if (routers.isNotEmpty()) {
                add(3); add((routers.size * 4).toByte())
                routers.forEach { r -> r.forEach { add(it) } }
            }
            if (dnsList.isNotEmpty()) {
                add(6); add((dnsList.size * 4).toByte())
                dnsList.forEach { d -> d.forEach { add(it) } }
            }
            if (leaseTimeSec != null) {
                add(51); add(4)
                add(((leaseTimeSec ushr 24) and 0xFF).toByte())
                add(((leaseTimeSec ushr 16) and 0xFF).toByte())
                add(((leaseTimeSec ushr 8) and 0xFF).toByte())
                add((leaseTimeSec and 0xFF).toByte())
            }
            if (nakMsg != null) {
                val b = nakMsg.toByteArray(Charsets.UTF_8)
                add(56); add(b.size.toByte()); b.forEach { add(it) }
            }
            add(255.toByte())
        }.toByteArray()

        val bootpLen = maxOf(300, 240 + opts.size)
        val bootp = ByteArray(bootpLen)
        bootp[0] = 2
        bootp[1] = 1
        bootp[2] = 6
        bootp[4] = ((xid ushr 24) and 0xFF).toByte()
        bootp[5] = ((xid ushr 16) and 0xFF).toByte()
        bootp[6] = ((xid ushr 8) and 0xFF).toByte()
        bootp[7] = (xid and 0xFF).toByte()
        yiaddr.copyInto(bootp, 16)
        chipMac.copyInto(bootp, 28)
        Mt7601uDhcpFrames.DHCP_MAGIC_COOKIE.copyInto(bootp, 236)
        opts.copyInto(bootp, 240)

        val udpLen = 8 + bootp.size
        val ipLen = 20 + udpLen
        val ivLen = if (include8ByteIv) 8 else 0
        val mpdu = ByteArray(24 + ivLen + 8 + ipLen)
        mpdu[0] = 0x08
        mpdu[1] = 0x42
        chipMac.copyInto(mpdu, 4)
        apBssid.copyInto(mpdu, 10)
        apBssid.copyInto(mpdu, 16)

        val bodyOff = 24 + ivLen
        Mt7601uDhcpFrames.LLC_SNAP_IPV4.copyInto(mpdu, bodyOff)
        val ipOff = bodyOff + 8
        mpdu[ipOff] = 0x45
        mpdu[ipOff + 2] = ((ipLen ushr 8) and 0xFF).toByte()
        mpdu[ipOff + 3] = (ipLen and 0xFF).toByte()
        mpdu[ipOff + 9] = 17
        val udpOff = ipOff + 20
        mpdu[udpOff + 1] = 67
        mpdu[udpOff + 3] = 68
        mpdu[udpOff + 4] = ((udpLen ushr 8) and 0xFF).toByte()
        mpdu[udpOff + 5] = (udpLen and 0xFF).toByte()
        bootp.copyInto(mpdu, udpOff + 8)
        return wrapRxDataMpdu(mpdu, decrypt = true, include8ByteIv = include8ByteIv, pnLenWord = pnLenWord)
    }

    private fun buildRxArpReplyMpdu(
        senderMac: ByteArray,
        senderIp: ByteArray,
        targetMac: ByteArray,
        targetIp: ByteArray,
    ): ByteArray {
        val ivLen = 8
        val mpdu = ByteArray(24 + ivLen + 8 + 28)
        mpdu[0] = 0x08
        mpdu[1] = 0x42
        chipMac.copyInto(mpdu, 4)
        apBssid.copyInto(mpdu, 10)
        apBssid.copyInto(mpdu, 16)

        val bodyOff = 24 + ivLen
        Mt7601uWpa2CompleteFrames.LLC_SNAP_ARP.copyInto(mpdu, bodyOff)
        val arpOff = bodyOff + 8
        mpdu[arpOff + 1] = 1
        mpdu[arpOff + 2] = 0x08
        mpdu[arpOff + 4] = 6
        mpdu[arpOff + 5] = 4
        mpdu[arpOff + 7] = 2 // reply
        senderMac.copyInto(mpdu, arpOff + 8)
        senderIp.copyInto(mpdu, arpOff + 14)
        targetMac.copyInto(mpdu, arpOff + 18)
        targetIp.copyInto(mpdu, arpOff + 24)
        return mpdu
    }

    private fun buildRxIcmpEchoReplyMpdu(
        srcIp: ByteArray,
        dstIp: ByteArray,
        id: Int,
        seq: Int,
    ): ByteArray {
        val ivLen = 8
        val ipLen = 20 + 40
        val mpdu = ByteArray(24 + ivLen + 8 + ipLen)
        mpdu[0] = 0x08
        mpdu[1] = 0x42
        chipMac.copyInto(mpdu, 4)
        apBssid.copyInto(mpdu, 10)
        apBssid.copyInto(mpdu, 16)

        val bodyOff = 24 + ivLen
        Mt7601uDhcpFrames.LLC_SNAP_IPV4.copyInto(mpdu, bodyOff)
        val ipOff = bodyOff + 8
        mpdu[ipOff] = 0x45
        mpdu[ipOff + 2] = ((ipLen ushr 8) and 0xFF).toByte()
        mpdu[ipOff + 3] = (ipLen and 0xFF).toByte()
        mpdu[ipOff + 8] = 64
        mpdu[ipOff + 9] = 1
        srcIp.copyInto(mpdu, ipOff + 12)
        dstIp.copyInto(mpdu, ipOff + 16)

        val icmpOff = ipOff + 20
        mpdu[icmpOff] = 0 // Echo Reply
        mpdu[icmpOff + 1] = 0
        mpdu[icmpOff + 4] = ((id ushr 8) and 0xFF).toByte()
        mpdu[icmpOff + 5] = (id and 0xFF).toByte()
        mpdu[icmpOff + 6] = ((seq ushr 8) and 0xFF).toByte()
        mpdu[icmpOff + 7] = (seq and 0xFF).toByte()
        return mpdu
    }

    private fun wrapRxDataMpdu(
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
