package com.example

import com.example.usb.LogEntry
import com.example.usb.LogLevel
import com.example.usb.Mt7601uActiveScanner
import com.example.usb.Mt7601uMgmtFrames
import com.example.usb.Mt7601uOpenAuthAssocResult
import com.example.usb.Mt7601uOpenAuthenticator
import com.example.usb.Mt7601uPassiveScanner
import com.example.usb.Mt7601uProtocol
import com.example.usb.Mt7601uSeenAp
import com.example.usb.Mt7601uTxStatEntry
import com.example.usb.RunAllState
import com.example.usb.StepLogFormatter
import com.example.usb.StepRunStatus
import com.example.usb.UsbSwitcherUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Mt7601uOpenAuthenticatorTest {

    private val testApBssid = byteArrayOf(0x70, 0x4F, 0x57, 0x55, 0x6E, 0x88.toByte())
    private val testChipMac = byteArrayOf(0x00, 0x11, 0x22, 0x33, 0x44, 0x55)

    private fun wrapRxSegment(mpdu: ByteArray, crcError: Boolean = false, l2Pad: Boolean = false): ByteArray {
        val pad = if (l2Pad) 2 else 0
        val paddedMpdu = if (l2Pad) {
            byteArrayOf(0x00, 0x00) + mpdu
        } else {
            mpdu
        }
        val paddedSize = paddedMpdu.size
        val alignedMpdu = (paddedSize + 3) and 3.inv()
        val dmaLen = Mt7601uPassiveScanner.MT_RXWI_SIZE + alignedMpdu
        val segLen = Mt7601uPassiveScanner.MT_DMA_HDRS + dmaLen
        val out = ByteArray(segLen)

        Mt7601uProtocol.writeLe32(out, 0, dmaLen)

        val rxwiOff = Mt7601uPassiveScanner.MT_DMA_HDR_LEN
        var rxinfo = 0
        if (crcError) rxinfo = rxinfo or Mt7601uPassiveScanner.MT_RXINFO_CRCERR
        if (l2Pad) rxinfo = rxinfo or Mt7601uPassiveScanner.MT_RXINFO_L2PAD
        Mt7601uProtocol.writeLe32(out, rxwiOff + 0, rxinfo)

        val ctl = (mpdu.size and Mt7601uPassiveScanner.MT_RXWI_CTL_MPDU_LEN_MASK) shl
            Mt7601uPassiveScanner.MT_RXWI_CTL_MPDU_LEN_SHIFT
        Mt7601uProtocol.writeLe32(out, rxwiOff + 4, ctl)

        // CCK 1 Mbps rate, ant=0x40, gain=0x10
        out[rxwiOff + 10] = 0x00
        out[rxwiOff + 11] = 0x00
        out[rxwiOff + 17] = 0x40
        out[rxwiOff + 18] = 0x10

        paddedMpdu.copyInto(out, destinationOffset = rxwiOff + Mt7601uPassiveScanner.MT_RXWI_SIZE)
        // FCE_INFO at end: DMA_PACKET = 0
        Mt7601uProtocol.writeLe32(out, segLen - Mt7601uPassiveScanner.MT_FCE_INFO_LEN, 0x00000000)
        return out
    }

    @Test
    fun `Linux register addresses and masks match mt7601u mainline`() {
        assertEquals(0x1010, Mt7601uOpenAuthenticator.MT_MAC_BSSID_DW0)
        assertEquals(0x1014, Mt7601uOpenAuthenticator.MT_MAC_BSSID_DW1)
        assertEquals(0x106C, Mt7601uOpenAuthenticator.MT_WCID_DROP_0)
        assertEquals(0x00000002, Mt7601uOpenAuthenticator.MT_WCID_DROP_MASK_1)
        assertEquals(0x1808, Mt7601uOpenAuthenticator.MT_WCID_1_ADDR_DW0)
        assertEquals(0x180C, Mt7601uOpenAuthenticator.MT_WCID_1_ADDR_DW1)
        assertEquals(0xA804, Mt7601uOpenAuthenticator.MT_WCID_1_ATTR)
        assertEquals(0x1104, Mt7601uOpenAuthenticator.MT_BKOFF_SLOT_CFG)
        assertEquals(0x1354, Mt7601uOpenAuthenticator.MT_HT_FBK_CFG0)
        assertEquals(0x1358, Mt7601uOpenAuthenticator.MT_HT_FBK_CFG1)
        assertEquals(0x135C, Mt7601uOpenAuthenticator.MT_LG_FBK_CFG0)
        assertEquals(0x1360, Mt7601uOpenAuthenticator.MT_LG_FBK_CFG1)
        assertEquals(0x1408, Mt7601uOpenAuthenticator.MT_LEGACY_BASIC_RATE)
        assertEquals(0x1404, Mt7601uOpenAuthenticator.MT_AUTO_RSP_CFG)
        assertEquals(0x00000010, Mt7601uOpenAuthenticator.MT_AUTO_RSP_PREAMB_SHORT)
        assertEquals(0x00017F93, Mt7601uOpenAuthenticator.RX_FILTER_DISCOVERY)
        assertEquals(0x00017F97, Mt7601uOpenAuthenticator.RX_FILTER_STA)
        assertEquals(0x1718, Mt7601uActiveScanner.MT_TX_STAT_FIFO)
        assertEquals(3, Mt7601uOpenAuthenticator.MAX_AUTH_TRIES)
        assertEquals(3, Mt7601uOpenAuthenticator.MAX_ASSOC_TRIES)
        assertEquals(1, Mt7601uOpenAuthenticator.MAX_DEAUTH_TRIES)
        assertTrue(Mt7601uOpenAuthenticator.MAX_STEP14_BUDGET_MS <= 10_000L)
    }

    @Test
    fun `buildAuthRequestMpdu constructs valid Open System seq 1 frame`() {
        val mpdu = Mt7601uMgmtFrames.buildAuthRequestMpdu(testApBssid, testChipMac)
        assertEquals(30, mpdu.size)
        // FC = 0x00B0 (Mgmt Auth)
        assertEquals(0xB0.toByte(), mpdu[0])
        assertEquals(0x00.toByte(), mpdu[1])
        // A1 = AP BSSID, A2 = chipMac, A3 = AP BSSID
        assertTrue(mpdu.copyOfRange(4, 10).contentEquals(testApBssid))
        assertTrue(mpdu.copyOfRange(10, 16).contentEquals(testChipMac))
        assertTrue(mpdu.copyOfRange(16, 22).contentEquals(testApBssid))
        // Body: authAlg=0, authSeq=1, statusCode=0
        assertEquals(0, Mt7601uProtocol.decodeLe16(mpdu, 24))
        assertEquals(1, Mt7601uProtocol.decodeLe16(mpdu, 26))
        assertEquals(0, Mt7601uProtocol.decodeLe16(mpdu, 28))
    }

    @Test
    fun `buildAssocRequestMpdu omits HT Caps IE 45 and preserves SSID and rates`() {
        val supp = byteArrayOf(0x82.toByte(), 0x84.toByte(), 0x8B.toByte(), 0x96.toByte(), 0x0C, 0x12, 0x18, 0x24)
        val ext = byteArrayOf(0x30, 0x48, 0x60, 0x6C)
        val mpdu = Mt7601uMgmtFrames.buildAssocRequestMpdu(
            apBssid = testApBssid,
            chipMac = testChipMac,
            apCapInfo = Mt7601uMgmtFrames.WLAN_CAPABILITY_ESS or
                Mt7601uMgmtFrames.WLAN_CAPABILITY_SHORT_PREAMBLE or
                Mt7601uMgmtFrames.WLAN_CAPABILITY_SHORT_SLOT_TIME,
            listenInterval = 10,
            ssid = "Tawhid",
            supportedRates = supp,
            extendedRates = ext,
        )

        // FC = 0x0000 (Assoc Req)
        assertEquals(0x00.toByte(), mpdu[0])
        assertEquals(0x00.toByte(), mpdu[1])
        val reqCap = Mt7601uProtocol.decodeLe16(mpdu, 24)
        assertEquals(0x0421, reqCap) // ESS | SHORT_PREAMBLE | SHORT_SLOT, Privacy=0
        assertEquals(10, Mt7601uProtocol.decodeLe16(mpdu, 26))

        // Walk IEs starting at offset 28: expect Tag 0 ("Tawhid"), Tag 1 (supp), Tag 50 (ext), NO Tag 45
        val seenTags = mutableListOf<Int>()
        var pos = 28
        while (pos + 2 <= mpdu.size) {
            val tag = mpdu[pos].toInt() and 0xFF
            val len = mpdu[pos + 1].toInt() and 0xFF
            seenTags += tag
            pos += 2 + len
        }
        assertEquals(mpdu.size, pos)
        assertEquals(listOf(0, 1, 50), seenTags)
        assertFalse("HT Capabilities IE (45) must be omitted", seenTags.contains(45))
    }

    @Test
    fun `buildDeauthMpdu constructs reason 3 frame and buildTxPacketWithAck sets ACK and WCID 1`() {
        val deauth = Mt7601uMgmtFrames.buildDeauthMpdu(testApBssid, testChipMac)
        assertEquals(26, deauth.size)
        assertEquals(0xC0.toByte(), deauth[0])
        assertEquals(0x00.toByte(), deauth[1])
        assertEquals(3, Mt7601uProtocol.decodeLe16(deauth, 24))

        val authMpdu = Mt7601uMgmtFrames.buildAuthRequestMpdu(testApBssid, testChipMac)
        val urb = Mt7601uMgmtFrames.buildTxPacketWithAck(mpdu = authMpdu, pktId = 7)
        // TXWI starts at byte 4: ack_ctl at +4 (offset 8), wcid at +5 (offset 9), len_ctl at +6..+7 (offset 10..11)
        assertEquals(0x03.toByte(), urb[8])
        assertEquals(0x01.toByte(), urb[9])
        val lenCtl = Mt7601uProtocol.decodeLe16(urb, 10)
        assertEquals(30, lenCtl and Mt7601uActiveScanner.MT_TXWI_LEN_BYTE_CNT_MASK)
        assertEquals(7, (lenCtl ushr Mt7601uActiveScanner.MT_TXWI_LEN_PKTID_SHIFT) and 0x0F)
        // Last 4 bytes must be zero DMA trailer
        assertEquals(0, Mt7601uProtocol.decodeLe32(urb, urb.size - 4))
    }

    @Test
    fun `parseBeaconOrProbeBufferForTargetAp extracts dynamic AP metadata without hard-coding BSSID`() {
        // Beacon MPDU for SSID "Tawhid" on channel 1
        val body = byteArrayOf(
            0, 0, 0, 0, 0, 0, 0, 0, // timestamp
            0x64, 0x00, // beacon interval = 100
            0x21, 0x04, // capInfo: ESS | Short Preamble | Short Slot (open, Privacy=0)
            0x00, 0x06, 'T'.code.toByte(), 'a'.code.toByte(), 'w'.code.toByte(), 'h'.code.toByte(), 'i'.code.toByte(), 'd'.code.toByte(),
            0x01, 0x04, 0x82.toByte(), 0x84.toByte(), 0x8B.toByte(), 0x96.toByte(),
            0x03, 0x01, 0x01, // DS param ch 1
            50, 0x02, 0x0C, 0x12,
        )
        val hdr = ByteArray(24)
        hdr[0] = 0x80.toByte() // Beacon
        hdr[4] = 0xFF.toByte(); hdr[5] = 0xFF.toByte(); hdr[6] = 0xFF.toByte()
        hdr[7] = 0xFF.toByte(); hdr[8] = 0xFF.toByte(); hdr[9] = 0xFF.toByte()
        testApBssid.copyInto(hdr, destinationOffset = 10)
        testApBssid.copyInto(hdr, destinationOffset = 16)
        val seg = wrapRxSegment(hdr + body)

        val outcome = Mt7601uMgmtFrames.parseBeaconOrProbeBufferForTargetAp(
            buffer = seg,
            length = seg.size,
            targetSsid = "Tawhid",
            tunedChannel = 1,
            lnaGain = 0,
            rssiOffset0 = 0,
        )
        assertEquals(1, outcome.framesInUrb)
        assertEquals(1, outcome.candidates.size)
        val ap = outcome.candidates.first()
        assertEquals("Tawhid", ap.ssid)
        assertEquals("70:4F:57:55:6E:88", ap.bssidString)
        assertEquals(1, ap.channel)
        assertFalse(ap.privacyEnabled)
        assertEquals(0x0000000F, ap.basicRatesMask)
    }

    @Test
    fun `parseAuthResponseBuffer and parseAssocResponseBuffer decode success, rejection, and AID`() {
        val authHdr = ByteArray(24)
        authHdr[0] = 0xB0.toByte()
        testChipMac.copyInto(authHdr, destinationOffset = 4)
        testApBssid.copyInto(authHdr, destinationOffset = 10)
        testApBssid.copyInto(authHdr, destinationOffset = 16)
        val authBody = byteArrayOf(0x00, 0x00, 0x02, 0x00, 0x00, 0x00) // alg=0, seq=2, status=0
        val authSeg = wrapRxSegment(authHdr + authBody)

        val authParsed = Mt7601uMgmtFrames.parseAuthResponseBuffer(authSeg, authSeg.size, testChipMac, testApBssid)
        assertNotNull(authParsed.authResponse)
        assertEquals(0, authParsed.authResponse?.statusCode)
        assertEquals(2, authParsed.authResponse?.authSeq)

        // Assoc Response with status=0, rawAid=0xC00B -> masked AID = 11
        val assocHdr = ByteArray(24)
        assocHdr[0] = 0x10 // Assoc Resp (subtype 1)
        testChipMac.copyInto(assocHdr, destinationOffset = 4)
        testApBssid.copyInto(assocHdr, destinationOffset = 10)
        testApBssid.copyInto(assocHdr, destinationOffset = 16)
        val assocBody = byteArrayOf(0x21, 0x04, 0x00, 0x00, 0x0B, 0xC0.toByte())
        val assocSeg = wrapRxSegment(assocHdr + assocBody)

        val assocParsed = Mt7601uMgmtFrames.parseAssocResponseBuffer(assocSeg, assocSeg.size, testChipMac, testApBssid)
        assertNotNull(assocParsed.assocResponse)
        assertEquals(0, assocParsed.assocResponse?.statusCode)
        assertEquals(11, assocParsed.assocResponse?.aid)

        // Rejection status=18 (ASSOC_REJECTED_NOT_ALL_RATES) preserves status and raw hex64
        val rejectBody = byteArrayOf(0x21, 0x04, 0x12, 0x00, 0x00, 0x00)
        val rejectSeg = wrapRxSegment(assocHdr + rejectBody)
        val rejectParsed = Mt7601uMgmtFrames.parseAssocResponseBuffer(rejectSeg, rejectSeg.size, testChipMac, testApBssid)
        assertEquals(18, rejectParsed.assocResponse?.statusCode)
        assertTrue(!rejectParsed.assocResponse?.rawHex64.isNullOrBlank())

        // Unexpected Deauth during Assoc wait captures unexpectedHex64
        val deauthSeg = wrapRxSegment(Mt7601uMgmtFrames.buildDeauthMpdu(testChipMac, testApBssid, 7).also {
            // swap A1=chipMac, A2=apBssid for incoming deauth
            testChipMac.copyInto(it, destinationOffset = 4)
            testApBssid.copyInto(it, destinationOffset = 10)
        })
        val unexpParsed = Mt7601uMgmtFrames.parseAssocResponseBuffer(deauthSeg, deauthSeg.size, testChipMac, testApBssid)
        assertNull(unexpParsed.assocResponse)
        assertEquals(Mt7601uMgmtFrames.IEEE80211_STYPE_DEAUTH, unexpParsed.unexpectedSubtype)
        assertNotNull(unexpParsed.unexpectedHex64)
    }

    @Test
    fun `decodeTxStatFifo decodes valid, pid, success, ackreq, wcid, and rate`() {
        // valid=1 (bit 0), pid=5 (<<1 = 0x0A), success=1 (bit 5 = 0x20), ackreq=1 (bit 7 = 0x80), wcid=1 (<<8 = 0x100), rate=0x0002 (<<16)
        val raw = 0x000201AB
        val decoded = Mt7601uMgmtFrames.decodeTxStatFifo(raw)
        assertTrue(decoded.valid)
        assertEquals(5, decoded.pktId)
        assertTrue(decoded.success)
        assertFalse(decoded.aggr)
        assertTrue(decoded.ackReq)
        assertEquals(1, decoded.wcid)
        assertEquals(0x0002, decoded.rate)
    }

    @Test
    fun `buildCopySummaryText includes Step 14 AP, Auth, Assoc, AID, TX_STAT, and Hex64`() {
        val result = Mt7601uOpenAuthAssocResult(
            targetSsid = "Tawhid",
            apFound = true,
            apBssid = "70:4F:57:55:6E:88",
            apChannel = 1,
            apRssiDbm = -47,
            apCapInfo = 0x0421,
            authTries = 1,
            authStatusCode = 0,
            assocTries = 1,
            assocStatusCode = 0,
            assocAid = 7,
            deauthSent = true,
            txStatEntries = listOf(Mt7601uTxStatEntry(0x000001A3, 1, true, true, 1, 0)),
            unexpectedResponseHex64 = "B0 00 00 00",
            unexpectedResponseLabel = "Sample",
            macSysCtrlFinal = 0x00000000,
            elapsedMs = 950L,
            bbpVersionByte = 0x76,
            summaryHeadline = "Auth=0, Assoc=0, AID=7 (Deauth=OK)",
        )
        val summary = StepLogFormatter.buildCopySummaryText(
            logs = listOf(LogEntry(1L, "12:00:00", LogLevel.SUCCESS, "Step 14: Auth=0, Assoc=0, AID=7", null)),
            runAllState = RunAllState(
                stepStatuses = List(14) { StepRunStatus.PASS },
                completed = true,
                allPassed = true,
            ),
            openAuthAssocResult = result,
        )
        assertTrue(summary.contains("AP: Tawhid | 70:4F:57:55:6E:88"))
        assertTrue(summary.contains("Auth status=0"))
        assertTrue(summary.contains("Assoc status=0 AID=7"))
        assertTrue(summary.contains("TX_STAT:"))
        assertTrue(summary.contains("B0 00 00 00"))
    }

    @Test
    fun `trimmed SSID matching accepts trailing space, stays case-sensitive, and preserves raw SSID`() {
        assertTrue(Mt7601uMgmtFrames.isSsidMatch("Tawhid ", "Tawhid"))
        assertTrue(Mt7601uMgmtFrames.isSsidMatch(" Tawhid", " Tawhid "))
        assertFalse(Mt7601uMgmtFrames.isSsidMatch("tawhid ", "Tawhid"))
        assertFalse(Mt7601uMgmtFrames.isSsidMatch("OtherNet", "Tawhid"))
        assertFalse(Mt7601uMgmtFrames.isSsidMatch("Tawhid", "   "))
        assertEquals("Tawhid", UsbSwitcherUiState().openAuthAssocTargetSsid)

        val ssidBytes = "Tawhid ".toByteArray(Charsets.UTF_8)
        val body = byteArrayOf(
            0, 0, 0, 0, 0, 0, 0, 0,
            0x64, 0x00,
            0x21, 0x04,
            0x00, ssidBytes.size.toByte(),
        ) + ssidBytes + byteArrayOf(
            0x01, 0x04, 0x82.toByte(), 0x84.toByte(), 0x8B.toByte(), 0x96.toByte(),
            0x03, 0x01, 0x01,
        )
        val hdr = ByteArray(24)
        hdr[0] = 0x80.toByte()
        testApBssid.copyInto(hdr, destinationOffset = 10)
        testApBssid.copyInto(hdr, destinationOffset = 16)
        val seg1 = wrapRxSegment(hdr + body)

        val otherBssid = byteArrayOf(0x11, 0x22, 0x33, 0x44, 0x55, 0x66)
        val otherSsid = "Neighbor Net".toByteArray(Charsets.UTF_8)
        val otherBody = byteArrayOf(
            0, 0, 0, 0, 0, 0, 0, 0,
            0x64, 0x00,
            0x21, 0x04,
            0x00, otherSsid.size.toByte(),
        ) + otherSsid + byteArrayOf(
            0x01, 0x04, 0x82.toByte(), 0x84.toByte(), 0x8B.toByte(), 0x96.toByte(),
            0x03, 0x01, 0x06,
        )
        val hdr2 = ByteArray(24)
        hdr2[0] = 0x80.toByte()
        otherBssid.copyInto(hdr2, destinationOffset = 10)
        otherBssid.copyInto(hdr2, destinationOffset = 16)
        val seg2 = wrapRxSegment(hdr2 + otherBody)

        val combined = seg1 + seg2
        val parsed = Mt7601uMgmtFrames.parseBeaconOrProbeBufferForTargetAp(
            buffer = combined,
            length = combined.size,
            targetSsid = " Tawhid  ",
            tunedChannel = 1,
            lnaGain = 0,
            rssiOffset0 = 0,
        )
        assertEquals(2, parsed.framesInUrb)
        assertEquals(2, parsed.seenAps.size)
        assertEquals(1, parsed.candidates.size)
        // Raw SSID with trailing space is preserved for Assoc Request IE
        assertEquals("Tawhid ", parsed.candidates.first().ssid)
    }

    @Test
    fun `buildCopySummaryText lists every seen SSID in quotes with BSSID, channel, and RSSI when AP not found`() {
        val result = Mt7601uOpenAuthAssocResult(
            targetSsid = "Tawhid",
            apFound = false,
            apBssid = null,
            apChannel = null,
            apRssiDbm = null,
            apCapInfo = null,
            authTries = 0,
            authStatusCode = null,
            assocTries = 0,
            assocStatusCode = null,
            assocAid = null,
            deauthSent = false,
            txStatEntries = emptyList(),
            unexpectedResponseHex64 = null,
            unexpectedResponseLabel = null,
            macSysCtrlFinal = 0x00000000,
            elapsedMs = 1100L,
            bbpVersionByte = 0x76,
            summaryHeadline = "Auth+Assoc FAIL (AP_NOT_FOUND)",
            failed = true,
            failureReason = "AP_NOT_FOUND",
            seenAps = listOf(
                Mt7601uSeenAp("Tawhid ", "70:4F:57:55:6E:88", 1, -46),
                Mt7601uSeenAp("Cafe_WiFi", "AA:BB:CC:DD:EE:FF", 6, -68),
            ),
        )
        val summary = StepLogFormatter.buildCopySummaryText(
            logs = listOf(LogEntry(1L, "12:00:00", LogLevel.ERROR, "=== STEP 14 SUMMARY: FAIL ===", "Error: AP_NOT_FOUND")),
            runAllState = RunAllState(
                stepStatuses = List(14) { StepRunStatus.FAIL },
                failedStep = 14,
                failedStepName = "Open Auth + Assoc",
                failedSummary5Lines = "=== STEP 14 SUMMARY: FAIL ===\nError: AP_NOT_FOUND",
                completed = true,
                allPassed = false,
            ),
            openAuthAssocResult = result,
        )
        assertTrue(summary.contains("Seen APs (2):"))
        assertTrue(summary.contains("\"Tawhid \" | 70:4F:57:55:6E:88 | ch 1 | -46 dBm"))
        assertTrue(summary.contains("\"Cafe_WiFi\" | AA:BB:CC:DD:EE:FF | ch 6 | -68 dBm"))
    }
}
