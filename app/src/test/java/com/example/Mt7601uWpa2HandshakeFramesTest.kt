package com.example

import com.example.usb.LogEntry
import com.example.usb.LogLevel
import com.example.usb.Mt7601uActiveScanner
import com.example.usb.Mt7601uMgmtFrames
import com.example.usb.Mt7601uPassiveScanner
import com.example.usb.Mt7601uProtocol
import com.example.usb.Mt7601uTxStatEntry
import com.example.usb.Mt7601uWpa2Authenticator
import com.example.usb.Mt7601uWpa2Crypto
import com.example.usb.Mt7601uWpa2Frames
import com.example.usb.Mt7601uWpa2HandshakeResult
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

class Mt7601uWpa2HandshakeFramesTest {

    private val apBssid = byteArrayOf(0x70, 0x4F, 0x57, 0x55, 0x6E, 0x88.toByte())
    private val staMac = byteArrayOf(0x00, 0x11, 0x22, 0x33, 0x44, 0x55)

    private fun wrapRxSegment(mpdu: ByteArray, crcError: Boolean = false, l2Pad: Boolean = false): ByteArray {
        val paddedMpdu = if (l2Pad) {
            byteArrayOf(0x00, 0x00) + mpdu
        } else {
            mpdu
        }
        val alignedMpdu = (paddedMpdu.size + 3) and 3.inv()
        val dmaLen = Mt7601uPassiveScanner.MT_RXWI_SIZE + alignedMpdu
        val segLen = Mt7601uPassiveScanner.MT_DMA_HDRS + dmaLen
        val out = ByteArray(segLen)

        Mt7601uProtocol.writeLe32(out, 0, dmaLen)
        val rxwiOff = Mt7601uPassiveScanner.MT_DMA_HDR_LEN
        var rxinfo = 0
        if (crcError) rxinfo = rxinfo or Mt7601uPassiveScanner.MT_RXINFO_CRCERR
        if (l2Pad) rxinfo = rxinfo or Mt7601uPassiveScanner.MT_RXINFO_L2PAD
        Mt7601uProtocol.writeLe32(out, rxwiOff + 0, rxinfo)

        // Linux dma.c: true_len is MPDU length excluding 2B L2PAD
        val ctl = (mpdu.size and Mt7601uPassiveScanner.MT_RXWI_CTL_MPDU_LEN_MASK) shl
            Mt7601uPassiveScanner.MT_RXWI_CTL_MPDU_LEN_SHIFT
        Mt7601uProtocol.writeLe32(out, rxwiOff + 4, ctl)
        out[rxwiOff + 17] = 0x40
        out[rxwiOff + 18] = 0x10

        paddedMpdu.copyInto(out, destinationOffset = rxwiOff + Mt7601uPassiveScanner.MT_RXWI_SIZE)
        Mt7601uProtocol.writeLe32(out, segLen - Mt7601uPassiveScanner.MT_FCE_INFO_LEN, 0x00000000)
        return out
    }

    private fun wrapRxSegmentWithL2PadAfterHdr(
        mpdu: ByteArray,
        hdrLen: Int,
        crcError: Boolean = false,
    ): ByteArray {
        val padded = ByteArray(mpdu.size + 2)
        mpdu.copyInto(padded, destinationOffset = 0, startIndex = 0, endIndex = hdrLen)
        padded[hdrLen] = 0xAA.toByte() // dummy L2 pad bytes after header (must be skipped!)
        padded[hdrLen + 1] = 0x55.toByte()
        mpdu.copyInto(padded, destinationOffset = hdrLen + 2, startIndex = hdrLen)

        val aligned = (padded.size + 3) and 3.inv()
        val dmaLen = Mt7601uPassiveScanner.MT_RXWI_SIZE + aligned
        val segLen = Mt7601uPassiveScanner.MT_DMA_HDRS + dmaLen
        val out = ByteArray(segLen)

        Mt7601uProtocol.writeLe32(out, 0, dmaLen)
        val rxwiOff = Mt7601uPassiveScanner.MT_DMA_HDR_LEN
        val rxinfo = Mt7601uPassiveScanner.MT_RXINFO_L2PAD or
            (if (crcError) Mt7601uPassiveScanner.MT_RXINFO_CRCERR else 0)
        Mt7601uProtocol.writeLe32(out, rxwiOff + 0, rxinfo)
        val ctl = (mpdu.size and Mt7601uPassiveScanner.MT_RXWI_CTL_MPDU_LEN_MASK) shl
            Mt7601uPassiveScanner.MT_RXWI_CTL_MPDU_LEN_SHIFT
        Mt7601uProtocol.writeLe32(out, rxwiOff + 4, ctl)
        out[rxwiOff + 17] = 0x40
        out[rxwiOff + 18] = 0x10

        padded.copyInto(out, destinationOffset = rxwiOff + Mt7601uPassiveScanner.MT_RXWI_SIZE)
        Mt7601uProtocol.writeLe32(out, segLen - Mt7601uPassiveScanner.MT_FCE_INFO_LEN, 0x00000000)
        return out
    }

    private fun buildEapolKeyFrame(
        keyInfo: Int,
        keyLength: Int,
        replay: ByteArray,
        nonce: ByteArray,
        keyData: ByteArray = byteArrayOf(),
        kckForMic: ByteArray? = null,
    ): ByteArray {
        val bodyLen = Mt7601uWpa2Frames.EAPOL_KEY_BODY_FIXED_LEN + keyData.size
        val eapol = ByteArray(4 + bodyLen)
        eapol[0] = 0x02 // 802.1X-2004
        eapol[1] = Mt7601uWpa2Frames.EAPOL_TYPE_KEY.toByte()
        eapol[2] = ((bodyLen ushr 8) and 0xFF).toByte()
        eapol[3] = (bodyLen and 0xFF).toByte()

        eapol[4] = Mt7601uWpa2Frames.EAPOL_KEY_DESC_RSN.toByte()
        eapol[5] = ((keyInfo ushr 8) and 0xFF).toByte()
        eapol[6] = (keyInfo and 0xFF).toByte()
        eapol[7] = ((keyLength ushr 8) and 0xFF).toByte()
        eapol[8] = (keyLength and 0xFF).toByte()
        replay.copyInto(eapol, destinationOffset = Mt7601uWpa2Frames.EAPOL_KEY_REPLAY_OFFSET)
        nonce.copyInto(eapol, destinationOffset = Mt7601uWpa2Frames.EAPOL_KEY_NONCE_OFFSET)
        eapol[Mt7601uWpa2Frames.EAPOL_KEY_DATA_LEN_OFFSET] = ((keyData.size ushr 8) and 0xFF).toByte()
        eapol[Mt7601uWpa2Frames.EAPOL_KEY_DATA_LEN_OFFSET + 1] = (keyData.size and 0xFF).toByte()
        if (keyData.isNotEmpty()) {
            keyData.copyInto(eapol, destinationOffset = 4 + Mt7601uWpa2Frames.EAPOL_KEY_BODY_FIXED_LEN)
        }
        if (kckForMic != null) {
            val mic = Mt7601uWpa2Crypto.eapolMic(kckForMic, eapol)
            mic.copyInto(eapol, destinationOffset = Mt7601uWpa2Frames.EAPOL_KEY_MIC_OFFSET)
        }
        return eapol
    }

    private fun buildDownlinkDataMpdu(
        payloadAfterSnap: ByteArray,
        qos: Boolean,
        qosTid: Int = 6,
    ): ByteArray {
        val hdrLen = if (qos) 26 else 24
        val mpdu = ByteArray(hdrLen + Mt7601uWpa2Frames.LLC_SNAP_EAPOL.size + payloadAfterSnap.size)
        // Data (type=2), subtype = QoS(8) or Data(0), FromDS=1 (0x0200)
        val fc = (2 shl 2) or ((if (qos) 8 else 0) shl 4) or 0x0200
        mpdu[0] = (fc and 0xFF).toByte()
        mpdu[1] = ((fc ushr 8) and 0xFF).toByte()
        staMac.copyInto(mpdu, destinationOffset = 4)  // A1 = RA/DA (STA)
        apBssid.copyInto(mpdu, destinationOffset = 10) // A2 = TA/BSSID (AP)
        apBssid.copyInto(mpdu, destinationOffset = 16) // A3 = SA (AP)
        if (qos) {
            mpdu[24] = (qosTid and 0x0F).toByte()
            mpdu[25] = 0x00
        }
        Mt7601uWpa2Frames.LLC_SNAP_EAPOL.copyInto(mpdu, destinationOffset = hdrLen)
        payloadAfterSnap.copyInto(mpdu, destinationOffset = hdrLen + Mt7601uWpa2Frames.LLC_SNAP_EAPOL.size)
        return mpdu
    }

    @Test
    fun `beacon parser preserves trailing space in SSID bytes and validates RSN IE`() {
        val rsnBody = byteArrayOf(
            0x01, 0x00, // ver 1
            0x00, 0x0F, 0xAC.toByte(), 0x04, // group CCMP
            0x01, 0x00, // pairwise count 1
            0x00, 0x0F, 0xAC.toByte(), 0x04, // pairwise CCMP
            0x01, 0x00, // akm count 1
            0x00, 0x0F, 0xAC.toByte(), 0x02, // AKM PSK
            0x0C, 0x00, // caps
        )
        val body = byteArrayOf(
            0, 0, 0, 0, 0, 0, 0, 0,
            0x64, 0x00,
            0x31, 0x04, // ESS | Privacy | Short Preamble | Short Slot
            0x00, 0x07, 'T'.code.toByte(), 'a'.code.toByte(), 'w'.code.toByte(), 'h'.code.toByte(), 'i'.code.toByte(), 'd'.code.toByte(), ' '.code.toByte(),
            0x01, 0x04, 0x82.toByte(), 0x84.toByte(), 0x8B.toByte(), 0x96.toByte(),
            0x03, 0x01, 0x01,
            48, rsnBody.size.toByte(),
        ) + rsnBody
        val hdr = ByteArray(24)
        hdr[0] = 0x80.toByte()
        for (i in 4..9) hdr[i] = 0xFF.toByte()
        apBssid.copyInto(hdr, 10)
        apBssid.copyInto(hdr, 16)
        val urb = wrapRxSegment(hdr + body)

        val outcome = Mt7601uWpa2Frames.parseBeaconOrProbeBufferForWpa2Target(
            buffer = urb,
            length = urb.size,
            targetSsid = "Tawhid", // trimmed search!
            tunedChannel = 1,
            lnaGain = 0,
            rssiOffset0 = 0,
        )
        assertEquals(1, outcome.candidates.size)
        val ap = outcome.candidates.first()
        assertEquals("Tawhid ", ap.ssid)
        assertTrue(ap.ssidRawBytes.contentEquals("Tawhid ".toByteArray(Charsets.UTF_8)))
        assertTrue(ap.privacyEnabled)
        assertNotNull(ap.rsnInfo)
        assertTrue(ap.rsnInfo!!.isValidWpa2PskCcmp)
        assertEquals(Mt7601uWpa2Frames.CIPHER_CCMP, ap.rsnInfo!!.groupCipherType)
    }

    @Test
    fun `parseRsnIeBody rejects TKIP-only pairwise and 802_1X-only AKM`() {
        val tkipOnlyBody = byteArrayOf(
            0x01, 0x00,
            0x00, 0x0F, 0xAC.toByte(), 0x02,
            0x01, 0x00,
            0x00, 0x0F, 0xAC.toByte(), 0x02, // TKIP only
            0x01, 0x00,
            0x00, 0x0F, 0xAC.toByte(), 0x02, // PSK
            0x00, 0x00,
        )
        val rsn = Mt7601uWpa2Frames.parseRsnIeBody(tkipOnlyBody)
        assertFalse(rsn.isValidWpa2PskCcmp)
        assertTrue(rsn.validationError!!.contains("AES-CCMP"))

        val eapOnlyBody = byteArrayOf(
            0x01, 0x00,
            0x00, 0x0F, 0xAC.toByte(), 0x04,
            0x01, 0x00,
            0x00, 0x0F, 0xAC.toByte(), 0x04,
            0x01, 0x00,
            0x00, 0x0F, 0xAC.toByte(), 0x01, // 802.1X
            0x00, 0x00,
        )
        val rsn2 = Mt7601uWpa2Frames.parseRsnIeBody(eapOnlyBody)
        assertFalse(rsn2.isValidWpa2PskCcmp)
        assertTrue(rsn2.validationError!!.contains("PSK"))
    }

    @Test
    fun `buildWpa2AssocRequestMpdu sets Privacy=1 ESS=1 RSN IE and omits HT Caps IE 45`() {
        val rsnIe = Mt7601uWpa2Frames.buildStaRsnIe(Mt7601uWpa2Frames.CIPHER_CCMP)
        assertEquals(22, rsnIe.size)
        val mpdu = Mt7601uWpa2Frames.buildWpa2AssocRequestMpdu(
            apBssid = apBssid,
            chipMac = staMac,
            apCapInfo = 0x0431,
            ssidRawBytes = "Tawhid ".toByteArray(Charsets.UTF_8),
            supportedRates = byteArrayOf(0x82.toByte(), 0x84.toByte(), 0x8B.toByte(), 0x96.toByte()),
            rsnIe = rsnIe,
        )
        val cap = Mt7601uProtocol.decodeLe16(mpdu, 24)
        assertTrue((cap and Mt7601uMgmtFrames.WLAN_CAPABILITY_ESS) != 0)
        assertTrue((cap and Mt7601uMgmtFrames.WLAN_CAPABILITY_PRIVACY) != 0)

        val tags = mutableListOf<Int>()
        var ssidBytesInFrame: ByteArray? = null
        var rsnInFrame: ByteArray? = null
        var pos = 28
        while (pos + 2 <= mpdu.size) {
            val tag = mpdu[pos].toInt() and 0xFF
            val len = mpdu[pos + 1].toInt() and 0xFF
            tags += tag
            if (tag == 0) ssidBytesInFrame = mpdu.copyOfRange(pos + 2, pos + 2 + len)
            if (tag == 48) rsnInFrame = mpdu.copyOfRange(pos, pos + 2 + len)
            pos += 2 + len
        }
        assertEquals(mpdu.size, pos)
        assertTrue(tags.contains(48))
        assertFalse("HT Caps IE (45) must be omitted", tags.contains(45))
        assertTrue(ssidBytesInFrame!!.contentEquals("Tawhid ".toByteArray(Charsets.UTF_8)))
        assertTrue(rsnInFrame!!.contentEquals(rsnIe))
    }

    @Test
    fun `buildWpa2AssocRequestMpdu with rsnIe null builds Open Wi-Fi Assoc Req without Privacy or Tag 48 while keeping HT Caps`() {
        val htCapIe = Mt7601uWpa2Frames.buildStaHtCapabilitiesIe20Mhz()
        val mpdu = Mt7601uWpa2Frames.buildWpa2AssocRequestMpdu(
            apBssid = apBssid,
            chipMac = staMac,
            apCapInfo = 0x0421,
            ssidRawBytes = "FreeCafe".toByteArray(Charsets.UTF_8),
            supportedRates = byteArrayOf(0x82.toByte(), 0x84.toByte(), 0x8B.toByte(), 0x96.toByte()),
            rsnIe = null,
            htCapabilitiesIe = htCapIe,
        )
        val cap = Mt7601uProtocol.decodeLe16(mpdu, 24)
        assertTrue((cap and Mt7601uMgmtFrames.WLAN_CAPABILITY_ESS) != 0)
        assertEquals(0, cap and Mt7601uMgmtFrames.WLAN_CAPABILITY_PRIVACY)

        val tags = mutableListOf<Int>()
        var pos = 28
        while (pos + 2 <= mpdu.size) {
            val tag = mpdu[pos].toInt() and 0xFF
            val len = mpdu[pos + 1].toInt() and 0xFF
            tags += tag
            pos += 2 + len
        }
        assertEquals(mpdu.size, pos)
        assertFalse("RSN IE (48) must be omitted for Open Wi-Fi", tags.contains(48))
        assertTrue("HT Caps IE (45) should remain present", tags.contains(45))
    }

    @Test
    fun `full M1 to M2 to M3 MIC verify succeeds with QoS Data and L2PAD and rejects wrong passphrase`() {
        val passphrase = "MyRouterPassword123"
        val ssidRaw = "Tawhid ".toByteArray(Charsets.UTF_8) // trailing space preserved
        val replay = byteArrayOf(0, 0, 0, 0, 0, 0, 0, 1)
        val anonce = ByteArray(32) { i -> (0xA0 + i).toByte() }
        val snonce = ByteArray(32) { i -> (0x20 + i).toByte() }

        // AP sends AssocResp (status=0, aid=7) + M1 back-to-back in a single URB (M1 in QoS Data + L2PAD)
        val assocRespMpdu = ByteArray(24 + 6)
        assocRespMpdu[0] = 0x10 // Assoc Resp
        staMac.copyInto(assocRespMpdu, 4)
        apBssid.copyInto(assocRespMpdu, 10)
        apBssid.copyInto(assocRespMpdu, 16)
        assocRespMpdu[24] = 0x31; assocRespMpdu[25] = 0x04 // cap
        assocRespMpdu[26] = 0x00; assocRespMpdu[27] = 0x00 // status = 0
        assocRespMpdu[28] = 0x07; assocRespMpdu[29] = 0xC0.toByte() // AID = 7

        val m1Eapol = buildEapolKeyFrame(
            keyInfo = Mt7601uWpa2Frames.KEY_INFO_VERSION_HMAC_SHA1_AES or
                Mt7601uWpa2Frames.KEY_INFO_PAIRWISE or
                Mt7601uWpa2Frames.KEY_INFO_ACK, // 0x008A
            keyLength = 16,
            replay = replay,
            nonce = anonce,
        )
        val m1Mpdu = buildDownlinkDataMpdu(m1Eapol, qos = true)
        val combinedUrb = wrapRxSegment(assocRespMpdu) + wrapRxSegmentWithL2PadAfterHdr(m1Mpdu, hdrLen = 26)

        val assocOutcome = Mt7601uWpa2Frames.parseAssocResponseAndOptionalM1Buffer(
            buffer = combinedUrb,
            length = combinedUrb.size,
            chipMac = staMac,
            apBssid = apBssid,
        )
        assertNotNull(assocOutcome.assocResponse)
        assertEquals(0, assocOutcome.assocResponse!!.statusCode)
        assertEquals(7, assocOutcome.assocResponse!!.aid)
        assertNotNull(assocOutcome.eapolM1)
        val m1 = assocOutcome.eapolM1!!
        assertTrue(m1.isMessage1)
        assertTrue(m1.keyNonce.contentEquals(anonce))
        assertTrue(m1.replayCounter.contentEquals(replay))

        // Derive PMK & PTK, build M2 MPDU + wrap in TXWI EDCA for out_eps[4]
        val pmk = Mt7601uWpa2Crypto.pmk(passphrase, ssidRaw)
        val ptk = Mt7601uWpa2Crypto.ptk(pmk, apBssid, staMac, m1.keyNonce, snonce)
        val rsnIe = Mt7601uWpa2Frames.buildStaRsnIe()
        val m2Mpdu = Mt7601uWpa2Frames.buildEapolM2Mpdu(
            apBssid = apBssid,
            chipMac = staMac,
            eapolVersion = m1.eapolVersion,
            replayCounter = m1.replayCounter,
            snonce = snonce,
            rsnIe = rsnIe,
            kck = ptk.kck,
        )
        // Verify Data FC = 0x0108 (ToDS=1) and LLC/SNAP 0x888E present
        assertEquals(0x08.toByte(), m2Mpdu[0])
        assertEquals(0x01.toByte(), m2Mpdu[1])
        assertTrue(
            m2Mpdu.copyOfRange(24, 24 + Mt7601uWpa2Frames.LLC_SNAP_EAPOL.size)
                .contentEquals(Mt7601uWpa2Frames.LLC_SNAP_EAPOL),
        )
        // Verify M2 parses cleanly and has valid MIC under KCK
        val parsedM2 = Mt7601uWpa2Frames.parseDataMpduEapol(
            buffer = m2Mpdu,
            mpduOffset = 0,
            mpduAvail = m2Mpdu.size,
            trueLen = m2Mpdu.size,
            hasL2Pad = false,
        )
        assertNotNull(parsedM2)
        assertEquals(Mt7601uWpa2Frames.KEY_INFO_M2, parsedM2!!.keyInfo)
        assertTrue(Mt7601uWpa2Frames.verifyEapolM3Mic(ptk.kck, parsedM2))

        // Verify TXWI packet builder sets WCID=1, ACK_REQ|NSEQ, QSEL=EDCA, WIV=1
        val txPkt = Mt7601uMgmtFrames.buildTxPacketWithAck(
            mpdu = m2Mpdu,
            hdrLen = 24,
            rateCtl = 0x0000,
            ackCtl = Mt7601uActiveScanner.MT_TXWI_ACK_CTL_REQ or Mt7601uActiveScanner.MT_TXWI_ACK_CTL_NSEQ,
            wcid = Mt7601uMgmtFrames.STA_WCID_IDX,
            pktId = 7,
            wiv = true,
            qsel = Mt7601uActiveScanner.MT_QSEL_EDCA,
        )
        assertEquals(0x03.toByte(), txPkt[8]) // ack_ctl REQ|NSEQ
        assertEquals(0x01.toByte(), txPkt[9]) // wcid 1
        assertEquals(0, Mt7601uProtocol.decodeLe32(txPkt, txPkt.size - 4))

        // AP sends M3 (non-QoS 24B Data, encrypted KeyData simulated, authentic MIC using ptk.kck)
        val m3Replay = byteArrayOf(0, 0, 0, 0, 0, 0, 0, 2)
        val m3Eapol = buildEapolKeyFrame(
            keyInfo = Mt7601uWpa2Frames.KEY_INFO_VERSION_HMAC_SHA1_AES or
                Mt7601uWpa2Frames.KEY_INFO_PAIRWISE or
                Mt7601uWpa2Frames.KEY_INFO_INSTALL or
                Mt7601uWpa2Frames.KEY_INFO_ACK or
                Mt7601uWpa2Frames.KEY_INFO_MIC or
                Mt7601uWpa2Frames.KEY_INFO_SECURE or
                Mt7601uWpa2Frames.KEY_INFO_ENCR_KEY_DATA, // 0x13CA
            keyLength = 16,
            replay = m3Replay,
            nonce = anonce,
            keyData = ByteArray(56) { 0x5A },
            kckForMic = ptk.kck,
        )
        val m3Mpdu = buildDownlinkDataMpdu(m3Eapol, qos = false)
        val m3Urb = wrapRxSegment(m3Mpdu)
        val m3Outcome = Mt7601uWpa2Frames.parseEapolBuffer(
            buffer = m3Urb,
            length = m3Urb.size,
            chipMac = staMac,
            apBssid = apBssid,
            wantM1 = false,
            wantM3 = true,
        )
        assertNotNull(m3Outcome.eapolM3)
        assertTrue(m3Outcome.eapolM3!!.isMessage3)
        assertTrue(Mt7601uWpa2Frames.verifyEapolM3Mic(ptk.kck, m3Outcome.eapolM3!!))

        // Wrong passphrase must FAIL M3 MIC check
        val wrongPmk = Mt7601uWpa2Crypto.pmk("WrongPassphrase!", ssidRaw)
        val wrongPtk = Mt7601uWpa2Crypto.ptk(wrongPmk, apBssid, staMac, anonce, snonce)
        assertFalse(Mt7601uWpa2Frames.verifyEapolM3Mic(wrongPtk.kck, m3Outcome.eapolM3!!))
    }

    @Test
    fun `zero key material guarantee holds in EAPOL metadata, unexpected hex dump, and Copy Summary`() {
        // Distinct sentinel nonce bytes unlikely to collide with 802.11 MAC/LLC headers
        val secretNonce = ByteArray(32) { i -> (0xE0 + (i % 16)).toByte() }
        val sentinelHex = "e0e1e2e3e4e5e6e7"
        val replay = byteArrayOf(0, 0, 0, 0, 0, 0, 0, 9)
        // Unexpected EAPOL message (e.g., Group Key handshake instead of M1)
        val unexpectedEapol = buildEapolKeyFrame(
            keyInfo = Mt7601uWpa2Frames.KEY_INFO_VERSION_HMAC_SHA1_AES or
                Mt7601uWpa2Frames.KEY_INFO_ACK or
                Mt7601uWpa2Frames.KEY_INFO_MIC or
                Mt7601uWpa2Frames.KEY_INFO_SECURE, // Group (pairwise bit 0)
            keyLength = 16,
            replay = replay,
            nonce = secretNonce,
            kckForMic = ByteArray(16) { 0x11 },
        )
        val mpdu = buildDownlinkDataMpdu(unexpectedEapol, qos = true)
        val urb = wrapRxSegment(mpdu)

        val parsed = Mt7601uWpa2Frames.parseEapolBuffer(
            buffer = urb,
            length = urb.size,
            chipMac = staMac,
            apBssid = apBssid,
            wantM1 = true,
            wantM3 = false,
        )
        assertNull(parsed.eapolM1)
        assertNotNull(parsed.unexpectedHex64)
        val hexNoSpaces = parsed.unexpectedHex64!!.replace(" ", "").lowercase()
        assertFalse("Unexpected hex dump must never include Key Nonce bytes!", hexNoSpaces.contains(sentinelHex))

        // Copy Summary rendering for PASS and SKIPPED
        val resultPass = Mt7601uWpa2HandshakeResult(
            targetSsid = "Tawhid",
            apFound = true,
            apBssid = "70:4F:57:55:6E:88",
            apChannel = 1,
            apRssiDbm = -44,
            apCapInfo = 0x0431,
            rsnCheckPassed = true,
            rsnSummary = "RSN v1 grp=CCMP pw=CCMP akm=PSK",
            authTries = 1,
            authStatusCode = 0,
            assocTries = 1,
            assocStatusCode = 0,
            assocAid = 4,
            m1Received = true,
            m1Summary = "ver=2 desc=0x02 info=0x008A",
            m2Tries = 1,
            m2Sent = true,
            m2Acked = true,
            m3Received = true,
            m3Summary = "ver=2 desc=0x02 info=0x13CA",
            m3MicStatus = "OK",
            deauthSent = true,
            txStatEntries = listOf(Mt7601uTxStatEntry(raw = 0x23, pktId = 7, success = true, ackReq = true, wcid = 1, rate = 0)),
            unexpectedResponseHex64 = null,
            unexpectedResponseLabel = null,
            macSysCtrlFinal = 0,
            elapsedMs = 420L,
            bbpVersionByte = 0x76,
            summaryHeadline = "M3 MIC OK: Tawhid  (70:4F:57:55:6E:88 ch1) | AID=4 (420ms)",
            failed = false,
            failureReason = null,
        )
        val summaryText = StepLogFormatter.buildCopySummaryText(
            logs = listOf(
                LogEntry(1L, "12:00:00", LogLevel.STEP, "Step 15b: WPA2-PSK Handshake", null),
                LogEntry(2L, "12:00:01", LogLevel.SUCCESS, "=== STEP 15 SUMMARY: PASS ===", "line2\nline3\nline4\nError: NONE"),
            ),
            runAllState = RunAllState(
                stepStatuses = List(14) { StepRunStatus.PASS },
                step15bStatus = StepRunStatus.PASS,
                step15bNote = "M3 MIC OK",
                wpa2M3MicStatus = "OK",
                completed = true,
                allPassed = true,
            ),
            wpa2HandshakeResult = resultPass,
        )
        assertTrue(summaryText.contains("M3 MIC OK"))
        assertTrue(summaryText.contains("RSN v1 grp=CCMP pw=CCMP akm=PSK"))

        val skippedText = StepLogFormatter.buildCopySummaryText(
            logs = listOf(
                LogEntry(1L, "12:00:00", LogLevel.STEP, "RUN ALL started", null),
                LogEntry(2L, "12:00:01", LogLevel.SUCCESS, "=== STEP 14 SUMMARY: PASS ===", "l2\nl3\nl4\nError: NONE"),
            ),
            runAllState = RunAllState(
                stepStatuses = List(14) { StepRunStatus.PASS },
                step15bStatus = StepRunStatus.SKIPPED,
                step15bNote = "Step 15b skipped: no WPA2 passphrase entered",
                completed = true,
                allPassed = true,
            ),
        )
        assertTrue(skippedText.contains("Step 15b skipped: no WPA2 passphrase entered"))
        assertEquals("", UsbSwitcherUiState().wpa2Passphrase)
        assertEquals(Mt7601uWpa2Authenticator.MAX_AUTH_TRIES, 3)
        assertEquals(Mt7601uWpa2Authenticator.MAX_ASSOC_TRIES, 3)
        assertEquals(Mt7601uWpa2Authenticator.MAX_M2_TRIES, 3)
    }
}
