package com.example

import com.example.usb.Mt7601uProtocol
import com.example.usb.Mt7601uSessionFrames
import com.example.usb.Mt7601uTxStatEntry
import com.example.usb.Mt7601uVpnPackets
import com.example.usb.Mt7601uWpa2Frames
import com.example.usb.SpeedDebugController
import com.example.usb.SpeedDebugSettings
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SpeedDebugPhase2Test {

    @Before
    fun setUp() {
        SpeedDebugController.resetSettingsToDefaults()
        SpeedDebugController.resetCounters()
    }

    @After
    fun tearDown() {
        SpeedDebugController.resetSettingsToDefaults()
        SpeedDebugController.resetCounters()
    }

    @Test
    fun speedDebugSettings_allTogglesDefaultOffAndMtuDefaultsTo1400() {
        val defaults = SpeedDebugSettings()
        assertFalse(defaults.parallelRxUrbs)
        assertFalse(defaults.txBatchQueue)
        assertFalse(defaults.vpnFastLoop)
        assertFalse(defaults.mtu1500)
        assertTrue(defaults.htRatesEnabled)
        assertEquals(1400, defaults.activeMtu)

        SpeedDebugController.setMtu1500(true)
        assertEquals(1500, SpeedDebugController.currentSettings().activeMtu)
        SpeedDebugController.resetSettingsToDefaults()
        assertEquals(1400, SpeedDebugController.currentSettings().activeMtu)
    }

    @Test
    fun speedDebugController_accountsMbpsPeakRetriesErrorsDropsAndReset() {
        SpeedDebugController.updatePhyAndRate("HT MCS 7 (20MHz)", 65)
        SpeedDebugController.recordTxBytes(125_000L) // 1,000,000 bits
        SpeedDebugController.recordRxBytes(250_000L) // 2,000,000 bits
        SpeedDebugController.recordTxRetries(3)
        SpeedDebugController.recordRxErrors(2)
        SpeedDebugController.recordDrops(4)

        val snap = SpeedDebugController.tickMbpsWindow(nowMs = 1_000L, summaryNote = "test")
        assertEquals(1.0, snap.txMbps, 0.01)
        assertEquals(2.0, snap.rxMbps, 0.01)
        assertEquals(1.0, snap.peakTxMbps, 0.01)
        assertEquals(2.0, snap.peakRxMbps, 0.01)
        assertEquals(3L, snap.txRetries)
        assertEquals(2L, snap.rxErrors)
        assertEquals(4L, snap.drops)
        assertEquals("HT MCS 7 (20MHz)", snap.activePhyLabel)
        assertEquals(65, snap.activeRateMbps)

        SpeedDebugController.resetCounters()
        val afterReset = SpeedDebugController.telemetry.value
        assertEquals(0.0, afterReset.txMbps, 0.0001)
        assertEquals(0.0, afterReset.rxMbps, 0.0001)
        assertEquals(0L, afterReset.txRetries)
        assertEquals(0L, afterReset.rxErrors)
        assertEquals(0L, afterReset.drops)
    }

    @Test
    fun htCapabilitiesIe_andAssocRequest_includeTag45With20MhzNoAggrMcs0To7() {
        val htIe = Mt7601uWpa2Frames.buildStaHtCapabilitiesIe20Mhz()
        assertEquals(28, htIe.size)
        assertEquals(Mt7601uWpa2Frames.WLAN_EID_HT_CAP, htIe[0].toInt() and 0xFF)
        assertEquals(26, htIe[1].toInt() and 0xFF)
        val htCapInfo = (htIe[2].toInt() and 0xFF) or ((htIe[3].toInt() and 0xFF) shl 8)
        assertEquals(0x010C, htCapInfo)
        assertEquals(0, htCapInfo and 0x0002) // 20 MHz only (SUP_WIDTH_20_40 = 0)
        assertEquals(0, htCapInfo and 0x0060) // Short GI 20 & 40 off
        assertEquals(0, htCapInfo and 0x0010) // Greenfield off
        assertEquals(0x00, htIe[4].toInt() and 0xFF) // no aggregation (A-MPDU params = 0)
        assertEquals(0xFF, htIe[5].toInt() and 0xFF) // rx_mask[0] = MCS 0..7
        for (i in 6..16) {
            assertEquals("rx_mask/highest byte $i must be 0 for single stream", 0, htIe[i].toInt() and 0xFF)
        }
        assertEquals(0x01, htIe[17].toInt() and 0xFF) // tx_params: TX MCS set defined
        for (i in 18..20) {
            assertEquals("reserved MCS byte $i must be 0", 0, htIe[i].toInt() and 0xFF)
        }

        val bssid = byteArrayOf(0x70, 0x4F, 0x57, 0x55, 0x6E, 0x88.toByte())
        val sta = byteArrayOf(0x02, 0x11, 0x22, 0x33, 0x44, 0x55)
        val rsn = Mt7601uWpa2Frames.buildStaRsnIe()

        val withoutHt = Mt7601uWpa2Frames.buildWpa2AssocRequestMpdu(
            apBssid = bssid,
            chipMac = sta,
            apCapInfo = 0x0411,
            ssidRawBytes = "TestAP".toByteArray(),
            rsnIe = rsn,
            htCapabilitiesIe = null,
        )
        val withHt = Mt7601uWpa2Frames.buildWpa2AssocRequestMpdu(
            apBssid = bssid,
            chipMac = sta,
            apCapInfo = 0x0411,
            ssidRawBytes = "TestAP".toByteArray(),
            rsnIe = rsn,
            htCapabilitiesIe = htIe,
        )
        assertEquals(withoutHt.size + 28, withHt.size)
        assertArrayEquals(htIe, withHt.copyOfRange(withoutHt.size, withHt.size))
    }

    @Test
    fun adaptiveSessionRateController_fallsBackMcs7ToMcs5ToMcs3ToOfdm54() {
        val ofdmDefault = Mt7601uSessionFrames.AdaptiveSessionRateController(htEnabled = false)
        assertFalse(ofdmDefault.isUsingHt())
        assertEquals("OFDM", ofdmDefault.currentPhyLabel())
        assertEquals(54, ofdmDefault.currentMbps())
        assertEquals(0x4007, ofdmDefault.currentRateCtl())

        // Starts at HT mixed mode MCS 7 (0x8007, 65 Mbps)
        val ht = Mt7601uSessionFrames.AdaptiveSessionRateController(htEnabled = true)
        assertTrue(ht.isUsingHt())
        assertEquals(7, ht.currentHtMcsIndex())
        assertEquals("HT MCS7", ht.currentPhyLabel())
        assertEquals(65, ht.currentMbps())
        assertEquals(0x8007, ht.currentRateCtl())

        // Single or minor failures (< 6) do NOT trigger step-down
        repeat(5) {
            assertEquals(null, ht.onTxStat(Mt7601uTxStatEntry(0, 1, success = false, ackReq = true, wcid = 1, rate = ht.currentRateCtl())))
        }
        assertEquals(7, ht.currentHtMcsIndex())

        // 6th ACK failure steps MCS 7 -> MCS 5
        val toMcs5 = ht.onTxStat(Mt7601uTxStatEntry(0, 1, success = false, ackReq = true, wcid = 1, rate = ht.currentRateCtl()))
        assertNotNull(toMcs5)
        assertEquals(5, ht.currentHtMcsIndex())
        assertEquals("HT MCS5", ht.currentPhyLabel())
        assertEquals(52, ht.currentMbps())
        assertEquals(0x8005, ht.currentRateCtl())

        // Minor 1-2 step HW retry inside HT (MCS5->MCS3) that ACKs does not trigger fallback
        repeat(6) {
            assertEquals(null, ht.onTxStat(Mt7601uTxStatEntry(0, 3, success = true, ackReq = true, wcid = 1, rate = 0x8003)))
        }
        assertEquals(5, ht.currentHtMcsIndex())

        // MCS 5 -> MCS 3 after 6 severe HW-downgraded (>2 MCS steps) HT TX_STAT entries
        repeat(5) {
            assertEquals(null, ht.onTxStat(Mt7601uTxStatEntry(0, 3, success = true, ackReq = true, wcid = 1, rate = 0x8002)))
        }
        val toMcs3 = ht.onTxStat(Mt7601uTxStatEntry(0, 3, success = true, ackReq = true, wcid = 1, rate = 0x8002))
        assertNotNull(toMcs3)
        assertEquals(3, ht.currentHtMcsIndex())
        assertEquals("HT MCS3", ht.currentPhyLabel())
        assertEquals(26, ht.currentMbps())
        assertEquals(0x8003, ht.currentRateCtl())

        // Step up back to MCS 5 after 12 clean ACKs, then use onRetryCount to test retry fallback all the way to OFDM 54
        repeat(12) {
            ht.onTxStat(Mt7601uTxStatEntry(0, 6, success = true, ackReq = true, wcid = 1, rate = ht.currentRateCtl()))
        }
        assertEquals(5, ht.currentHtMcsIndex())
        val retryToMcs3 = ht.onRetryCount(6)
        assertNotNull(retryToMcs3)
        assertEquals(3, ht.currentHtMcsIndex())

        val retryToOfdm = ht.onRetryCount(6)
        assertNotNull(retryToOfdm)
        assertFalse(ht.isUsingHt())
        assertEquals(null, ht.currentHtMcsIndex())
        assertEquals("OFDM", ht.currentPhyLabel())
        assertEquals(54, ht.currentMbps())
        assertEquals(0x4007, ht.currentRateCtl())

        // Direct fallback helper (used on AP HT assoc rejection)
        val htImmediateFallback = Mt7601uSessionFrames.AdaptiveSessionRateController(htEnabled = true)
        assertNotNull(htImmediateFallback.forceFallbackToOfdm("AP rejected HT assoc"))
        assertFalse(htImmediateFallback.isUsingHt())
        assertEquals("OFDM", htImmediateFallback.currentPhyLabel())
        assertEquals(0x4007, htImmediateFallback.currentRateCtl())
    }

    @Test
    fun parseBeaconMpdu_detectsApSupportsHtWhenTag45Present() {
        val bssid = byteArrayOf(0x70, 0x4F, 0x57, 0x55, 0x6E, 0x88.toByte())
        val htIe = Mt7601uWpa2Frames.buildStaHtCapabilitiesIe20Mhz()
        val erpIe = byteArrayOf(Mt7601uWpa2Frames.WLAN_EID_ERP.toByte(), 1, 0x02) // Use_Protection = 1
        val htOpIe = ByteArray(24).apply {
            this[0] = Mt7601uWpa2Frames.WLAN_EID_HT_OP.toByte()
            this[1] = 22
            this[2] = 6
            this[4] = 0x03 // NONHT_MIXED
            this[5] = 0x00
        }
        val rsnIe = Mt7601uWpa2Frames.buildStaRsnIe()
        val ssid = "HT_Router".toByteArray()

        val mpdu = ByteArray(24 + 12 + 2 + ssid.size + rsnIe.size + erpIe.size + htIe.size + htOpIe.size)
        // Frame Control: Mgmt Beacon (0x0080)
        mpdu[0] = 0x80.toByte()
        mpdu[1] = 0x00
        bssid.copyInto(mpdu, destinationOffset = 10)
        bssid.copyInto(mpdu, destinationOffset = 16)
        // CapInfo at body + 10 -> ESS | Privacy (0x0011)
        mpdu[24 + 10] = 0x11
        mpdu[24 + 11] = 0x00
        var pos = 24 + 12
        mpdu[pos++] = Mt7601uWpa2Frames.WLAN_EID_SSID.toByte()
        mpdu[pos++] = ssid.size.toByte()
        ssid.copyInto(mpdu, destinationOffset = pos)
        pos += ssid.size
        rsnIe.copyInto(mpdu, destinationOffset = pos)
        pos += rsnIe.size
        erpIe.copyInto(mpdu, destinationOffset = pos)
        pos += erpIe.size
        htIe.copyInto(mpdu, destinationOffset = pos)
        pos += htIe.size
        htOpIe.copyInto(mpdu, destinationOffset = pos)

        val parsed = Mt7601uWpa2Frames.parseBeaconOrProbeMpdu(
            buffer = mpdu,
            mpduOffset = 0,
            mpduAvail = mpdu.size,
            trueLen = mpdu.size,
            hasL2Pad = false,
            tunedChannel = 6,
            rssiDbm = -45,
        )
        assertNotNull(parsed)
        assertTrue(parsed!!.apSupportsHt)
        assertTrue(parsed.erpUseProtection)
        assertEquals(0x0003, parsed.htOpMode)
        val htSummary = parsed.apHtSummary
        assertNotNull(htSummary)
        assertEquals("20MHz 1x1 no-SGI mcs0=0xFF", htSummary)
        assertEquals("HT_Router", parsed.ssid)
    }

    @Test
    fun vpnPackets_fastLoopHelpersAndBufferPoolWorkCorrectly() {
        assertEquals(1500, Mt7601uVpnPackets.TUN_MTU_1500)

        val pool = Mt7601uVpnPackets.PacketBufferPool(capacity = 4, bufferSize = 2048)
        val b1 = pool.acquire(1500)
        val b2 = pool.acquire(1500)
        assertTrue(b1.size >= 2048 && b2.size >= 2048)
        assertTrue(b1 !== b2)
        pool.release(b1)
        val recycled = pool.acquire(1500)
        assertTrue(b1 === recycled)

        val ipv4 = ByteArray(28)
        ipv4[0] = 0x45
        ipv4[2] = 0x00
        ipv4[3] = 28
        // src 192.168.1.50
        ipv4[12] = 192.toByte(); ipv4[13] = 168.toByte(); ipv4[14] = 1; ipv4[15] = 50
        // dst 8.8.8.8
        ipv4[16] = 8; ipv4[17] = 8; ipv4[18] = 8; ipv4[19] = 8

        assertEquals(28, Mt7601uVpnPackets.inspectTunPacketMeta(ipv4, 28))

        val routerMac = byteArrayOf(0x70, 0x4F, 0x57, 0x55, 0x6E, 0x88.toByte())
        val resolved = Mt7601uVpnPackets.resolveIpv4DestMacFromPacket(
            packet = ipv4,
            ourIpBytes = byteArrayOf(192.toByte(), 168.toByte(), 1, 50),
            subnetMaskBytes = byteArrayOf(-1, -1, -1, 0),
            routerIpBytes = byteArrayOf(192.toByte(), 168.toByte(), 1, 1),
            routerMacBytes = routerMac,
            arpCacheLookup = { null },
        )
        assertTrue(resolved is Mt7601uVpnPackets.DestMacResolution.Resolved)
        assertArrayEquals(routerMac, (resolved as Mt7601uVpnPackets.DestMacResolution.Resolved).macBytes)

        val ipv6 = ByteArray(40).apply { this[0] = 0x60 }
        assertEquals(Mt7601uVpnPackets.META_DROP_IPV6, Mt7601uVpnPackets.inspectTunPacketMeta(ipv6, 40))
    }

    @Test
    fun parseAssocResponse_extractsHtCapAndHtOpIes() {
        val apBssid = byteArrayOf(0x70, 0x4F, 0x57, 0x55, 0x6E, 0x88.toByte())
        val chipMac = byteArrayOf(0x02, 0x11, 0x22, 0x33, 0x44, 0x55)
        val htCapIe = Mt7601uWpa2Frames.buildStaHtCapabilitiesIe20Mhz()
        val htOpIe = ByteArray(24).apply {
            this[0] = Mt7601uWpa2Frames.WLAN_EID_HT_OP.toByte()
            this[1] = 22
            this[2] = 6 // primary channel 6
            this[4] = 0x03 // protection mode NONHT_MIXED
            this[5] = 0x00
        }
        val mpdu = ByteArray(24 + 6 + htCapIe.size + htOpIe.size)
        mpdu[0] = 0x10 // Mgmt AssocResp
        mpdu[1] = 0x00
        chipMac.copyInto(mpdu, destinationOffset = 4)
        apBssid.copyInto(mpdu, destinationOffset = 10)
        apBssid.copyInto(mpdu, destinationOffset = 16)
        // statusCode = 0 at body+2, AID = 0xC003 at body+4
        mpdu[24 + 4] = 0x03
        mpdu[24 + 5] = 0xC0.toByte()
        htCapIe.copyInto(mpdu, destinationOffset = 30)
        htOpIe.copyInto(mpdu, destinationOffset = 30 + htCapIe.size)

        val mpduPadded = (mpdu.size + 3) and 3.inv()
        val rxwiSize = com.example.usb.Mt7601uPassiveScanner.MT_RXWI_SIZE
        val segLen = 4 + rxwiSize + mpduPadded + 4
        val dmaLen = segLen - 8
        val urb = ByteArray(segLen)
        Mt7601uProtocol.writeLe32(urb, 0, dmaLen and 0xFFFF)
        Mt7601uProtocol.writeLe32(urb, 8, (mpdu.size and 0xFFF) shl 16)
        mpdu.copyInto(urb, destinationOffset = 4 + rxwiSize)

        val parsed = Mt7601uWpa2Frames.parseAssocResponseAndOptionalM1Buffer(urb, urb.size, chipMac, apBssid)
        val resp = parsed.assocResponse
        assertNotNull(resp)
        assertEquals(0, resp!!.statusCode)
        assertEquals(3, resp.aid)
        assertTrue(resp.hasHtCapIe)
        assertTrue(resp.hasHtOpIe)
        assertEquals(0x0003, resp.htOpMode)
    }

    @Test
    fun adaptiveSessionRateController_detectsHwLegacyFallbackTracksPerRateStatsAndRecoversToHt() {
        val rc = Mt7601uSessionFrames.AdaptiveSessionRateController(htEnabled = true)
        assertEquals("0x8007", rc.currentRateCtlHex())
        assertEquals(8, rc.currentPktId())
        assertEquals("none", rc.currentFallbackReason())

        // Stale OFDM pktId (9..15) must be ignored when strictPktIdMatch=true while in HT mode
        repeat(6) {
            rc.onTxStat(
                Mt7601uTxStatEntry(0, 15, success = false, ackReq = true, wcid = 1, rate = 0x4007),
                strictPktIdMatch = true,
            )
        }
        assertTrue(rc.isUsingHt())
        assertEquals(7, rc.currentHtMcsIndex())

        // Simulate HW dropping all the way to OFDM 54 (0x4007) despite HT TXWI:
        // Requires 6 failures per step: MCS7->MCS5 (6), MCS5->MCS3 (6), MCS3->OFDM (6)
        repeat(18) {
            rc.onTxStat(
                Mt7601uTxStatEntry(0, rc.currentPktId(), success = true, ackReq = true, wcid = 1, rate = 0x4007),
                strictPktIdMatch = true,
            )
        }
        // Also record 1 explicit ACK failure at OFDM 54
        rc.onTxStat(
            Mt7601uTxStatEntry(0, rc.currentPktId(), success = false, ackReq = true, wcid = 1, rate = 0x4007),
            strictPktIdMatch = true,
        )
        assertFalse(rc.isUsingHt())
        assertEquals("0x4007", rc.currentRateCtlHex())
        assertEquals(15, rc.currentPktId())
        assertEquals("MCS3 hw rate fell back to legacy", rc.currentFallbackReason())
        assertTrue(rc.formatPerRateStatsSummary().contains("OFDM 54: 18 ok / 1 fail"))

        // Clean OFDM 54 ACKs recover back to HT MCS5 (0x8005)
        repeat(Mt7601uSessionFrames.AdaptiveSessionRateController.HT_RECOVERY_INITIAL_STREAK) {
            rc.onTxStat(
                Mt7601uTxStatEntry(0, rc.currentPktId(), success = true, ackReq = true, wcid = 1, rate = 0x4007),
                strictPktIdMatch = true,
            )
        }
        assertTrue(rc.isUsingHt())
        assertEquals(5, rc.currentHtMcsIndex())
        assertEquals("0x8005", rc.currentRateCtlHex())
        assertEquals(6, rc.currentPktId())
        assertTrue(rc.perRateStatsSnapshot().containsKey("OFDM 54"))
    }

    @Test
    fun speedDebugController_preservesLastPacketsPerTransferAcrossIdleWindow() {
        SpeedDebugController.recordTxTransferMetrics(durationNs = 500_000L, packetCount = 4)
        val activeSnap = SpeedDebugController.tickMbpsWindow(nowMs = 1_000L)
        assertEquals(4.0, activeSnap.txPacketsPerTransferAvg, 0.01)

        val idleSnap = SpeedDebugController.tickMbpsWindow(nowMs = 2_000L)
        assertEquals(4.0, idleSnap.txPacketsPerTransferAvg, 0.01)
    }

    @Test
    fun computeHtProtectionRegisters_matchesLinuxDriverNonHtMixedProtection() {
        val regs = Mt7601uSessionFrames.computeHtProtectionRegisters(legacyProt = false, htOpMode = 0x0003)
        assertEquals(6, regs.size)
        // MM20 (idx 2) and GF20 (idx 4) should have RTS/CTS bit (BIT 16) set under NONHT_MIXED
        assertTrue((regs[2] and (1 shl 16)) != 0)
        assertTrue((regs[4] and (1 shl 16)) != 0)
    }

    @Test
    fun parseSessionRxBuffer_extractsLiveApRssiFromBeacon() {
        val apBssid = byteArrayOf(0x70, 0x4F, 0x57, 0x55, 0x6E, 0x88.toByte())
        val chipMac = byteArrayOf(0x02, 0x11, 0x22, 0x33, 0x44, 0x55)
        val mpdu = ByteArray(40)
        mpdu[0] = 0x80.toByte() // Mgmt Beacon
        mpdu[1] = 0x00
        apBssid.copyInto(mpdu, destinationOffset = 10)
        apBssid.copyInto(mpdu, destinationOffset = 16)

        val mpduPadded = (mpdu.size + 3) and 3.inv()
        val rxwiSize = com.example.usb.Mt7601uPassiveScanner.MT_RXWI_SIZE
        val segLen = 4 + rxwiSize + mpduPadded + 4
        val dmaLen = segLen - 8
        val urb = ByteArray(segLen)
        Mt7601uProtocol.writeLe32(urb, 0, dmaLen and 0xFFFF)
        Mt7601uProtocol.writeLe32(urb, 8, (mpdu.size and 0xFFF) shl 16)
        // Populate RXWI rate/gain bytes at rxwiOffset (4) + 10, 17, 18
        urb[4 + 10] = 0x07
        urb[4 + 11] = 0x80.toByte() // HT PHY rate word
        urb[4 + 17] = 0x10 // ant
        urb[4 + 18] = 0x20 // gain
        mpdu.copyInto(urb, destinationOffset = 4 + rxwiSize)

        val res = Mt7601uSessionFrames.parseSessionRxBuffer(
            buffer = urb,
            length = urb.size,
            chipMac = chipMac,
            apBssid = apBssid,
            ourIpBytes = null,
            lnaGain = 30,
            rssiOffset0 = -2,
        )
        assertEquals(1, res.apBeaconCount)
        assertNotNull(res.latestApRssiDbm)
    }
}
