package com.example

import com.example.usb.LogEntry
import com.example.usb.LogLevel
import com.example.usb.Mt7601uActiveScanner
import com.example.usb.Mt7601uPassiveScanner
import com.example.usb.Mt7601uProtocol
import com.example.usb.Mt7601uWpa2CompleteFrames
import com.example.usb.Mt7601uWpa2CompleteResult
import com.example.usb.Mt7601uWpa2Connector
import com.example.usb.Mt7601uWpa2Crypto
import com.example.usb.Mt7601uWpa2Frames
import com.example.usb.RunAllState
import com.example.usb.StepLogFormatter
import com.example.usb.StepRunStatus
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Mt7601uWpa2CompleteFramesTest {

    private fun hex(s: String): ByteArray {
        val clean = s.replace(" ", "")
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    // RFC 3394 Section 2.2.1 wrap helper for building test vectors
    private fun aesKeyWrapForTest(kek: ByteArray, plain: ByteArray): ByteArray {
        val n = plain.size / 8
        val a = hex("A6A6A6A6A6A6A6A6")
        val r = Array(n) { idx -> plain.copyOfRange(idx * 8, (idx + 1) * 8) }
        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(kek, "AES"))
        val block = ByteArray(16)
        for (j in 0..5) {
            for (i in 1..n) {
                System.arraycopy(a, 0, block, 0, 8)
                System.arraycopy(r[i - 1], 0, block, 8, 8)
                val b = cipher.doFinal(block)
                val t = (n.toLong() * j.toLong()) + i.toLong()
                System.arraycopy(b, 0, a, 0, 8)
                for (byteIdx in 0 until 8) {
                    val shift = (7 - byteIdx) * 8
                    a[byteIdx] = (a[byteIdx].toInt() xor ((t ushr shift) and 0xFFL).toInt()).toByte()
                }
                System.arraycopy(b, 8, r[i - 1], 0, 8)
            }
        }
        val out = ByteArray((n + 1) * 8)
        System.arraycopy(a, 0, out, 0, 8)
        for (i in 0 until n) {
            System.arraycopy(r[i], 0, out, (i + 1) * 8, 8)
        }
        return out
    }

    private fun wrapRxPacketUrb(
        mpdu: ByteArray,
        rxinfo: Int,
    ): ByteArray {
        val unpaddedContent = Mt7601uPassiveScanner.MT_RXWI_SIZE + mpdu.size
        val dmaLen = (unpaddedContent + 3) and 3.inv()
        val segLen = Mt7601uPassiveScanner.MT_DMA_HDRS + dmaLen
        val urb = ByteArray(segLen)
        val bb = ByteBuffer.wrap(urb).order(ByteOrder.LITTLE_ENDIAN)
        bb.putShort(0, dmaLen.toShort())
        bb.putShort(2, 0)
        val rxwiOff = Mt7601uPassiveScanner.MT_DMA_HDR_LEN
        bb.putInt(rxwiOff + 0, rxinfo)
        val ctl = (mpdu.size and Mt7601uPassiveScanner.MT_RXWI_CTL_MPDU_LEN_MASK) shl
            Mt7601uPassiveScanner.MT_RXWI_CTL_MPDU_LEN_SHIFT
        bb.putInt(rxwiOff + 4, ctl)
        mpdu.copyInto(urb, destinationOffset = rxwiOff + Mt7601uPassiveScanner.MT_RXWI_SIZE)
        val fceInfo = (Mt7601uPassiveScanner.DMA_PACKET and Mt7601uPassiveScanner.MT_RXD_INFO_TYPE_MASK) shl
            Mt7601uPassiveScanner.MT_RXD_INFO_TYPE_SHIFT
        bb.putInt(segLen - Mt7601uPassiveScanner.MT_FCE_INFO_LEN, fceInfo)
        return urb
    }

    @Test
    fun `RFC 3394 NIST 128-bit AES Key Unwrap matches official vector and rejects tamper`() {
        val kek = hex("000102030405060708090A0B0C0D0E0F")
        val expectedKeyData = hex("00112233445566778899AABBCCDDEEFF")
        val wrapped = hex("1FA68B0A8112B447AEF34BD8FB5A7B829D3E862371D2CFE5")

        val unwrapped = Mt7601uWpa2CompleteFrames.aesKeyUnwrap(kek, wrapped)
        assertNotNull(unwrapped)
        assertArrayEquals(expectedKeyData, unwrapped)

        val tampered = wrapped.copyOf()
        tampered[5] = (tampered[5].toInt() xor 0x01).toByte()
        assertNull(Mt7601uWpa2CompleteFrames.aesKeyUnwrap(kek, tampered))
    }

    @Test
    fun `extractGtkFromEncryptedKeyData unwraps M3 GTK KDE with IEEE 802_11i zero padding`() {
        val kek = hex("0102030405060708090A0B0C0D0E0F10")
        val gtk = hex("AABBCCDDEEFF00112233445566778899")
        // GTK KDE: DD 16 00:0F:AC:01 [keyId=1 | tx=1 -> 0x05] 00 GTK(16) -> 24 bytes total
        val kdePlusPad = ByteArray(32)
        kdePlusPad[0] = 0xDD.toByte()
        kdePlusPad[1] = 22
        kdePlusPad[2] = 0x00
        kdePlusPad[3] = 0x0F
        kdePlusPad[4] = 0xAC.toByte()
        kdePlusPad[5] = 0x01
        kdePlusPad[6] = 0x05 // keyId=1, tx=true
        kdePlusPad[7] = 0x00
        gtk.copyInto(kdePlusPad, destinationOffset = 8)
        kdePlusPad[24] = 0xDD.toByte() // IEEE padding sentinel
        // kdePlusPad[25..31] == 0

        val wrapped = aesKeyWrapForTest(kek, kdePlusPad)
        val eapol = ByteArray(4 + Mt7601uWpa2Frames.EAPOL_KEY_BODY_FIXED_LEN + wrapped.size)
        eapol[0] = 2
        eapol[1] = Mt7601uWpa2Frames.EAPOL_TYPE_KEY.toByte()
        eapol[2] = (((eapol.size - 4) ushr 8) and 0xFF).toByte()
        eapol[3] = ((eapol.size - 4) and 0xFF).toByte()
        eapol[4] = Mt7601uWpa2Frames.EAPOL_KEY_DESC_RSN.toByte()
        // M3 Key Info = 0x13CA
        eapol[5] = 0x13
        eapol[6] = 0xCA.toByte()
        eapol[Mt7601uWpa2Frames.EAPOL_KEY_DATA_LEN_OFFSET] = ((wrapped.size ushr 8) and 0xFF).toByte()
        eapol[Mt7601uWpa2Frames.EAPOL_KEY_DATA_LEN_OFFSET + 1] = (wrapped.size and 0xFF).toByte()
        wrapped.copyInto(eapol, destinationOffset = 4 + Mt7601uWpa2Frames.EAPOL_KEY_BODY_FIXED_LEN)

        val parsed = Mt7601uWpa2Frames.ParsedEapolKey(
            eapolVersion = 2,
            eapolType = Mt7601uWpa2Frames.EAPOL_TYPE_KEY,
            bodyLength = eapol.size - 4,
            descriptorType = Mt7601uWpa2Frames.EAPOL_KEY_DESC_RSN,
            keyInfo = 0x13CA,
            keyLength = 16,
            replayCounter = ByteArray(8),
            keyNonce = ByteArray(32),
            keyMic = ByteArray(16),
            keyDataLength = wrapped.size,
            rawEapolBytes = eapol,
        )

        val extracted = Mt7601uWpa2CompleteFrames.extractGtkFromEncryptedKeyData(kek, parsed)
        assertNotNull(extracted)
        assertEquals(1, extracted!!.keyId)
        assertTrue(extracted.tx)
        assertArrayEquals(gtk, extracted.gtkBytes)
    }

    @Test
    fun `buildEapolM4Mpdu and Group M2 produce valid MICs and frame control bits`() {
        val apBssid = hex("704F57556E88")
        val chipMac = hex("000C43760101")
        val replay = hex("0000000000000002")
        val kck = hex("11223344556677889900AABBCCDDEEFF")

        val m4Mpdu = Mt7601uWpa2CompleteFrames.buildEapolM4Mpdu(
            apBssid = apBssid,
            chipMac = chipMac,
            eapolVersion = 2,
            replayCounter = replay,
            kck = kck,
        )
        // Unencrypted Data (FC = 0x0108 -> LE 08 01), 24B + 8B LLC + 99B EAPOL = 131B
        assertEquals(131, m4Mpdu.size)
        assertEquals(0x0108, Mt7601uProtocol.decodeLe16(m4Mpdu, 0))
        val m4Eapol = m4Mpdu.copyOfRange(32, m4Mpdu.size)
        val parsedM4 = Mt7601uWpa2Frames.ParsedEapolKey(
            eapolVersion = 2,
            eapolType = 3,
            bodyLength = 95,
            descriptorType = 2,
            keyInfo = Mt7601uWpa2CompleteFrames.KEY_INFO_M4,
            keyLength = 0,
            replayCounter = replay,
            keyNonce = ByteArray(32),
            keyMic = m4Eapol.copyOfRange(Mt7601uWpa2Frames.EAPOL_KEY_MIC_OFFSET, Mt7601uWpa2Frames.EAPOL_KEY_MIC_OFFSET + 16),
            keyDataLength = 0,
            rawEapolBytes = m4Eapol,
        )
        assertTrue(Mt7601uWpa2CompleteFrames.verifyEapolMic(kck, parsedM4))

        val grpM2Mpdu = Mt7601uWpa2CompleteFrames.buildEapolGroupM2Mpdu(
            apBssid = apBssid,
            chipMac = chipMac,
            eapolVersion = 2,
            replayCounter = replay,
            kck = kck,
            protectedBit = true,
        )
        assertEquals(Mt7601uWpa2CompleteFrames.FC_DATA_TODS_PROTECTED, Mt7601uProtocol.decodeLe16(grpM2Mpdu, 0))
        val grpEapol = grpM2Mpdu.copyOfRange(32, grpM2Mpdu.size)
        val parsedGrpM2 = Mt7601uWpa2Frames.ParsedEapolKey(
            eapolVersion = 2,
            eapolType = 3,
            bodyLength = 95,
            descriptorType = 2,
            keyInfo = Mt7601uWpa2CompleteFrames.KEY_INFO_GROUP_M2,
            keyLength = 0,
            replayCounter = replay,
            keyNonce = ByteArray(32),
            keyMic = grpEapol.copyOfRange(Mt7601uWpa2Frames.EAPOL_KEY_MIC_OFFSET, Mt7601uWpa2Frames.EAPOL_KEY_MIC_OFFSET + 16),
            keyDataLength = 0,
            rawEapolBytes = grpEapol,
        )
        assertTrue(Mt7601uWpa2CompleteFrames.verifyEapolMic(kck, parsedGrpM2))
    }

    @Test
    fun `buildProtectedArpProbeMpdu has 60B no-IV layout with non-zero SPA and WIV=0 in TXINFO`() {
        val apBssid = hex("704F57556E88")
        val chipMac = hex("000C43760101")
        val routerIp = Mt7601uWpa2CompleteFrames.parseIpv4Address("192.168.1.1")!!
        val clientIp = Mt7601uWpa2CompleteFrames.parseIpv4Address("192.168.1.250")!!

        assertFalse(Mt7601uWpa2CompleteFrames.isAllZeroIpv4(clientIp))
        assertTrue(Mt7601uWpa2CompleteFrames.isAllZeroIpv4(byteArrayOf(0, 0, 0, 0)))

        val mpdu = Mt7601uWpa2CompleteFrames.buildProtectedArpProbeMpdu(
            apBssid = apBssid,
            chipMac = chipMac,
            targetIpBytes = routerIp,
            clientIpBytes = clientIp,
        )
        // Q1 decision: 24B 802.11 Data (no 8B IV) + 8B LLC/SNAP + 28B ARP = 60B
        assertEquals(60, mpdu.size)
        assertEquals(0x4108, Mt7601uProtocol.decodeLe16(mpdu, 0))
        assertArrayEquals(hex("0806"), mpdu.copyOfRange(30, 32))
        // OPER = 1 (request)
        assertArrayEquals(hex("0001"), mpdu.copyOfRange(38, 40))
        // SPA = 192.168.1.250 (unused client IP)
        assertArrayEquals(clientIp, mpdu.copyOfRange(46, 50))
        // TPA = 192.168.1.1 (router IP)
        assertArrayEquals(routerIp, mpdu.copyOfRange(56, 60))

        val usbPkt = Mt7601uWpa2CompleteFrames.buildProtectedTxPacketWithAck(mpdu, wcid = 1, pktId = 12)
        val txInfo = Mt7601uProtocol.decodeLe32(usbPkt, 0)
        // WIV bit lives in TXINFO (bit 24) and must be 0 so HW inserts IV/EIV + MIC
        assertEquals(0, txInfo and Mt7601uActiveScanner.MT_TXD_PKT_INFO_WIV)
        // TXINFO (4B) + TXWI (20B) + 802.11 header (24B) are cleanly extractable
        assertEquals(4, Mt7601uWpa2CompleteFrames.formatHexBytes(usbPkt, 0, 4).split(" ").size)
        assertEquals(20, Mt7601uWpa2CompleteFrames.formatHexBytes(usbPkt, 4, 24).split(" ").size)
        assertEquals(24, Mt7601uWpa2CompleteFrames.formatHexBytes(usbPkt, 24, 48).split(" ").size)
    }

    @Test
    fun `parsePostM4RxBuffer accepts unicast and broadcast DECRYPT=1 ARP replies and records all Data frame diagnostics`() {
        val apBssid = hex("704F57556E88")
        val chipMac = hex("000C43760101")
        val routerIp = Mt7601uWpa2CompleteFrames.parseIpv4Address("192.168.1.1")!!

        fun buildArpReplyMpdu(daMac: ByteArray, extraIvBytes: Int): ByteArray {
            val mpdu = ByteArray(24 + extraIvBytes + 8 + 28)
            mpdu[0] = 0x08
            mpdu[1] = 0x42 // Data FromDS=1 Protected=1
            daMac.copyInto(mpdu, destinationOffset = 4)
            apBssid.copyInto(mpdu, destinationOffset = 10)
            apBssid.copyInto(mpdu, destinationOffset = 16)
            val bodyOff = 24 + extraIvBytes
            Mt7601uWpa2CompleteFrames.LLC_SNAP_ARP.copyInto(mpdu, destinationOffset = bodyOff)
            val arpOff = bodyOff + 8
            mpdu[arpOff + 1] = 1 // HTYPE=1
            mpdu[arpOff + 2] = 0x08 // PTYPE=0x0800
            mpdu[arpOff + 4] = 6 // HLEN=6
            mpdu[arpOff + 5] = 4 // PLEN=4
            mpdu[arpOff + 7] = 2 // OPER=2 Reply
            apBssid.copyInto(mpdu, destinationOffset = arpOff + 8)
            routerIp.copyInto(mpdu, destinationOffset = arpOff + 14) // SPA = routerIp
            return mpdu
        }

        // 1) Unicast ARP reply with DECRYPT=1, PN_LEN=0
        val unicastMpdu = buildArpReplyMpdu(chipMac, extraIvBytes = 0)
        val unicastUrb = wrapRxPacketUrb(
            mpdu = unicastMpdu,
            rxinfo = Mt7601uWpa2CompleteFrames.MT_RXINFO_DECRYPT,
        )
        val outUnicast = Mt7601uWpa2CompleteFrames.parsePostM4RxBuffer(
            buffer = unicastUrb,
            length = unicastUrb.size,
            chipMac = chipMac,
            apBssid = apBssid,
            targetIpBytes = routerIp,
            wantGroupM1 = false,
            wantArpReply = true,
        )
        assertNotNull(outUnicast.arpReply)
        assertFalse(outUnicast.arpReply!!.isBroadcast)
        assertEquals("RX len=60 DECRYPT=1 ICVERR=0 MICERR=0 PN_LEN=0", outUnicast.handledRxFlags[0].formatLogLine())
        assertEquals(1, outUnicast.dataFrameDiags.size)
        assertTrue(outUnicast.dataFrameDiags[0].isProtected)
        assertEquals(Mt7601uWpa2CompleteFrames.formatHexBytes(unicastMpdu, 0, 24), outUnicast.dataFrameDiags[0].header24Hex)

        // 2) Broadcast ARP reply with DECRYPT=1, PN_LEN=4 (8B IV remains in payload)
        val broadcastMac = hex("FFFFFFFFFFFF")
        val rxinfoPn4 = Mt7601uWpa2CompleteFrames.MT_RXINFO_DECRYPT or
            (4 shl Mt7601uWpa2CompleteFrames.MT_RXINFO_PN_LEN_SHIFT)
        val bcastUrb = wrapRxPacketUrb(
            mpdu = buildArpReplyMpdu(broadcastMac, extraIvBytes = 8),
            rxinfo = rxinfoPn4,
        )
        val outBcast = Mt7601uWpa2CompleteFrames.parsePostM4RxBuffer(
            buffer = bcastUrb,
            length = bcastUrb.size,
            chipMac = chipMac,
            apBssid = apBssid,
            targetIpBytes = routerIp,
            wantGroupM1 = false,
            wantArpReply = true,
        )
        assertNotNull(outBcast.arpReply)
        assertTrue(outBcast.arpReply!!.isBroadcast)
        assertEquals("RX len=68 DECRYPT=1 ICVERR=0 MICERR=0 PN_LEN=4", outBcast.handledRxFlags[0].formatLogLine())
        assertEquals(1, outBcast.dataFrameDiags.size)

        // 3) Protected Data frame from non-AP TA / QoS-Null with DECRYPT=0 still appears in dataFrameDiags
        val otherDataMpdu = ByteArray(26)
        otherDataMpdu[0] = 0xC8.toByte() // QoS Null Data
        otherDataMpdu[1] = 0x42 // Protected=1, FromDS=1
        hex("010203040506").copyInto(otherDataMpdu, destinationOffset = 4)
        hex("111213141516").copyInto(otherDataMpdu, destinationOffset = 10)
        val otherUrb = wrapRxPacketUrb(mpdu = otherDataMpdu, rxinfo = 0)
        val outOther = Mt7601uWpa2CompleteFrames.parsePostM4RxBuffer(
            buffer = otherUrb,
            length = otherUrb.size,
            chipMac = chipMac,
            apBssid = apBssid,
            targetIpBytes = routerIp,
            wantGroupM1 = false,
            wantArpReply = true,
        )
        assertNull(outOther.arpReply)
        assertEquals(1, outOther.dataFrameDiags.size)
        assertTrue(outOther.dataFrameDiags[0].isProtected)
        assertFalse(outOther.dataFrameDiags[0].flags.decrypt)
        assertEquals(Mt7601uWpa2CompleteFrames.formatHexBytes(otherDataMpdu, 0, 24), outOther.dataFrameDiags[0].header24Hex)

        // 4) Rejects when MICERR=1 while still recording flags
        val errUrb = wrapRxPacketUrb(
            mpdu = buildArpReplyMpdu(chipMac, extraIvBytes = 0),
            rxinfo = Mt7601uWpa2CompleteFrames.MT_RXINFO_DECRYPT or Mt7601uWpa2CompleteFrames.MT_RXINFO_MICERR,
        )
        val outErr = Mt7601uWpa2CompleteFrames.parsePostM4RxBuffer(
            buffer = errUrb,
            length = errUrb.size,
            chipMac = chipMac,
            apBssid = apBssid,
            targetIpBytes = routerIp,
            wantGroupM1 = false,
            wantArpReply = true,
        )
        assertNull(outErr.arpReply)
        assertEquals(1, outErr.handledRxFlags.size)
        assertTrue(outErr.handledRxFlags[0].micErr)
    }

    @Test
    fun `hardware WCID and SKEY register offsets and cipher mode decoders match Linux mt7601u regs_h`() {
        assertEquals(0x8020, Mt7601uWpa2Connector.wcidKeyAddr(Mt7601uWpa2Connector.STA_WCID))
        assertEquals(0xA008, Mt7601uWpa2Connector.wcidIvAddr(Mt7601uWpa2Connector.STA_WCID))
        assertEquals(0xA804, Mt7601uWpa2Connector.wcidAttrAddr(Mt7601uWpa2Connector.STA_WCID))

        assertEquals(0x8FC0, Mt7601uWpa2Connector.wcidKeyAddr(Mt7601uWpa2Connector.GROUP_WCID_0))
        assertEquals(0xA3F0, Mt7601uWpa2Connector.wcidIvAddr(Mt7601uWpa2Connector.GROUP_WCID_0))
        assertEquals(0xA9F8, Mt7601uWpa2Connector.wcidAttrAddr(Mt7601uWpa2Connector.GROUP_WCID_0))

        assertEquals(0xAC00, Mt7601uWpa2Connector.skeyAddr(0, 0))
        assertEquals(0xAC20, Mt7601uWpa2Connector.skeyAddr(0, 1))
        assertEquals(0xAC40, Mt7601uWpa2Connector.skeyAddr(0, 2))
        assertEquals(0xB000, Mt7601uWpa2Connector.skeyModeAddr(0))

        // Pairwise=1 | AES_CCMP(4) << 1 => 0x09
        val (cipherCcmp, pwCcmp) = Mt7601uWpa2Connector.decodeWcidAttrCipher(0x09)
        assertEquals(Mt7601uWpa2Connector.MT_CIPHER_AES_CCMP, cipherCcmp)
        assertEquals("AES_CCMP", Mt7601uWpa2Connector.cipherModeName(cipherCcmp))
        assertTrue(pwCcmp)

        // Shared key mode for vif 0, keyIdx 1 = CCMP(4) -> 0x0040; keyIdx 2 = TKIP(3) -> 0x0300
        val skeyMode = (4 shl 4) or (3 shl 8)
        assertEquals(4, Mt7601uWpa2Connector.decodeSkeyModeCipher(skeyMode, vifIdx = 0, keyIdx = 1))
        assertEquals(3, Mt7601uWpa2Connector.decodeSkeyModeCipher(skeyMode, vifIdx = 0, keyIdx = 2))
        assertEquals("TKIP", Mt7601uWpa2Connector.cipherModeName(3))
    }

    @Test
    fun `buildCopySummaryText includes v1_27 Step 15c diagnostics`() {
        val result = Mt7601uWpa2CompleteResult(
            targetSsid = "Tawhid",
            routerIp = "192.168.1.1",
            clientIp = "192.168.1.250",
            apFound = true,
            apBssid = "70:4F:57:55:6E:88",
            apChannel = 6,
            apRssiDbm = -52,
            authStatusCode = 0,
            assocStatusCode = 0,
            assocAid = 2,
            m4Sent = true,
            m4Acked = true,
            m3MicOk = true,
            ptkInstalled = true,
            gtkInstalled = true,
            gtkKeyId = 1,
            gtkCipherLabel = "CCMP",
            wcidAttr1ReadBack = "cipher=AES_CCMP(4), pairwise=1",
            skeyModeReadBack = "keyId=1, cipher=AES_CCMP(4)",
            groupM1Received = false,
            groupM2Sent = false,
            arpSentCount = 3,
            arpReplied = false,
            arpReplyType = null,
            arpOutcomeCategory = "protected frames received but not decrypted",
            firstArpTxDump = "TXINFO(4B)=AA BB CC DD | TXWI(20B)=00 11 | HDR(24B)=08 41",
            arpPhaseTotalRxFrames = 7,
            arpPhaseDataFrames = 1,
            arpPhaseProtectedDataFrames = 1,
            arpDataHeaderHexList = listOf("Data#1: 08 42 2C 00 00 0C 43 76 01 01"),
            rxFlagLogs = listOf("RX len=68 DECRYPT=0 ICVERR=0 MICERR=0 PN_LEN=0 prot=1"),
            keysWiped = true,
            deauthSent = true,
            txStatEntries = emptyList(),
            macSysCtrlFinal = 0,
            elapsedMs = 4500L,
            bbpVersionByte = 0x76,
            summaryHeadline = "STEP 15c DIAG: protected frames received but not decrypted",
        )
        val logs = listOf(
            LogEntry(
                id = 1L,
                timestamp = "12:00:00.000",
                level = LogLevel.STEP,
                title = "Step 15c: WPA2 Full Connect + ARP (192.168.1.250 -> 192.168.1.1)",
                detail = null,
            ),
            LogEntry(
                id = 2L,
                timestamp = "12:00:04.500",
                level = LogLevel.WARN,
                title = "=== STEP 15c SUMMARY: PASS ===",
                detail = "Target=Tawhid\nOutcome: protected frames received but not decrypted",
            ),
        )

        val summary = StepLogFormatter.buildCopySummaryText(
            logs = logs,
            runAllState = RunAllState(step15cStatus = StepRunStatus.PASS),
            wpa2CompleteResult = result,
        )

        assertTrue(summary.contains("15c Outcome: protected frames received but not decrypted"))
        assertTrue(summary.contains("15c KeyReadBack: WCID_ATTR(1)=[cipher=AES_CCMP(4), pairwise=1] | SKEY_MODE(0)=[keyId=1, cipher=AES_CCMP(4)]"))
        assertTrue(summary.contains("15c ARP(192.168.1.250 -> 192.168.1.1): sent=3/3 | reply=not proven | totalRx=7 data=1 prot=1"))
        assertTrue(summary.contains("15c TX#1: TXINFO(4B)=AA BB CC DD"))
        assertTrue(summary.contains("15c RX Data HDR24 (1):"))
        assertTrue(summary.contains("Data#1: 08 42 2C 00 00 0C 43 76 01 01"))
    }
}
