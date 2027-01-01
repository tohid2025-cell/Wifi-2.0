package com.example

import com.example.usb.LogEntry
import com.example.usb.LogLevel
import com.example.usb.Mt7601uChannelFrameCount
import com.example.usb.Mt7601uPassiveScanNetwork
import com.example.usb.Mt7601uPassiveScanResult
import com.example.usb.Mt7601uPassiveScanner
import com.example.usb.Mt7601uProtocol
import com.example.usb.RunAllState
import com.example.usb.StepLogFormatter
import com.example.usb.StepRunStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class Mt7601uPassiveScannerTest {

    @Test
    fun `linux mt7601u constants match mainline headers`() {
        // regs.h + main.c + init.c: MT_MAC_STATUS is 0x1200 (distinct from MT_BBP_CSR_CFG 0x101C)
        assertEquals(0x1200, Mt7601uPassiveScanner.MT_MAC_STATUS)
        assertNotEquals(0x101C, Mt7601uPassiveScanner.MT_MAC_STATUS)
        assertEquals(0x00000008, Mt7601uPassiveScanner.MT_MAC_SYS_CTRL_ENABLE_RX)
        assertEquals(0x00017F93, Mt7601uPassiveScanner.RX_FILTER_PASSIVE_SCAN)
        assertEquals(0x001F0000, Mt7601uPassiveScanner.MT_BEACON_TIME_CFG_STOP_MASK)
        assertEquals(32768, Mt7601uPassiveScanner.MT_RX_URB_SIZE)
        assertEquals(28, Mt7601uPassiveScanner.MT_RXWI_SIZE)
        assertEquals(40, Mt7601uPassiveScanner.MT_RX_MIN_SEG_LEN)
        assertEquals(12, Mt7601uPassiveScanner.CMD_RANDOM_WRITE)
        assertEquals(0x80000000.toInt(), Mt7601uPassiveScanner.MT_MCU_MEMMAP_RF)
        assertEquals((1..13).toList(), Mt7601uPassiveScanner.SCAN_CHANNELS)
        assertTrue(Mt7601uPassiveScanner.CHANNEL_DWELL_MS >= 250L)
        assertEquals((1..13).toList(), com.example.usb.Mt7601uOpenAuthenticator.SCAN_CHANNELS)
        assertEquals((1..13).toList(), com.example.usb.Mt7601uWpa2Authenticator.SCAN_CHANNELS)
        assertEquals((1..13).toList(), com.example.usb.Mt7601uWpa2Connector.SCAN_CHANNELS)
    }

    @Test
    fun `buildUsbDmaConfigValue sets RX_BULK_AGG_EN only for 512B high-speed EP`() {
        val hsCfg = Mt7601uPassiveScanner.buildUsbDmaConfigValue(512)
        // UDMA_RX_AGG_TO = 0x80, UDMA_RX_AGG_LMT = 28 (0x1C << 8 = 0x1C00),
        // RX_BULK_EN (bit22) + TX_BULK_EN (bit23) + RX_BULK_AGG_EN (bit21) = 0x00E00000
        assertEquals(0x00E01C80, hsCfg)

        val fsCfg = Mt7601uPassiveScanner.buildUsbDmaConfigValue(64)
        assertEquals(0x00C01C80, fsCfg)
    }

    @Test
    fun `FREQ_PLAN and buildRandomWriteRfPayload use MT_MCU_MEMMAP_RF`() {
        assertEquals(
            listOf(17 to 0x99, 18 to 0x99, 19 to 0x09, 20 to 0x50),
            Mt7601uPassiveScanner.buildFreqPlanRfPairs(1),
        )
        assertEquals(
            listOf(17 to 0xEC, 18 to 0xEE, 19 to 0x08, 20 to 0x51),
            Mt7601uPassiveScanner.buildFreqPlanRfPairs(6),
        )
        assertEquals(
            listOf(17 to 0x46, 18 to 0x44, 19 to 0x08, 20 to 0x52),
            Mt7601uPassiveScanner.buildFreqPlanRfPairs(11),
        )

        val payload = Mt7601uPassiveScanner.buildRandomWriteRfPayload(
            Mt7601uPassiveScanner.buildFreqPlanRfPairs(6),
        )
        assertEquals(32, payload.size)
        assertEquals(0x80000011.toInt(), Mt7601uProtocol.decodeLe32(payload, 0))
        assertEquals(0xEC, Mt7601uProtocol.decodeLe32(payload, 4))
        assertEquals(0x80000014.toInt(), Mt7601uProtocol.decodeLe32(payload, 24))
        assertEquals(0x51, Mt7601uProtocol.decodeLe32(payload, 28))
    }

    @Test
    fun `calculateRssi matches Linux phy_get_rssi formula`() {
        // bw20 (rate=0), main LNA (ant=0), lna_id=2 -> index 1 => LNA_GAIN_TABLE[0][0][1] = 15
        // gainVal = 20, lnaGain = 10, rssiOffset0 = 2
        // rssi = 8 - 15 - 20 - 10 - 2 = -39 dBm
        val gainByte = (2 shl 6) or 20
        val rssi = Mt7601uPassiveScanner.calculateRssi(
            rate = 0,
            antByte = 0,
            gainByte = gainByte,
            lnaGain = 10,
            rssiOffset0 = 2,
        )
        assertEquals(-39, rssi)
    }

    @Test
    fun `parseRxBuffer decodes 28B rxwi with L2PAD and multi-segment Beacons`() {
        val seg1 = buildBeaconRxSegment(
            ssid = "CoffeeWiFi",
            bssid = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0x11, 0x22, 0x33),
            dsChannel = 6,
            hasL2Pad = true,
            gainByte = (2 shl 6) or 25,
            crcError = false,
            frameSubtype = 8,
        )
        val seg2 = buildBeaconRxSegment(
            ssid = "", // hidden SSID
            bssid = byteArrayOf(0xDE.toByte(), 0xAD.toByte(), 0xBE.toByte(), 0xEF.toByte(), 0x00, 0x01),
            dsChannel = null, // fallback to tunedChannel
            hasL2Pad = false,
            gainByte = (1 shl 6) or 40,
            crcError = false,
            frameSubtype = 8,
        )
        val seg3CrcErr = buildBeaconRxSegment(
            ssid = "BadCrcAp",
            bssid = byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05, 0x06),
            dsChannel = 1,
            hasL2Pad = true,
            gainByte = 20,
            crcError = true,
            frameSubtype = 8,
        )

        val urb = seg1 + seg2 + seg3CrcErr
        val parsed = Mt7601uPassiveScanner.parseRxBuffer(
            buffer = urb,
            length = urb.size,
            tunedChannel = 11,
            lnaGain = 10,
            rssiOffset0 = 0,
        )

        assertEquals(3, parsed.framesInUrb)
        assertEquals(2, parsed.beacons.size)
        assertNotNull(parsed.firstFrameSample64)

        val b1 = parsed.beacons[0]
        assertEquals("CoffeeWiFi", b1.ssid)
        assertEquals("AA:BB:CC:11:22:33", b1.bssid)
        assertEquals(6, b1.channel)
        assertEquals(8 - 15 - 25 - 10, b1.rssiDbm)

        val b2 = parsed.beacons[1]
        assertEquals("<hidden>", b2.ssid)
        assertEquals("DE:AD:BE:EF:00:01", b2.bssid)
        assertEquals(11, b2.channel)
    }

    @Test
    fun `parseRxBuffer captures 64B hex dump when non-beacon frames arrive`() {
        val probeReq = buildBeaconRxSegment(
            ssid = "ClientProbe",
            bssid = byteArrayOf(0x11, 0x22, 0x33, 0x44, 0x55, 0x66),
            dsChannel = 1,
            hasL2Pad = false,
            gainByte = 30,
            crcError = false,
            frameSubtype = 4, // Probe Request, NOT Beacon
        )
        val parsed = Mt7601uPassiveScanner.parseRxBuffer(
            buffer = probeReq,
            length = probeReq.size,
            tunedChannel = 1,
            lnaGain = 10,
            rssiOffset0 = 0,
        )

        assertEquals(1, parsed.framesInUrb)
        assertEquals(0, parsed.beacons.size)
        val hex64 = parsed.firstFrameSample64
        assertNotNull(hex64)
        assertEquals(64, hex64!!.split(" ").size)
    }

    @Test
    fun `deduplicateNetworks keeps strongest RSSI and sums beacon counts`() {
        val deduped = Mt7601uPassiveScanner.deduplicateNetworks(
            listOf(
                Mt7601uPassiveScanNetwork("<hidden>", "AA:BB:CC:00:00:01", 1, -68, 1),
                Mt7601uPassiveScanNetwork("HomeNet", "AA:BB:CC:00:00:01", 1, -52, 1),
                Mt7601uPassiveScanNetwork("NeighborNet", "11:22:33:44:55:66", 11, -60, 1),
            ),
        )

        assertEquals(2, deduped.size)
        assertEquals("HomeNet", deduped[0].ssid)
        assertEquals(-52, deduped[0].rssiDbm)
        assertEquals(2, deduped[0].beaconCount)
        assertEquals("HomeNet | AA:BB:CC:00:00:01 | ch 1 | -52 dBm", deduped[0].formattedLine())
        assertEquals("NeighborNet", deduped[1].ssid)
    }

    @Test
    fun `StepLogFormatter buildCopySummaryText includes Step 12 network list`() {
        val (title, detail) = StepLogFormatter.formatFiveLineStepSummary(
            step = 12,
            passed = true,
            keyLine2 = "Channels=1,6,11 | Frames=14 | Beacons=9",
            keyLine3 = "Networks=2 | ch1=4f ch6=6f ch11=4f",
            statusLine4 = "MAC_SYS_CTRL=0x00000000 | RX_FILTR=0x00017F93 | BBP_R0=0x76",
            errorCode = "NONE",
        )
        val logs = listOf(
            LogEntry(1L, "12:00:00", LogLevel.STEP, "Step 12: Passive Scan (RX-only)"),
            LogEntry(2L, "12:00:01", LogLevel.SUCCESS, title, detail),
        )
        val scanResult = Mt7601uPassiveScanResult(
            channelsScanned = listOf(1, 6, 11),
            channelStats = listOf(
                Mt7601uChannelFrameCount(1, 4, 4, 300),
                Mt7601uChannelFrameCount(6, 6, 5, 300),
                Mt7601uChannelFrameCount(11, 4, 0, 300),
            ),
            totalFrames = 14,
            totalBeacons = 9,
            networks = listOf(
                Mt7601uPassiveScanNetwork("OfficeAP", "AA:BB:CC:DD:EE:FF", 6, -48, 5),
                Mt7601uPassiveScanNetwork("<hidden>", "11:22:33:44:55:66", 1, -71, 4),
            ),
            firstFrameHex64 = null,
            elapsedMs = 950L,
            macSysCtrlFinal = 0,
            rxFilterValue = Mt7601uPassiveScanner.RX_FILTER_PASSIVE_SCAN,
            bbpVersionByte = 0x76,
            summaryHeadline = "Step 12 PASS: 2 network(s) (14 frames)",
        )
        val summaryText = StepLogFormatter.buildCopySummaryText(
            logs = logs,
            runAllState = RunAllState(
                stepStatuses = List(12) { StepRunStatus.PASS },
                completed = true,
                allPassed = true,
            ),
            passiveScanResult = scanResult,
        )

        assertTrue(summaryText.contains("=== STEP 12 SUMMARY: PASS ==="))
        assertTrue(summaryText.contains("Networks (2):"))
        assertTrue(summaryText.contains("OfficeAP | AA:BB:CC:DD:EE:FF | ch 6 | -48 dBm"))
        assertTrue(summaryText.contains("<hidden> | 11:22:33:44:55:66 | ch 1 | -71 dBm"))
    }

    @Test
    fun `nextMcuSeq wraps 1 to 15 and never returns 0`() {
        assertEquals(1, Mt7601uPassiveScanner.nextMcuSeq(0))
        assertEquals(2, Mt7601uPassiveScanner.nextMcuSeq(1))
        assertEquals(15, Mt7601uPassiveScanner.nextMcuSeq(14))
        assertEquals(1, Mt7601uPassiveScanner.nextMcuSeq(15))
        var seq = 0
        val seen = mutableListOf<Int>()
        repeat(32) {
            seq = Mt7601uPassiveScanner.nextMcuSeq(seq)
            seen += seq
            assertTrue("MCU seq must never be 0", seq in 1..15)
        }
        assertEquals((1..15).toList() + (1..15).toList() + listOf(1, 2), seen)
    }

    @Test
    fun `StepLogFormatter buildCopySummaryText includes partial networks when Step 12 fails`() {
        val (title, detail) = StepLogFormatter.formatFiveLineStepSummary(
            step = 12,
            passed = false,
            keyLine2 = "Channels=1,6,11 | Frames=6 | Beacons=6",
            keyLine3 = "Networks=2 | Timed out waiting for CMD_DONE",
            statusLine4 = "MAC_SYS_CTRL=0x00000000 | RX_FILTR=0x00017F93 | BBP_R0=0x76",
            errorCode = "MCU_TIMEOUT(BBP_GAIN(ch11))",
        )
        val logs = listOf(
            LogEntry(1L, "12:00:00", LogLevel.STEP, "Step 12: Passive Scan (RX-only)"),
            LogEntry(2L, "12:00:02", LogLevel.ERROR, title, detail),
        )
        val partialScanResult = Mt7601uPassiveScanResult(
            channelsScanned = listOf(1, 6),
            channelStats = listOf(
                Mt7601uChannelFrameCount(1, 3, 3, 300),
                Mt7601uChannelFrameCount(6, 3, 3, 300),
            ),
            totalFrames = 6,
            totalBeacons = 6,
            networks = listOf(
                Mt7601uPassiveScanNetwork("HomeWifi", "AA:BB:CC:11:22:33", 1, -44, 3),
                Mt7601uPassiveScanNetwork("CafeNet", "11:22:33:44:55:66", 6, -63, 3),
            ),
            firstFrameHex64 = null,
            elapsedMs = 2100L,
            macSysCtrlFinal = 0,
            rxFilterValue = Mt7601uPassiveScanner.RX_FILTER_PASSIVE_SCAN,
            bbpVersionByte = 0x76,
            summaryHeadline = "Passive Scan FAIL (BBP_GAIN(ch11)): 2 network(s), 6 frame(s) found before failure",
            failed = true,
            failureReason = "BBP_GAIN(ch11): Timed out waiting for CMD_DONE after 1 retry",
        )

        // Standalone Step 12 failure (RunAllState idle)
        val standaloneSummary = StepLogFormatter.buildCopySummaryText(
            logs = logs,
            runAllState = RunAllState(),
            passiveScanResult = partialScanResult,
        )
        assertTrue(standaloneSummary.contains("=== STEP 12 SUMMARY: FAIL ==="))
        assertTrue(standaloneSummary.contains("Networks found before failure (2):"))
        assertTrue(standaloneSummary.contains("HomeWifi | AA:BB:CC:11:22:33 | ch 1 | -44 dBm"))
        assertTrue(standaloneSummary.contains("CafeNet | 11:22:33:44:55:66 | ch 6 | -63 dBm"))

        // Run All failure at Step 12
        val runAllFailSummary = StepLogFormatter.buildCopySummaryText(
            logs = logs,
            runAllState = RunAllState(
                stepStatuses = List(11) { StepRunStatus.PASS } + listOf(StepRunStatus.FAIL),
                completed = true,
                allPassed = false,
                failedStep = 12,
                failedStepName = "Passive Scan",
                failedSummary5Lines = "Timed out waiting for CMD_DONE",
            ),
            passiveScanResult = partialScanResult,
        )
        assertTrue(runAllFailSummary.contains("Networks found before failure (2):"))
        assertTrue(runAllFailSummary.contains("HomeWifi | AA:BB:CC:11:22:33 | ch 1 | -44 dBm"))
    }

    @Test
    fun `parseBeaconFrame attributes adjacent-channel beacon using Tag 3 or Tag 61 primary channel`() {
        // Beacon carrying HT Operation Tag 61 (primary channel 9) without Tag 3 DS Params,
        // heard while radio was tuned to adjacent channel 8 -> must attribute to channel 9.
        val htOnlySeg = buildBeaconRxSegment(
            ssid = "HtPrimaryCh9",
            bssid = byteArrayOf(0x02, 0x11, 0x22, 0x33, 0x44, 0x55),
            dsChannel = null,
            htOpPrimaryChannel = 9,
            hasL2Pad = true,
            gainByte = 20,
            crcError = false,
            frameSubtype = 8,
        )
        val parsedHt = Mt7601uPassiveScanner.parseRxBuffer(
            buffer = htOnlySeg,
            length = htOnlySeg.size,
            tunedChannel = 8,
            lnaGain = 10,
            rssiOffset0 = 0,
        )
        assertEquals(1, parsedHt.beacons.size)
        assertEquals(9, parsedHt.beacons[0].channel)

        // Same check in Mt7601uWpa2Frames discovery parser (Tag 61 ch 13 while tuned to ch 12)
        val wpa2HtSeg = buildBeaconRxSegment(
            ssid = "Wpa2Ch13",
            bssid = byteArrayOf(0x02, 0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte(), 0x13),
            dsChannel = null,
            htOpPrimaryChannel = 13,
            hasL2Pad = true,
            gainByte = 20,
            crcError = false,
            frameSubtype = 8,
        )
        val parsedWpa2 = com.example.usb.Mt7601uWpa2Frames.parseBeaconOrProbeBufferForWpa2Target(
            buffer = wpa2HtSeg,
            length = wpa2HtSeg.size,
            targetSsid = "Wpa2Ch13",
            tunedChannel = 12,
            lnaGain = 10,
            rssiOffset0 = 0,
        )
        assertEquals(1, parsedWpa2.candidates.size)
        assertEquals(13, parsedWpa2.candidates[0].channel)
    }

    private fun buildBeaconRxSegment(
        ssid: String,
        bssid: ByteArray,
        dsChannel: Int?,
        hasL2Pad: Boolean,
        gainByte: Int,
        crcError: Boolean,
        frameSubtype: Int,
        htOpPrimaryChannel: Int? = null,
    ): ByteArray {
        val body = ByteArrayOutputStream().apply {
            // Fixed 12B beacon header (timestamp, interval, capability)
            write(ByteArray(12))
            // SSID IE (tag 0)
            val ssidBytes = ssid.toByteArray(Charsets.UTF_8)
            write(0)
            write(ssidBytes.size)
            write(ssidBytes)
            // DS Parameter Set IE (tag 3) if requested
            if (dsChannel != null) {
                write(3)
                write(1)
                write(dsChannel)
            }
            // HT Operation IE (tag 61, 22 bytes; byte 0 = primary channel) if requested
            if (htOpPrimaryChannel != null) {
                write(61)
                write(22)
                write(htOpPrimaryChannel)
                write(ByteArray(21))
            }
        }.toByteArray()

        val hdrLen = 24
        val padLen = if (hasL2Pad) 2 else 0
        val trueLen = hdrLen + body.size
        val unpaddedMpduTotal = hdrLen + padLen + body.size
        val mpduAligned = (unpaddedMpduTotal + 3) and 3.inv()
        val dmaLen = Mt7601uPassiveScanner.MT_RXWI_SIZE + mpduAligned + Mt7601uPassiveScanner.MT_FCE_INFO_LEN
        val segLen = Mt7601uPassiveScanner.MT_DMA_HDRS + dmaLen

        val out = ByteArray(segLen)
        // [0..3] DMA_HDR: bytes [0..1] = dmaLen LE
        Mt7601uProtocol.writeLe32(out, 0, dmaLen and 0xFFFF)

        // [4..31] rxwi (28B)
        val rxwiOff = Mt7601uPassiveScanner.MT_DMA_HDR_LEN
        var rxinfo = 0
        if (crcError) rxinfo = rxinfo or Mt7601uPassiveScanner.MT_RXINFO_CRCERR
        if (hasL2Pad) rxinfo = rxinfo or Mt7601uPassiveScanner.MT_RXINFO_L2PAD
        Mt7601uProtocol.writeLe32(out, rxwiOff + 0, rxinfo)
        val ctl = (trueLen and Mt7601uPassiveScanner.MT_RXWI_CTL_MPDU_LEN_MASK) shl Mt7601uPassiveScanner.MT_RXWI_CTL_MPDU_LEN_SHIFT
        Mt7601uProtocol.writeLe32(out, rxwiOff + 4, ctl)
        // rate = 0 (BW20) at rxwiOff + 10..11, ant = 0 at rxwiOff + 17
        out[rxwiOff + 18] = gainByte.toByte()

        // [32..] 802.11 MAC header (24B)
        val mpduOff = rxwiOff + Mt7601uPassiveScanner.MT_RXWI_SIZE
        val fc = (frameSubtype and 0x0F) shl 4
        out[mpduOff] = (fc and 0xFF).toByte()
        out[mpduOff + 1] = ((fc ushr 8) and 0xFF).toByte()
        bssid.copyInto(out, destinationOffset = mpduOff + 16)

        // Optional 2B L2PAD then body
        body.copyInto(out, destinationOffset = mpduOff + hdrLen + padLen)

        // FCE_INFO at end of segment: pkt_type = 0 (DMA_PACKET)
        Mt7601uProtocol.writeLe32(out, segLen - Mt7601uPassiveScanner.MT_FCE_INFO_LEN, 0)
        return out
    }

    @Test
    fun `isMacVerifyFailureDueToDetach treats unplugged device or ENODEV as non-fatal warning`() {
        assertTrue(Mt7601uPassiveScanner.isMacVerifyFailureDueToDetach(deviceStillAttached = false, errorDetail = "controlTransfer IN failed"))
        assertTrue(Mt7601uPassiveScanner.isMacVerifyFailureDueToDetach(deviceStillAttached = true, errorDetail = "ENODEV: no such device"))
        assertTrue(Mt7601uPassiveScanner.isMacVerifyFailureDueToDetach(deviceStillAttached = true, errorDetail = "USB detached during cleanup"))
        assertFalse(Mt7601uPassiveScanner.isMacVerifyFailureDueToDetach(deviceStillAttached = true, errorDetail = "MAC_SYS_CTRL=0x0000000C != 0"))

        val warnResult = Mt7601uPassiveScanResult(
            channelsScanned = listOf(1, 6, 11),
            channelStats = emptyList(),
            totalFrames = 5,
            totalBeacons = 2,
            networks = emptyList(),
            firstFrameHex64 = null,
            elapsedMs = 400L,
            macSysCtrlFinal = -1,
            rxFilterValue = Mt7601uPassiveScanner.RX_FILTER_PASSIVE_SCAN,
            bbpVersionByte = 0x76,
            summaryHeadline = "Step 12 PASS with warning",
            failed = false,
            detachWarning = "Warning: MAC_SYS_CTRL cleanup skipped because USB dongle detached",
        )
        assertFalse(warnResult.failed)
        assertNotNull(warnResult.detachWarning)
        assertNull(warnResult.failureReason)
    }
}
