package com.example

import com.example.usb.LogEntry
import com.example.usb.LogLevel
import com.example.usb.Mt7601uActiveScanChannelStat
import com.example.usb.Mt7601uActiveScanResponder
import com.example.usb.Mt7601uActiveScanResult
import com.example.usb.Mt7601uActiveScanner
import com.example.usb.Mt7601uEepromReader
import com.example.usb.Mt7601uPassiveScanner
import com.example.usb.Mt7601uProtocol
import com.example.usb.RunAllState
import com.example.usb.StepLogFormatter
import com.example.usb.StepRunStatus
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class Mt7601uActiveScannerTest {

    private val chipMac = byteArrayOf(0x00, 0x0C, 0x43, 0x12, 0x34, 0x56)

    @Test
    fun `linux mt7601u active scan constants match mainline headers`() {
        assertEquals(0x101C, com.example.usb.Mt7601uBbpInitializer.MT_BBP_CSR_CFG)
        assertEquals(0x1200, Mt7601uActiveScanner.MT_MAC_STATUS)
        assertNotEquals(0x101C, Mt7601uActiveScanner.MT_MAC_STATUS)
        assertEquals(0x00000004, Mt7601uActiveScanner.MT_MAC_SYS_CTRL_ENABLE_TX)
        assertEquals(0x00000008, Mt7601uActiveScanner.MT_MAC_SYS_CTRL_ENABLE_RX)
        assertEquals(0x0000000C, Mt7601uActiveScanner.MT_MAC_SYS_CTRL_ENABLE_TX_RX)
        assertEquals(0x13B0, Mt7601uActiveScanner.MT_TX_ALC_CFG_0)
        assertEquals(0x1314, Mt7601uActiveScanner.MT_TX_PWR_CFG_0)
        assertEquals(0x1404, Mt7601uActiveScanner.MT_AUTO_RSP_CFG)
        assertEquals(0x00000013, Mt7601uActiveScanner.MT_AUTO_RSP_CFG_DEFAULT)
        assertEquals(0x1718, Mt7601uActiveScanner.MT_TX_STAT_FIFO)
        assertEquals(4, Mt7601uActiveScanner.MT_EP_OUT_AC_VO_IDX)
        assertTrue(Mt7601uActiveScanner.MAX_PROBES_PER_CHANNEL >= 2)
        assertEquals(
            Mt7601uActiveScanner.SCAN_CHANNELS.size * Mt7601uActiveScanner.MAX_PROBES_PER_CHANNEL,
            Mt7601uActiveScanner.MAX_PROBES_TOTAL,
        )
        assertEquals((1..13).toList(), Mt7601uActiveScanner.SCAN_CHANNELS)
        assertEquals((1..13).toList(), Mt7601uPassiveScanner.SCAN_CHANNELS)
        assertTrue(Mt7601uActiveScanner.MAX_STEP13_BUDGET_MS >= 15_000L)
        assertTrue(Mt7601uPassiveScanner.MAX_STEP12_BUDGET_MS >= 15_000L)
        assertTrue(Mt7601uActiveScanner.CHANNEL_DWELL_MS >= 120L)
    }

    @Test
    fun `selectBulkOutEndpoints preserves descriptor order and picks out_eps 4 AC_VO`() {
        // usb_h + usb_c: [INBAND_CMD=0x08, AC_BK=0x04, AC_BE=0x05, AC_VI=0x06, AC_VO=0x07, HCCA=0x09]
        val mockEps = listOf(
            "IN:0x84",
            "IN:0x85",
            "OUT:0x08",
            "OUT:0x04",
            "OUT:0x05",
            "OUT:0x06",
            "OUT:0x07",
            "OUT:0x09",
        )
        val bulkOuts = Mt7601uActiveScanner.selectBulkOutEndpoints(mockEps) { it.startsWith("OUT:") }
        assertEquals(6, bulkOuts.size)
        assertEquals("OUT:0x08", bulkOuts[0])
        assertEquals("OUT:0x07", bulkOuts[Mt7601uActiveScanner.MT_EP_OUT_AC_VO_IDX])
    }

    @Test
    fun `buildProbeRequestMpdu and buildTxPacket produce exact 60B TX frame with TXINFO and TXWI`() {
        val mpdu = Mt7601uActiveScanner.buildProbeRequestMpdu(chipMac)
        assertEquals(32, mpdu.size)
        // Frame control = 0x0040 (Mgmt / Probe Request)
        assertEquals(0x40, mpdu[0].toInt() and 0xFF)
        assertEquals(0x00, mpdu[1].toInt() and 0xFF)
        // Addr1 (DA) = broadcast
        for (i in 4..9) assertEquals(0xFF, mpdu[i].toInt() and 0xFF)
        // Addr2 (SA) = chipMac
        assertArrayEquals(chipMac, mpdu.copyOfRange(10, 16))
        // Addr3 (BSSID) = broadcast
        for (i in 16..21) assertEquals(0xFF, mpdu[i].toInt() and 0xFF)
        // Wildcard SSID IE (0x00, 0x00)
        assertEquals(0x00, mpdu[24].toInt() and 0xFF)
        assertEquals(0x00, mpdu[25].toInt() and 0xFF)
        // Supported Rates IE (0x01, 0x04, 0x82, 0x84, 0x8B, 0x96)
        assertEquals(0x01, mpdu[26].toInt() and 0xFF)
        assertEquals(0x04, mpdu[27].toInt() and 0xFF)
        assertEquals(0x82, mpdu[28].toInt() and 0xFF)
        assertEquals(0x96, mpdu[31].toInt() and 0xFF)

        val pkt = Mt7601uActiveScanner.buildTxPacket(mpdu)
        // 4B TXINFO + 20B TXWI + 32B MPDU + 4B zero trailer = 60B
        assertEquals(60, pkt.size)
        // TXINFO = 0x05080034 (len=52, 80211, WIV, QSEL=EDCA=2, D_PORT=0, TYPE=0)
        assertEquals(0x05080034, Mt7601uProtocol.decodeLe32(pkt, 0))
        // TXWI: flags=0, rate_ctl=0 (CCK 1M), ack_ctl=0x02 (NSEQ only), wcid=0xFF, len_ctl=0x1020
        assertEquals(0x0000, Mt7601uProtocol.decodeLe16(pkt, 4))
        assertEquals(0x0000, Mt7601uProtocol.decodeLe16(pkt, 6))
        assertEquals(0x02, pkt[8].toInt() and 0xFF)
        assertEquals(0xFF, pkt[9].toInt() and 0xFF)
        assertEquals(0x1020, Mt7601uProtocol.decodeLe16(pkt, 10))
        // MPDU starts at byte 24 (no hdr pad for 24B mgmt hdr)
        assertArrayEquals(mpdu, pkt.copyOfRange(24, 56))
        // Trailing 4 zero bytes per mt7601u_dma_skb_wrap_pkt()
        assertEquals(0, Mt7601uProtocol.decodeLe32(pkt, 56))
    }

    @Test
    fun `validateAndComputeTxPower computes ALC_OFF and TSSI powers capped by LIMIT_0`() {
        val eeAlcOff = buildValidEeprom(tssiEnabled = false, chanPwr = 18, tssiTarget = 0)
        // LIMIT_0 = 14 (0x0E at bits 16..21)
        val alcReg = 14 shl Mt7601uActiveScanner.MT_TX_ALC_CFG_0_LIMIT_0_SHIFT
        val outcomeOff = Mt7601uActiveScanner.validateAndComputeTxPower(eeAlcOff, alcReg)
        assertNull(outcomeOff.errorReason)
        val cfgOff = outcomeOff.config!!
        assertFalse(cfgOff.hasTssi)
        assertEquals(14, cfgOff.maxPwrLimit0)
        // 18 > maxPwr(14), so Linux falls back to MT7601U_DEFAULT_TX_POWER (6)
        assertEquals(Mt7601uActiveScanner.MT7601U_DEFAULT_TX_POWER, cfgOff.chanPwr[0])
        assertEquals(Mt7601uActiveScanner.MT7601U_DEFAULT_TX_POWER, cfgOff.chanPwr[5])

        val eeInBounds = buildValidEeprom(tssiEnabled = false, chanPwr = 11, tssiTarget = 0)
        val cfgInBounds = Mt7601uActiveScanner.validateAndComputeTxPower(eeInBounds, alcReg).config!!
        assertEquals(11, cfgInBounds.chanPwr[0])
        assertEquals(11, cfgInBounds.chanPwr[10])

        val eeTssi = buildValidEeprom(tssiEnabled = true, chanPwr = 0, tssiTarget = 22)
        val outcomeTssi = Mt7601uActiveScanner.validateAndComputeTxPower(eeTssi, alcReg)
        assertNull(outcomeTssi.errorReason)
        val cfgTssi = outcomeTssi.config!!
        assertTrue(cfgTssi.hasTssi)
        // 22 bounded to maxPwrLimit0 (14)
        assertEquals(14, cfgTssi.chanPwr[0])
        assertEquals(14, cfgTssi.chanPwr[10])
    }

    @Test
    fun `validateAndComputeTxPower rejects unreadable or all-FF EEPROM before TX`() {
        val alcReg = 16 shl Mt7601uActiveScanner.MT_TX_ALC_CFG_0_LIMIT_0_SHIFT

        // All-0xFF EEPROM
        val allFf = ByteArray(Mt7601uEepromReader.MT7601U_EEPROM_SIZE) { 0xFF.toByte() }
        val resAllFf = Mt7601uActiveScanner.validateAndComputeTxPower(allFf, alcReg)
        assertNull(resAllFf.config)
        assertNotNull(resAllFf.errorReason)

        // Zero LIMIT_0 in MT_TX_ALC_CFG_0
        val validEe = buildValidEeprom(tssiEnabled = false, chanPwr = 10, tssiTarget = 0)
        val resZeroLimit = Mt7601uActiveScanner.validateAndComputeTxPower(validEe, 0x00000000)
        assertNull(resZeroLimit.config)
        assertTrue(resZeroLimit.errorReason!!.contains("LIMIT_0"))

        // Channel 6 power = 0xFF in ALC_OFF table
        val missingCh6 = buildValidEeprom(tssiEnabled = false, chanPwr = 10, tssiTarget = 0)
        missingCh6[Mt7601uActiveScanner.MT_EE_TX_POWER_OFFSET + 5] = 0xFF.toByte()
        val resMissingCh6 = Mt7601uActiveScanner.validateAndComputeTxPower(missingCh6, alcReg)
        assertNull(resMissingCh6.config)
        assertTrue(resMissingCh6.errorReason!!.contains("ch6"))

        // TSSI enabled but 0xD0 == 0
        val badTssi = buildValidEeprom(tssiEnabled = true, chanPwr = 0, tssiTarget = 0)
        val resBadTssi = Mt7601uActiveScanner.validateAndComputeTxPower(badTssi, alcReg)
        assertNull(resBadTssi.config)
        assertTrue(resBadTssi.errorReason!!.contains("TSSI"))
    }

    @Test
    fun `parseProbeResponseBuffer accepts only CRCERR==0 subtype 5 and DA==chipMac`() {
        val ap1Bssid = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0x11, 0x22, 0x33)
        val otherMac = byteArrayOf(0x11, 0x22, 0x33, 0x44, 0x55, 0x66)

        // Valid Probe Response (subtype=5, DA=chipMac, CRCERR=0)
        val validResp = buildRxMgmtSegment(
            frameSubtype = 5,
            da = chipMac,
            bssid = ap1Bssid,
            ssid = "ActiveAP",
            dsChannel = 6,
            hasL2Pad = true,
            gainByte = (2 shl 6) or 22,
            crcError = false,
        )
        // Beacon (subtype=8) -> MUST be ignored in Step 13 active scan
        val beaconFrame = buildRxMgmtSegment(
            frameSubtype = 8,
            da = byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte()),
            bssid = ap1Bssid,
            ssid = "BeaconOnly",
            dsChannel = 6,
            hasL2Pad = true,
            gainByte = 20,
            crcError = false,
        )
        // Probe Response to someone else (DA != chipMac) -> MUST be ignored
        val otherDaResp = buildRxMgmtSegment(
            frameSubtype = 5,
            da = otherMac,
            bssid = byteArrayOf(0xDE.toByte(), 0xAD.toByte(), 0xBE.toByte(), 0xEF.toByte(), 0x00, 0x02),
            ssid = "OtherStaResp",
            dsChannel = 6,
            hasL2Pad = false,
            gainByte = 18,
            crcError = false,
        )
        // CRC error Probe Response -> MUST be rejected
        val badCrcResp = buildRxMgmtSegment(
            frameSubtype = 5,
            da = chipMac,
            bssid = otherMac,
            ssid = "BadCrcResp",
            dsChannel = 6,
            hasL2Pad = false,
            gainByte = 18,
            crcError = true,
        )

        val urb = validResp + beaconFrame + otherDaResp + badCrcResp
        val parsed = Mt7601uActiveScanner.parseProbeResponseBuffer(
            buffer = urb,
            length = urb.size,
            chipMac = chipMac,
            tunedChannel = 6,
            lnaGain = 10,
            rssiOffset0 = 0,
        )

        assertEquals(4, parsed.framesInUrb)
        assertEquals(1, parsed.probeResponses.size)
        val r = parsed.probeResponses[0]
        assertEquals("ActiveAP", r.ssid)
        assertEquals("AA:BB:CC:11:22:33", r.bssid)
        assertEquals(6, r.channel)
        assertEquals(8 - 15 - 22 - 10, r.rssiDbm)
    }

    @Test
    fun `parseProbeResponseBuffer attributes adjacent-channel frame via Tag 61 when Tag 3 is absent`() {
        val apBssid = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0x11, 0x22, 0x99.toByte())
        val resp = buildRxMgmtSegment(
            frameSubtype = 5,
            da = chipMac,
            bssid = apBssid,
            ssid = "AdjacentProbeResp",
            dsChannel = null,
            htOpPrimaryChannel = 4,
            hasL2Pad = true,
            gainByte = 20,
            crcError = false,
        )
        val parsed = Mt7601uActiveScanner.parseProbeResponseBuffer(
            buffer = resp,
            length = resp.size,
            chipMac = chipMac,
            tunedChannel = 3,
            lnaGain = 10,
            rssiOffset0 = 0,
        )
        assertEquals(1, parsed.probeResponses.size)
        assertEquals(4, parsed.probeResponses[0].channel)
    }

    @Test
    fun `deduplicateResponders keeps strongest RSSI and non-hidden SSID`() {
        val deduped = Mt7601uActiveScanner.deduplicateResponders(
            listOf(
                Mt7601uActiveScanResponder("<hidden>", "AA:BB:CC:00:00:01", 1, -65, 1),
                Mt7601uActiveScanResponder("Studio5G", "AA:BB:CC:00:00:01", 1, -49, 1),
                Mt7601uActiveScanResponder("GuestWiFi", "11:22:33:44:55:66", 11, -58, 1),
            ),
        )

        assertEquals(2, deduped.size)
        assertEquals("Studio5G", deduped[0].ssid)
        assertEquals(-49, deduped[0].rssiDbm)
        assertEquals(2, deduped[0].responseCount)
        assertEquals("Studio5G | AA:BB:CC:00:00:01 | ch 1 | -49 dBm", deduped[0].formattedLine())
    }

    @Test
    fun `StepLogFormatter buildCopySummaryText includes Step 13 responder list`() {
        val (title, detail) = StepLogFormatter.formatFiveLineStepSummary(
            step = 13,
            passed = true,
            keyLine2 = "Channels=1,6,11 | ProbesSent=3/3 | Responses=4",
            keyLine3 = "Responders=2 | Elapsed=920ms | ch1:1tx/2r,ch6:1tx/2r,ch11:1tx/0r",
            statusLine4 = "MAC_SYS_CTRL=0x00000000 | EP_TX=0x07 | BBP_R0=0x76",
            errorCode = "NONE",
        )
        val logs = listOf(
            LogEntry(1L, "12:00:00", LogLevel.STEP, "Step 13: Active Scan (1 Probe Req/ch 1, 6, 11 -> 3 total max; out_eps[4]; EP 0x84 RX)"),
            LogEntry(2L, "12:00:01", LogLevel.SUCCESS, title, detail),
        )
        val activeResult = Mt7601uActiveScanResult(
            channelsScanned = listOf(1, 6, 11),
            channelStats = listOf(
                Mt7601uActiveScanChannelStat(1, 1, 2, 4, 300),
                Mt7601uActiveScanChannelStat(6, 1, 2, 5, 300),
                Mt7601uActiveScanChannelStat(11, 1, 0, 1, 300),
            ),
            txEndpointAddress = 0x07,
            probesSentTotal = 3,
            totalFrames = 10,
            totalResponses = 4,
            responders = listOf(
                Mt7601uActiveScanResponder("HomeRouter", "AA:BB:CC:DD:EE:FF", 6, -45, 2),
                Mt7601uActiveScanResponder("LabAP", "11:22:33:44:55:66", 1, -64, 2),
            ),
            firstFrameHex64 = null,
            elapsedMs = 920L,
            macSysCtrlFinal = 0,
            rxFilterValue = Mt7601uActiveScanner.RX_FILTER_ACTIVE_SCAN,
            autoRspCfgSaved = 0x13,
            bbpVersionByte = 0x76,
            chanPowerApplied = "ch1=6,ch6=6,ch11=6 limit=14 mode=ALC_OFF",
            summaryHeadline = "Active Scan OK: 2 responder(s), 3tx/4 resp (920ms)",
        )
        val summaryText = StepLogFormatter.buildCopySummaryText(
            logs = logs,
            runAllState = RunAllState(
                stepStatuses = List(13) { StepRunStatus.PASS },
                completed = true,
                allPassed = true,
            ),
            activeScanResult = activeResult,
        )

        assertTrue(summaryText.contains("=== STEP 13 SUMMARY: PASS ==="))
        assertTrue(summaryText.contains("Responders (2):"))
        assertTrue(summaryText.contains("HomeRouter | AA:BB:CC:DD:EE:FF | ch 6 | -45 dBm"))
        assertTrue(summaryText.contains("LabAP | 11:22:33:44:55:66 | ch 1 | -64 dBm"))
    }

    private fun buildValidEeprom(
        tssiEnabled: Boolean,
        chanPwr: Int,
        tssiTarget: Int,
    ): ByteArray {
        val ee = ByteArray(Mt7601uEepromReader.MT7601U_EEPROM_SIZE)
        // Chip ID = 0x7601, version = 0x0C
        ee[Mt7601uActiveScanner.MT_EE_CHIP_ID] = 0x01
        ee[Mt7601uActiveScanner.MT_EE_CHIP_ID + 1] = 0x76
        ee[Mt7601uActiveScanner.MT_EE_VERSION_EE] = 0x0C
        // MAC
        chipMac.copyInto(ee, Mt7601uActiveScanner.MT_EE_MAC_ADDR)
        // NIC_CONF_1: bit 13 = TX_ALC_EN
        val nicConf1 = if (tssiEnabled) Mt7601uActiveScanner.MT_EE_NIC_CONF_1_TX_ALC_EN else 0x0000
        ee[Mt7601uActiveScanner.MT_EE_NIC_CONF_1] = (nicConf1 and 0xFF).toByte()
        ee[Mt7601uActiveScanner.MT_EE_NIC_CONF_1 + 1] = ((nicConf1 ushr 8) and 0xFF).toByte()
        // Channel powers 0x52..0x5F
        for (i in 0 until 14) {
            ee[Mt7601uActiveScanner.MT_EE_TX_POWER_OFFSET + i] = chanPwr.toByte()
        }
        // TSSI target power 0xD0
        ee[Mt7601uActiveScanner.MT_EE_TX_TSSI_TARGET_POWER] = tssiTarget.toByte()
        // By-rate words 0xDE..0xF1 (valid s6 values, not 0xFFFFFFFF)
        for (i in 0 until 5) {
            Mt7601uProtocol.writeLe32(ee, Mt7601uActiveScanner.MT_EE_TX_POWER_BYRATE_BASE + i * 4, 0x04040404)
        }
        return ee
    }

    private fun buildRxMgmtSegment(
        frameSubtype: Int,
        da: ByteArray,
        bssid: ByteArray,
        ssid: String,
        dsChannel: Int?,
        hasL2Pad: Boolean,
        gainByte: Int,
        crcError: Boolean,
        htOpPrimaryChannel: Int? = null,
    ): ByteArray {
        val body = ByteArrayOutputStream().apply {
            write(ByteArray(12))
            val ssidBytes = ssid.toByteArray(Charsets.UTF_8)
            write(0)
            write(ssidBytes.size)
            write(ssidBytes)
            if (dsChannel != null) {
                write(3)
                write(1)
                write(dsChannel)
            }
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
        Mt7601uProtocol.writeLe32(out, 0, dmaLen and 0xFFFF)

        val rxwiOff = Mt7601uPassiveScanner.MT_DMA_HDR_LEN
        var rxinfo = 0
        if (crcError) rxinfo = rxinfo or Mt7601uPassiveScanner.MT_RXINFO_CRCERR
        if (hasL2Pad) rxinfo = rxinfo or Mt7601uPassiveScanner.MT_RXINFO_L2PAD
        Mt7601uProtocol.writeLe32(out, rxwiOff + 0, rxinfo)
        val ctl = (trueLen and Mt7601uPassiveScanner.MT_RXWI_CTL_MPDU_LEN_MASK) shl Mt7601uPassiveScanner.MT_RXWI_CTL_MPDU_LEN_SHIFT
        Mt7601uProtocol.writeLe32(out, rxwiOff + 4, ctl)
        out[rxwiOff + 18] = gainByte.toByte()

        val mpduOff = rxwiOff + Mt7601uPassiveScanner.MT_RXWI_SIZE
        val fc = (frameSubtype and 0x0F) shl 4
        out[mpduOff] = (fc and 0xFF).toByte()
        out[mpduOff + 1] = ((fc ushr 8) and 0xFF).toByte()
        da.copyInto(out, destinationOffset = mpduOff + 4)
        bssid.copyInto(out, destinationOffset = mpduOff + 16)
        body.copyInto(out, destinationOffset = mpduOff + hdrLen + padLen)

        Mt7601uProtocol.writeLe32(out, segLen - Mt7601uPassiveScanner.MT_FCE_INFO_LEN, 0)
        return out
    }

    @Test
    fun `isMacVerifyFailureDueToDetach treats unplugged device or ENODEV as non-fatal warning`() {
        assertTrue(Mt7601uActiveScanner.isMacVerifyFailureDueToDetach(deviceStillAttached = false, errorDetail = "controlTransfer IN failed"))
        assertTrue(Mt7601uActiveScanner.isMacVerifyFailureDueToDetach(deviceStillAttached = true, errorDetail = "USB detached while restoring MAC_SYS_CTRL"))
        assertFalse(Mt7601uActiveScanner.isMacVerifyFailureDueToDetach(deviceStillAttached = true, errorDetail = "MAC_SYS_CTRL=0x0000000C"))

        val warnResult = Mt7601uActiveScanResult(
            channelsScanned = listOf(1, 6, 11),
            channelStats = emptyList(),
            txEndpointAddress = 0x07,
            probesSentTotal = 3,
            totalFrames = 4,
            totalResponses = 2,
            responders = emptyList(),
            firstFrameHex64 = null,
            elapsedMs = 500L,
            macSysCtrlFinal = -1,
            rxFilterValue = Mt7601uActiveScanner.RX_FILTER_ACTIVE_SCAN,
            autoRspCfgSaved = 0x13,
            bbpVersionByte = 0x76,
            chanPowerApplied = "ch1=6",
            summaryHeadline = "Active Scan OK (dongle detached during cleanup)",
            failed = false,
            detachWarning = "Warning: MAC_SYS_CTRL cleanup skipped because USB dongle detached",
        )
        assertFalse(warnResult.failed)
        assertNotNull(warnResult.detachWarning)
        assertNull(warnResult.failureReason)
    }
}
