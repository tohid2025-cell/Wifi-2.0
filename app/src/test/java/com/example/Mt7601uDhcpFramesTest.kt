package com.example

import com.example.usb.LogEntry
import com.example.usb.LogLevel
import com.example.usb.Mt7601uActiveScanner
import com.example.usb.Mt7601uDhcpFrames
import com.example.usb.Mt7601uDhcpResult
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

class Mt7601uDhcpFramesTest {

    private val apBssid = byteArrayOf(0x70, 0x4F, 0x57, 0x55, 0x6E, 0x88.toByte())
    private val chipMac = byteArrayOf(0x00, 0x11, 0x22, 0x33, 0x44, 0x55)

    @Test
    fun `buildProtectedDhcpDiscoverMpdu constructs valid 80211 IPv4 UDP BOOTP Discover with flags=0`() {
        val xid = 0x1234ABCD
        val mpdu = Mt7601uDhcpFrames.buildProtectedDhcpDiscoverMpdu(
            apBssid = apBssid,
            chipMac = chipMac,
            xid = xid,
        )

        // 24B 802.11 + 8B LLC/SNAP + 20B IPv4 + 8B UDP + 300B BOOTP = 360B (no 8B IV slot)
        assertEquals(360, mpdu.size)

        // 802.11 MAC header: FC=0x4108 (ToDS + Protected + Data)
        assertEquals(0x4108, Mt7601uProtocol.decodeLe16(mpdu, 0))
        assertArrayEquals(apBssid, mpdu.copyOfRange(4, 10))
        assertArrayEquals(chipMac, mpdu.copyOfRange(10, 16))
        assertArrayEquals(ByteArray(6) { 0xFF.toByte() }, mpdu.copyOfRange(16, 22))

        // LLC/SNAP 0x0800
        assertArrayEquals(Mt7601uDhcpFrames.LLC_SNAP_IPV4, mpdu.copyOfRange(24, 32))

        // IPv4 header
        val ipOff = 32
        assertEquals(0x45, mpdu[ipOff].toInt() and 0xFF)
        val ipTotalLen = ((mpdu[ipOff + 2].toInt() and 0xFF) shl 8) or (mpdu[ipOff + 3].toInt() and 0xFF)
        assertEquals(328, ipTotalLen)
        assertEquals(17, mpdu[ipOff + 9].toInt() and 0xFF) // UDP
        assertArrayEquals(ByteArray(4), mpdu.copyOfRange(ipOff + 12, ipOff + 16)) // 0.0.0.0
        assertArrayEquals(ByteArray(4) { 0xFF.toByte() }, mpdu.copyOfRange(ipOff + 16, ipOff + 20)) // 255.255.255.255
        val csum = Mt7601uDhcpFrames.computeIpv4HeaderChecksum(mpdu, ipOff, 20)
        val storedCsum = ((mpdu[ipOff + 10].toInt() and 0xFF) shl 8) or (mpdu[ipOff + 11].toInt() and 0xFF)
        assertEquals(csum, storedCsum)

        // UDP header: 68 -> 67, len=308, csum=0
        val udpOff = ipOff + 20
        assertEquals(68, ((mpdu[udpOff].toInt() and 0xFF) shl 8) or (mpdu[udpOff + 1].toInt() and 0xFF))
        assertEquals(67, ((mpdu[udpOff + 2].toInt() and 0xFF) shl 8) or (mpdu[udpOff + 3].toInt() and 0xFF))
        assertEquals(308, ((mpdu[udpOff + 4].toInt() and 0xFF) shl 8) or (mpdu[udpOff + 5].toInt() and 0xFF))
        assertEquals(0, ((mpdu[udpOff + 6].toInt() and 0xFF) shl 8) or (mpdu[udpOff + 7].toInt() and 0xFF))

        // BOOTP/DHCP payload
        val bootpOff = udpOff + 8
        assertEquals(1, mpdu[bootpOff].toInt() and 0xFF) // BOOTREQUEST
        assertEquals(1, mpdu[bootpOff + 1].toInt() and 0xFF) // Ethernet
        assertEquals(6, mpdu[bootpOff + 2].toInt() and 0xFF) // hlen
        val parsedXid = ((mpdu[bootpOff + 4].toInt() and 0xFF) shl 24) or
            ((mpdu[bootpOff + 5].toInt() and 0xFF) shl 16) or
            ((mpdu[bootpOff + 6].toInt() and 0xFF) shl 8) or
            (mpdu[bootpOff + 7].toInt() and 0xFF)
        assertEquals(xid, parsedXid)
        // flags = 0 (no broadcast flag)
        assertEquals(0, mpdu[bootpOff + 10].toInt() and 0xFF)
        assertEquals(0, mpdu[bootpOff + 11].toInt() and 0xFF)
        assertArrayEquals(chipMac, mpdu.copyOfRange(bootpOff + 28, bootpOff + 34))
        assertArrayEquals(Mt7601uDhcpFrames.DHCP_MAGIC_COOKIE, mpdu.copyOfRange(bootpOff + 236, bootpOff + 240))
        // Options: 53=1, 55=(1,3,6,51,54), 255
        var opt = bootpOff + 240
        assertEquals(53, mpdu[opt++].toInt() and 0xFF)
        assertEquals(1, mpdu[opt++].toInt() and 0xFF)
        assertEquals(1, mpdu[opt++].toInt() and 0xFF)
        assertEquals(55, mpdu[opt++].toInt() and 0xFF)
        assertEquals(5, mpdu[opt++].toInt() and 0xFF)
        assertArrayEquals(byteArrayOf(1, 3, 6, 51, 54), mpdu.copyOfRange(opt, opt + 5))
        opt += 5
        assertEquals(255, mpdu[opt].toInt() and 0xFF)
    }

    @Test
    fun `parsePostM4DhcpRxBuffer parses unicast and broadcast DHCP Offers with PN_LEN shift`() {
        val xid = 0xCAFEBABE.toInt()
        val unicastOfferUrb = buildRxDataUrb(
            addr1 = chipMac,
            addr2 = apBssid,
            xid = xid,
            offeredIp = byteArrayOf(192.toByte(), 168.toByte(), 1, 105),
            serverId = byteArrayOf(192.toByte(), 168.toByte(), 1, 1),
            subnetMask = byteArrayOf(255.toByte(), 255.toByte(), 255.toByte(), 0),
            router = byteArrayOf(192.toByte(), 168.toByte(), 1, 1),
            dns = byteArrayOf(8, 8, 8, 8),
            leaseTimeSec = 86400L,
            dhcpMsgType = 2,
            dstUdpPort = 68,
            decrypt = true,
            icvErr = false,
            micErr = false,
            include8ByteIv = true,
            pnLenWord = 4,
        )

        val uniRes = Mt7601uDhcpFrames.parsePostM4DhcpRxBuffer(
            buffer = unicastOfferUrb,
            length = unicastOfferUrb.size,
            chipMac = chipMac,
            apBssid = apBssid,
            expectedXid = xid,
            wantGroupM1 = false,
            wantDhcpOffer = true,
        )
        assertEquals(1, uniRes.framesInUrb)
        assertEquals(1, uniRes.dataFrameDiags.size)
        val offer = uniRes.dhcpOffer
        assertNotNull(offer)
        assertFalse(offer!!.isBroadcast)
        assertEquals("192.168.1.105", offer.offeredIp)
        assertEquals("192.168.1.1", offer.serverId)
        assertEquals("255.255.255.0", offer.subnetMask)
        assertEquals("192.168.1.1", offer.routers)
        assertEquals("8.8.8.8", offer.dnsServers)
        assertEquals(86400L, offer.leaseTimeSec)

        // Broadcast OFFER
        val broadcastOfferUrb = buildRxDataUrb(
            addr1 = ByteArray(6) { 0xFF.toByte() },
            addr2 = apBssid,
            xid = xid,
            offeredIp = byteArrayOf(10, 0, 0, 50),
            serverId = byteArrayOf(10, 0, 0, 1),
            subnetMask = byteArrayOf(255.toByte(), 255.toByte(), 0, 0),
            router = byteArrayOf(10, 0, 0, 1),
            dns = byteArrayOf(1, 1, 1, 1),
            leaseTimeSec = 3600L,
            dhcpMsgType = 2,
            dstUdpPort = 68,
            decrypt = true,
            icvErr = false,
            micErr = false,
            include8ByteIv = false,
            pnLenWord = 0,
        )
        val bcastRes = Mt7601uDhcpFrames.parsePostM4DhcpRxBuffer(
            buffer = broadcastOfferUrb,
            length = broadcastOfferUrb.size,
            chipMac = chipMac,
            apBssid = apBssid,
            expectedXid = xid,
            wantGroupM1 = false,
            wantDhcpOffer = true,
        )
        val bcastOffer = bcastRes.dhcpOffer
        assertNotNull(bcastOffer)
        assertTrue(bcastOffer!!.isBroadcast)
        assertEquals("10.0.0.50", bcastOffer.offeredIp)
        assertEquals(3600L, bcastOffer.leaseTimeSec)
    }

    @Test
    fun `parsePostM4DhcpRxBuffer rejects wrong xid, wrong port, wrong msg type, and undecrypted frames`() {
        val xid = 0x55667788

        // Wrong xid
        val wrongXidUrb = buildRxDataUrb(
            addr1 = chipMac, addr2 = apBssid, xid = xid + 1,
            offeredIp = byteArrayOf(192.toByte(), 168.toByte(), 1, 2),
            serverId = null, subnetMask = null, router = null, dns = null, leaseTimeSec = null,
            dhcpMsgType = 2, dstUdpPort = 68, decrypt = true, icvErr = false, micErr = false,
            include8ByteIv = false, pnLenWord = 0,
        )
        assertNull(
            Mt7601uDhcpFrames.parsePostM4DhcpRxBuffer(
                wrongXidUrb, wrongXidUrb.size, chipMac, apBssid, xid, false, true,
            ).dhcpOffer,
        )

        // Wrong DHCP message type (5 = ACK instead of 2 = OFFER)
        val ackUrb = buildRxDataUrb(
            addr1 = chipMac, addr2 = apBssid, xid = xid,
            offeredIp = byteArrayOf(192.toByte(), 168.toByte(), 1, 2),
            serverId = null, subnetMask = null, router = null, dns = null, leaseTimeSec = null,
            dhcpMsgType = 5, dstUdpPort = 68, decrypt = true, icvErr = false, micErr = false,
            include8ByteIv = false, pnLenWord = 0,
        )
        assertNull(
            Mt7601uDhcpFrames.parsePostM4DhcpRxBuffer(
                ackUrb, ackUrb.size, chipMac, apBssid, xid, false, true,
            ).dhcpOffer,
        )

        // Wrong UDP dst port (69 instead of 68)
        val wrongPortUrb = buildRxDataUrb(
            addr1 = chipMac, addr2 = apBssid, xid = xid,
            offeredIp = byteArrayOf(192.toByte(), 168.toByte(), 1, 2),
            serverId = null, subnetMask = null, router = null, dns = null, leaseTimeSec = null,
            dhcpMsgType = 2, dstUdpPort = 69, decrypt = true, icvErr = false, micErr = false,
            include8ByteIv = false, pnLenWord = 0,
        )
        assertNull(
            Mt7601uDhcpFrames.parsePostM4DhcpRxBuffer(
                wrongPortUrb, wrongPortUrb.size, chipMac, apBssid, xid, false, true,
            ).dhcpOffer,
        )

        // Protected but DECRYPT=0 -> must NOT accept Offer, MUST record Protected diag
        val undecryptedUrb = buildRxDataUrb(
            addr1 = chipMac, addr2 = apBssid, xid = xid,
            offeredIp = byteArrayOf(192.toByte(), 168.toByte(), 1, 2),
            serverId = null, subnetMask = null, router = null, dns = null, leaseTimeSec = null,
            dhcpMsgType = 2, dstUdpPort = 68, decrypt = false, icvErr = true, micErr = false,
            include8ByteIv = false, pnLenWord = 0,
        )
        val undecRes = Mt7601uDhcpFrames.parsePostM4DhcpRxBuffer(
            undecryptedUrb, undecryptedUrb.size, chipMac, apBssid, xid, false, true,
        )
        assertNull(undecRes.dhcpOffer)
        assertEquals(1, undecRes.dataFrameDiags.size)
        assertTrue(undecRes.dataFrameDiags[0].isProtected)
        assertFalse(undecRes.dataFrameDiags[0].flags.decrypt)
        assertTrue(undecRes.dataFrameDiags[0].flags.icvErr)
    }

    @Test
    fun `buildCopySummaryText includes Step 16a Offer details`() {
        val result = Mt7601uDhcpResult(
            targetSsid = "Tawhid",
            apFound = true,
            apBssid = "70:4F:57:55:6E:88",
            apChannel = 1,
            apRssiDbm = -45,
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
            xidHex = "0x1234ABCD",
            discoverSentCount = 1,
            offerReceived = true,
            offerTransportType = "unicast (pairwise key)",
            outcomeCategory = "Offer received unicast (pairwise key)",
            offeredIp = "192.168.1.105",
            serverId = "192.168.1.1",
            subnetMask = "255.255.255.0",
            routerIp = "192.168.1.1",
            dnsServers = "8.8.8.8",
            leaseTimeSec = 86400L,
            totalRxFrames = 3,
            dataFrames = 1,
            protectedDataFrames = 1,
            decryptCount = 1,
            icvErrCount = 0,
            micErrCount = 0,
            rxFlagLogs = listOf("RX len=360 DECRYPT=1 ICVERR=0 MICERR=0 prot=1"),
            keysWiped = true,
            deauthSent = true,
            txStatEntries = listOf(Mt7601uTxStatEntry(0, 12, success = true, ackReq = true, wcid = 1, rate = 0)),
            macSysCtrlFinal = 0,
            elapsedMs = 950L,
            bbpVersionByte = 0x76,
            summaryHeadline = "Offer received unicast (pairwise key) -> 192.168.1.105",
        )
        val logs = listOf(
            LogEntry(1L, "12:00:00.000", LogLevel.STEP, "Step 16a: DHCP DISCOVER / OFFER only", null),
            LogEntry(2L, "12:00:01.000", LogLevel.SUCCESS, "=== STEP 16a SUMMARY: PASS ===", "AP=Tawhid\nError: NONE"),
        )
        val summary = StepLogFormatter.buildCopySummaryText(
            logs = logs,
            runAllState = RunAllState(step16aStatus = StepRunStatus.PASS),
            dhcpResult = result,
        )
        assertTrue(summary.contains("16a AP: Tawhid | 70:4F:57:55:6E:88 | ch 1 | -45 dBm"))
        assertTrue(summary.contains("16a Outcome: Offer received unicast (pairwise key)"))
        assertTrue(summary.contains("16a DHCP: discover=1/3 | xid=0x1234ABCD | offer=true (unicast (pairwise key))"))
        assertTrue(summary.contains("16a Offered: ip=192.168.1.105 | serverId=192.168.1.1 | mask=255.255.255.0 | router=192.168.1.1 | dns=8.8.8.8 | lease=86400s"))
        assertTrue(summary.contains("16a RX: total=3 data=1 prot=1 DECRYPT=1 ICVERR=0 MICERR=0"))
    }

    private fun buildRxDataUrb(
        addr1: ByteArray,
        addr2: ByteArray,
        xid: Int,
        offeredIp: ByteArray,
        serverId: ByteArray?,
        subnetMask: ByteArray?,
        router: ByteArray?,
        dns: ByteArray?,
        leaseTimeSec: Long?,
        dhcpMsgType: Int,
        dstUdpPort: Int,
        decrypt: Boolean,
        icvErr: Boolean,
        micErr: Boolean,
        include8ByteIv: Boolean,
        pnLenWord: Int,
    ): ByteArray {
        val optBytes = buildList<Byte> {
            add(53); add(1); add(dhcpMsgType.toByte())
            if (serverId != null) {
                add(54); add(4); serverId.forEach { add(it) }
            }
            if (subnetMask != null) {
                add(1); add(4); subnetMask.forEach { add(it) }
            }
            if (router != null) {
                add(3); add(4); router.forEach { add(it) }
            }
            if (dns != null) {
                add(6); add(4); dns.forEach { add(it) }
            }
            if (leaseTimeSec != null) {
                add(51); add(4)
                add(((leaseTimeSec ushr 24) and 0xFF).toByte())
                add(((leaseTimeSec ushr 16) and 0xFF).toByte())
                add(((leaseTimeSec ushr 8) and 0xFF).toByte())
                add((leaseTimeSec and 0xFF).toByte())
            }
            add(255.toByte())
        }.toByteArray()

        val bootpLen = maxOf(300, 240 + optBytes.size)
        val bootp = ByteArray(bootpLen)
        bootp[0] = 2 // BOOTREPLY
        bootp[1] = 1
        bootp[2] = 6
        bootp[4] = ((xid ushr 24) and 0xFF).toByte()
        bootp[5] = ((xid ushr 16) and 0xFF).toByte()
        bootp[6] = ((xid ushr 8) and 0xFF).toByte()
        bootp[7] = (xid and 0xFF).toByte()
        offeredIp.copyInto(bootp, destinationOffset = 16)
        chipMac.copyInto(bootp, destinationOffset = 28)
        Mt7601uDhcpFrames.DHCP_MAGIC_COOKIE.copyInto(bootp, destinationOffset = 236)
        optBytes.copyInto(bootp, destinationOffset = 240)

        val udpLen = 8 + bootp.size
        val ipLen = 20 + udpLen
        val ivLen = if (include8ByteIv) 8 else 0
        val mpduLen = 24 + ivLen + Mt7601uDhcpFrames.LLC_SNAP_IPV4.size + ipLen
        val mpdu = ByteArray(mpduLen)
        // FC = 0x4208 (FromDS=1, Protected=1, Data)
        mpdu[0] = 0x08
        mpdu[1] = 0x42
        addr1.copyInto(mpdu, 4)
        addr2.copyInto(mpdu, 10)
        addr2.copyInto(mpdu, 16)

        val bodyOff = 24 + ivLen
        Mt7601uDhcpFrames.LLC_SNAP_IPV4.copyInto(mpdu, bodyOff)
        val ipOff = bodyOff + 8
        mpdu[ipOff] = 0x45
        mpdu[ipOff + 2] = ((ipLen ushr 8) and 0xFF).toByte()
        mpdu[ipOff + 3] = (ipLen and 0xFF).toByte()
        mpdu[ipOff + 9] = 17
        val udpOff = ipOff + 20
        mpdu[udpOff] = 0
        mpdu[udpOff + 1] = 67
        mpdu[udpOff + 2] = ((dstUdpPort ushr 8) and 0xFF).toByte()
        mpdu[udpOff + 3] = (dstUdpPort and 0xFF).toByte()
        mpdu[udpOff + 4] = ((udpLen ushr 8) and 0xFF).toByte()
        mpdu[udpOff + 5] = (udpLen and 0xFF).toByte()
        bootp.copyInto(mpdu, udpOff + 8)

        val paddedMpduLen = (mpduLen + 3) and 3.inv()
        val dmaLen = Mt7601uPassiveScanner.MT_RXWI_SIZE + paddedMpduLen
        val totalSeg = Mt7601uPassiveScanner.MT_DMA_HDRS + dmaLen
        val urb = ByteArray(totalSeg)

        // DMA header: dmaLen (LE16) at 0
        urb[0] = (dmaLen and 0xFF).toByte()
        urb[1] = ((dmaLen ushr 8) and 0xFF).toByte()

        // RXWI rxinfo (LE32) at offset 4
        var rxinfo = 0
        if (decrypt) rxinfo = rxinfo or Mt7601uWpa2CompleteFrames.MT_RXINFO_DECRYPT
        if (icvErr) rxinfo = rxinfo or Mt7601uWpa2CompleteFrames.MT_RXINFO_ICVERR
        if (micErr) rxinfo = rxinfo or Mt7601uWpa2CompleteFrames.MT_RXINFO_MICERR
        rxinfo = rxinfo or ((pnLenWord and 0x07) shl Mt7601uWpa2CompleteFrames.MT_RXINFO_PN_LEN_SHIFT)
        writeLe32(urb, 4, rxinfo)

        // RXWI ctl (LE32) at offset 8: MPDU len
        val ctl = (mpduLen and Mt7601uPassiveScanner.MT_RXWI_CTL_MPDU_LEN_MASK) shl
            Mt7601uPassiveScanner.MT_RXWI_CTL_MPDU_LEN_SHIFT
        writeLe32(urb, 8, ctl)

        // MPDU at 4 + MT_RXWI_SIZE
        mpdu.copyInto(urb, 4 + Mt7601uPassiveScanner.MT_RXWI_SIZE)

        // FCE_INFO at end (pktType = DMA_PACKET = 0 -> already 0, leave explicit)
        val fce = (Mt7601uPassiveScanner.DMA_PACKET and Mt7601uPassiveScanner.MT_RXD_INFO_TYPE_MASK) shl
            Mt7601uPassiveScanner.MT_RXD_INFO_TYPE_SHIFT
        writeLe32(urb, totalSeg - Mt7601uPassiveScanner.MT_FCE_INFO_LEN, fce)
        return urb
    }

    private fun writeLe32(buf: ByteArray, off: Int, v: Int) {
        buf[off] = (v and 0xFF).toByte()
        buf[off + 1] = ((v ushr 8) and 0xFF).toByte()
        buf[off + 2] = ((v ushr 16) and 0xFF).toByte()
        buf[off + 3] = ((v ushr 24) and 0xFF).toByte()
    }
}
