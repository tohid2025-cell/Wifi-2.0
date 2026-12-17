package com.example.usb

import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * Pure IEEE 802.11i / RFC 3394 / ARP frame builders, crypto unwrappers, and RX parsers
 * for Step 15c (EAPOL M4, GTK unwrap, Group M1->M2, Protected ARP Probe & RX verification).
 *
 * Q1 Decision:
 *   - Hardware inserts the 8-byte CCMP IV/EIV (from MT_WCID_IV) and 8-byte MIC on TX
 *     when WIV=0 and a pairwise hardware key is installed.
 *   - Therefore the TX MPDU has NO 8-byte IV slot: 24B 802.11 Data header (FC=0x4108, Protected=1, ToDS=1)
 *     + 8B LLC/SNAP (0x0806) + 28B ARP = 60 bytes.
 *
 * Security rule: NO passphrase, PMK, PTK, KCK, KEK, TK, GTK, or Packet Numbers (PN)
 * are ever formatted into logs, summaries, exceptions, or hex dumps.
 */
object Mt7601uWpa2CompleteFrames {

    // Canonical M4 Key Info: Version=2 (HMAC-SHA1-128 / AES) | Pairwise | Key MIC | Secure
    const val KEY_INFO_M4 =
        Mt7601uWpa2Frames.KEY_INFO_VERSION_HMAC_SHA1_AES or
            Mt7601uWpa2Frames.KEY_INFO_PAIRWISE or
            Mt7601uWpa2Frames.KEY_INFO_MIC or
            Mt7601uWpa2Frames.KEY_INFO_SECURE // 0x030A

    // Canonical Group M2 Key Info: Version=2 | Key MIC | Secure (Pairwise=0)
    const val KEY_INFO_GROUP_M2 =
        Mt7601uWpa2Frames.KEY_INFO_VERSION_HMAC_SHA1_AES or
            Mt7601uWpa2Frames.KEY_INFO_MIC or
            Mt7601uWpa2Frames.KEY_INFO_SECURE // 0x0302

    const val FC_PROTECTED_BIT = 0x4000
    const val FC_DATA_TODS = 0x0108
    const val FC_DATA_TODS_PROTECTED = FC_DATA_TODS or FC_PROTECTED_BIT // 0x4108

    const val KDE_TAG_VENDOR = 0xDD
    const val KDE_DATA_TYPE_GTK = 0x01

    val LLC_SNAP_ARP = byteArrayOf(
        0xAA.toByte(),
        0xAA.toByte(),
        0x03,
        0x00,
        0x00,
        0x00,
        0x08,
        0x06,
    )

    const val ARP_PAYLOAD_LEN = 28
    const val ARP_HTYPE_ETHERNET = 1
    const val ARP_PTYPE_IPV4 = 0x0800
    const val ARP_OPER_REQUEST = 1
    const val ARP_OPER_REPLY = 2

    // reference/linux-mt7601u/mac.h:54-65
    const val MT_RXINFO_ICVERR = 1 shl 9
    const val MT_RXINFO_MICERR = 1 shl 10
    const val MT_RXINFO_DECRYPT = 1 shl 16
    const val MT_RXINFO_PN_LEN_SHIFT = 19
    const val MT_RXINFO_PN_LEN_MASK = 0x07 // GENMASK(21, 19)

    private val BROADCAST_MAC = byteArrayOf(
        0xFF.toByte(),
        0xFF.toByte(),
        0xFF.toByte(),
        0xFF.toByte(),
        0xFF.toByte(),
        0xFF.toByte(),
    )

    private val RFC3394_DEFAULT_IV = byteArrayOf(
        0xA6.toByte(), 0xA6.toByte(), 0xA6.toByte(), 0xA6.toByte(),
        0xA6.toByte(), 0xA6.toByte(), 0xA6.toByte(), 0xA6.toByte(),
    )

    /**
     * Extracted Group Temporal Key (GTK) from M3 or Group M1 Key Data.
     * Call [zeroSensitive] immediately after installing into hardware.
     */
    class ExtractedGtk(
        val keyId: Int,
        val tx: Boolean,
        val gtkBytes: ByteArray,
    ) {
        fun zeroSensitive() {
            gtkBytes.fill(0)
        }
    }

    data class RxFrameFlags(
        val length: Int,
        val decrypt: Boolean,
        val icvErr: Boolean,
        val micErr: Boolean,
        val pnLen: Int,
    ) {
        fun formatLogLine(): String =
            "RX len=$length DECRYPT=${if (decrypt) 1 else 0} ICVERR=${if (icvErr) 1 else 0} MICERR=${if (micErr) 1 else 0} PN_LEN=$pnLen"
    }

    data class ArpReplyMatch(
        val isBroadcast: Boolean,
        val senderIp: String,
        val targetIp: String,
        val flags: RxFrameFlags,
    )

    data class DataFrameDiag(
        val flags: RxFrameFlags,
        val isProtected: Boolean,
        val header24Hex: String,
    )

    data class PostM4RxOutcome(
        val framesInUrb: Int,
        val handledRxFlags: List<RxFrameFlags>,
        val dataFrameDiags: List<DataFrameDiag>,
        val groupM1: Mt7601uWpa2Frames.ParsedEapolKey?,
        val arpReply: ArpReplyMatch?,
        val mgmtDeauthReason: Int?,
    )

    fun formatHexBytes(bytes: ByteArray, startIndex: Int = 0, endIndex: Int = bytes.size): String {
        val safeStart = startIndex.coerceIn(0, bytes.size)
        val safeEnd = endIndex.coerceIn(safeStart, bytes.size)
        return (safeStart until safeEnd).joinToString(" ") { idx ->
            "%02X".format(bytes[idx].toInt() and 0xFF)
        }
    }

    fun isAllZeroIpv4(bytes: ByteArray): Boolean =
        bytes.size == 4 && bytes[0] == 0.toByte() && bytes[1] == 0.toByte() && bytes[2] == 0.toByte() && bytes[3] == 0.toByte()

    fun parseIpv4Address(input: String): ByteArray? {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return null
        val parts = trimmed.split('.')
        if (parts.size != 4) return null
        val out = ByteArray(4)
        for (i in 0 until 4) {
            val seg = parts[i]
            if (seg.isEmpty() || seg.length > 3 || !seg.all { it in '0'..'9' }) return null
            val num = seg.toIntOrNull() ?: return null
            if (num !in 0..255) return null
            out[i] = num.toByte()
        }
        return out
    }

    fun formatIpv4(bytes: ByteArray, offset: Int = 0): String {
        require(offset + 4 <= bytes.size) { "IPv4 slice out of bounds" }
        return "%d.%d.%d.%d".format(
            bytes[offset].toInt() and 0xFF,
            bytes[offset + 1].toInt() and 0xFF,
            bytes[offset + 2].toInt() and 0xFF,
            bytes[offset + 3].toInt() and 0xFF,
        )
    }

    /**
     * RFC 3394 AES Key Unwrap using 16-byte AES-128 KEK.
     * Verifies the standard 0xA6A6A6A6A6A6A6A6 integrity check value in constant time.
     * Returns null if integrity check fails or input sizes are invalid.
     */
    fun aesKeyUnwrap(kek: ByteArray, wrapped: ByteArray): ByteArray? {
        if (kek.size != 16 && kek.size != 24 && kek.size != 32) return null
        if (wrapped.size < 24 || (wrapped.size % 8) != 0) return null

        val n = (wrapped.size / 8) - 1
        val a = wrapped.copyOfRange(0, 8)
        val r = Array(n) { idx ->
            wrapped.copyOfRange((idx + 1) * 8, (idx + 2) * 8)
        }
        val block = ByteArray(16)
        var outBlock = ByteArray(0)

        return try {
            val cipher = Cipher.getInstance("AES/ECB/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(kek, "AES"))

            for (j in 5 downTo 0) {
                for (i in n downTo 1) {
                    val t = (n.toLong() * j.toLong()) + i.toLong()
                    System.arraycopy(a, 0, block, 0, 8)
                    // A = A ^ t (64-bit big-endian)
                    for (b in 0 until 8) {
                        val shift = (7 - b) * 8
                        block[b] = (block[b].toInt() xor ((t ushr shift) and 0xFFL).toInt()).toByte()
                    }
                    System.arraycopy(r[i - 1], 0, block, 8, 8)
                    outBlock = cipher.doFinal(block)
                    System.arraycopy(outBlock, 0, a, 0, 8)
                    System.arraycopy(outBlock, 8, r[i - 1], 0, 8)
                    outBlock.fill(0)
                }
            }

            if (!MessageDigest.isEqual(a, RFC3394_DEFAULT_IV)) {
                null
            } else {
                val plain = ByteArray(n * 8)
                for (i in 0 until n) {
                    System.arraycopy(r[i], 0, plain, i * 8, 8)
                }
                plain
            }
        } catch (_: Exception) {
            null
        } finally {
            a.fill(0)
            block.fill(0)
            outBlock.fill(0)
            for (chunk in r) chunk.fill(0)
        }
    }

    /**
     * Unwraps EAPOL-Key M3 or Group M1 encrypted Key Data using [kek] and extracts the GTK KDE
     * (Tag=0xDD, OUI=00:0F:AC, DataType=0x01).
     */
    fun extractGtkFromEncryptedKeyData(
        kek: ByteArray,
        eapolKey: Mt7601uWpa2Frames.ParsedEapolKey,
    ): ExtractedGtk? {
        if (!eapolKey.isEncryptedKeyData) return null
        val keyDataOffset = 4 + Mt7601uWpa2Frames.EAPOL_KEY_BODY_FIXED_LEN
        val kdLen = eapolKey.keyDataLength
        if (kdLen < 24 || keyDataOffset + kdLen > eapolKey.rawEapolBytes.size) return null

        val wrapped = eapolKey.rawEapolBytes.copyOfRange(keyDataOffset, keyDataOffset + kdLen)
        val unwrapped = try {
            aesKeyUnwrap(kek, wrapped) ?: return null
        } finally {
            wrapped.fill(0)
        }

        return try {
            parseGtkKdeFromPlainKeyData(unwrapped)
        } finally {
            unwrapped.fill(0)
        }
    }

    /**
     * Scans unwrapped IEEE 802.11i Key Data TLVs for GTK KDE (DD len 00:0F:AC:01 [keyId|tx] 00 GTK).
     * Stops cleanly on IEEE 802.11i Key Data zero padding (0xDD 0x00...).
     */
    fun parseGtkKdeFromPlainKeyData(plainKeyData: ByteArray): ExtractedGtk? {
        var pos = 0
        while (pos + 2 <= plainKeyData.size) {
            val tag = plainKeyData[pos].toInt() and 0xFF
            val ieLen = plainKeyData[pos + 1].toInt() and 0xFF
            // IEEE 802.11i Clause 8.5.2 padding sentinel: 0xDD followed by 0x00...
            if (tag == KDE_TAG_VENDOR && ieLen == 0) break
            pos += 2
            if (pos + ieLen > plainKeyData.size) break

            if (tag == KDE_TAG_VENDOR && ieLen >= 6) {
                val ouiMatch = plainKeyData[pos] == Mt7601uWpa2Frames.OUI_IEEE_80211[0] &&
                    plainKeyData[pos + 1] == Mt7601uWpa2Frames.OUI_IEEE_80211[1] &&
                    plainKeyData[pos + 2] == Mt7601uWpa2Frames.OUI_IEEE_80211[2]
                val dataType = plainKeyData[pos + 3].toInt() and 0xFF
                if (ouiMatch && dataType == KDE_DATA_TYPE_GTK) {
                    val keyIdFlags = plainKeyData[pos + 4].toInt() and 0xFF
                    val keyId = keyIdFlags and 0x03
                    val tx = (keyIdFlags and 0x04) != 0
                    val gtkLen = ieLen - 6
                    if (gtkLen == 16 || gtkLen == 32) {
                        val gtk = plainKeyData.copyOfRange(pos + 6, pos + ieLen)
                        return ExtractedGtk(
                            keyId = keyId,
                            tx = tx,
                            gtkBytes = gtk,
                        )
                    }
                }
            }
            pos += ieLen
        }
        return null
    }

    /**
     * Builds unencrypted 802.11 Data (ToDS=1) + LLC/SNAP (0x888E) + EAPOL-Key M4 MPDU.
     * Must be transmitted BEFORE installing the pairwise key into WCID 1.
     */
    fun buildEapolM4Mpdu(
        apBssid: ByteArray,
        chipMac: ByteArray,
        eapolVersion: Int,
        replayCounter: ByteArray,
        kck: ByteArray,
    ): ByteArray = buildEapolAckReplyMpdu(
        apBssid = apBssid,
        chipMac = chipMac,
        eapolVersion = eapolVersion,
        keyInfo = KEY_INFO_M4,
        replayCounter = replayCounter,
        kck = kck,
    )

    /**
     * Builds 802.11 Data (ToDS=1) + LLC/SNAP (0x888E) + EAPOL-Key Group Key M2 MPDU.
     * Note: When transmitted AFTER installing the pairwise key (WCID 1), set protectedBit=true
     * on the 802.11 FC and wrap with WIV=0 so hardware CCMP-encrypts it.
     */
    fun buildEapolGroupM2Mpdu(
        apBssid: ByteArray,
        chipMac: ByteArray,
        eapolVersion: Int,
        replayCounter: ByteArray,
        kck: ByteArray,
        protectedBit: Boolean = true,
    ): ByteArray = buildEapolAckReplyMpdu(
        apBssid = apBssid,
        chipMac = chipMac,
        eapolVersion = eapolVersion,
        keyInfo = KEY_INFO_GROUP_M2,
        replayCounter = replayCounter,
        kck = kck,
        protectedBit = protectedBit,
    )

    private fun buildEapolAckReplyMpdu(
        apBssid: ByteArray,
        chipMac: ByteArray,
        eapolVersion: Int,
        keyInfo: Int,
        replayCounter: ByteArray,
        kck: ByteArray,
        protectedBit: Boolean = false,
    ): ByteArray {
        require(apBssid.size == 6) { "apBssid must be 6 bytes" }
        require(chipMac.size == 6) { "chipMac must be 6 bytes" }
        require(replayCounter.size == Mt7601uWpa2Frames.EAPOL_KEY_REPLAY_LEN) { "replayCounter must be 8 bytes" }
        require(kck.size == 16) { "kck must be 16 bytes" }

        val eapolBodyLen = Mt7601uWpa2Frames.EAPOL_KEY_BODY_FIXED_LEN // KeyDataLength = 0
        val eapolBytes = ByteArray(4 + eapolBodyLen)
        eapolBytes[0] = eapolVersion.coerceIn(1, 2).toByte()
        eapolBytes[1] = Mt7601uWpa2Frames.EAPOL_TYPE_KEY.toByte()
        writeBe16(eapolBytes, 2, eapolBodyLen)

        eapolBytes[4] = Mt7601uWpa2Frames.EAPOL_KEY_DESC_RSN.toByte()
        writeBe16(eapolBytes, 5, keyInfo)
        writeBe16(eapolBytes, 7, 0)
        replayCounter.copyInto(eapolBytes, destinationOffset = Mt7601uWpa2Frames.EAPOL_KEY_REPLAY_OFFSET)
        // Nonce, IV, RSC, Reserved, KeyDataLen remain 0x00

        val mic = Mt7601uWpa2Crypto.eapolMic(kck, eapolBytes)
        mic.copyInto(eapolBytes, destinationOffset = Mt7601uWpa2Frames.EAPOL_KEY_MIC_OFFSET)

        val mpdu = ByteArray(24 + Mt7601uWpa2Frames.LLC_SNAP_EAPOL.size + eapolBytes.size)
        val fc = if (protectedBit) FC_DATA_TODS_PROTECTED else FC_DATA_TODS
        writeLe16(mpdu, 0, fc)
        writeLe16(mpdu, 2, 0x0000)
        apBssid.copyInto(mpdu, destinationOffset = 4) // A1 = BSSID
        chipMac.copyInto(mpdu, destinationOffset = 10) // A2 = STA MAC
        apBssid.copyInto(mpdu, destinationOffset = 16) // A3 = BSSID
        writeLe16(mpdu, 22, 0x0000)

        Mt7601uWpa2Frames.LLC_SNAP_EAPOL.copyInto(mpdu, destinationOffset = 24)
        eapolBytes.copyInto(mpdu, destinationOffset = 24 + Mt7601uWpa2Frames.LLC_SNAP_EAPOL.size)
        eapolBytes.fill(0)
        mic.fill(0)
        return mpdu
    }

    /**
     * Checks whether a received EAPOL-Key frame is a Group Key Handshake Message 1:
     *   Pairwise=0, Ack=1, Mic=1, Secure=1, EncryptedKeyData=1.
     */
    fun isGroupKeyMessage1(eapol: Mt7601uWpa2Frames.ParsedEapolKey): Boolean {
        return eapol.eapolType == Mt7601uWpa2Frames.EAPOL_TYPE_KEY &&
            eapol.descriptorType == Mt7601uWpa2Frames.EAPOL_KEY_DESC_RSN &&
            !eapol.isPairwise &&
            eapol.hasAck &&
            eapol.hasMic &&
            eapol.isSecure &&
            eapol.isEncryptedKeyData
    }

    /**
     * Verifies MIC of any received EAPOL-Key frame (M3 or Group M1) against [kck].
     */
    fun verifyEapolMic(kck: ByteArray, eapol: Mt7601uWpa2Frames.ParsedEapolKey): Boolean =
        Mt7601uWpa2Frames.verifyEapolM3Mic(kck, eapol)

    /**
     * Builds the 60-byte Protected ARP Request MPDU (NO 8-byte CCMP IV slot; HW inserts IV/EIV & MIC when WIV=0):
     *   - 24B 802.11 Data: FC=0x4108 (ToDS=1 | Protected=1), A1=BSSID, A2=chipMac, A3=FF:FF:FF:FF:FF:FF
     *   - 8B LLC/SNAP: AA AA 03 00 00 00 08 06 (ARP)
     *   - 28B ARP Request: HTYPE=1, PTYPE=0x0800, HLEN=6, PLEN=4, OPER=1,
     *       SHA=chipMac, SPA=clientIpBytes, THA=00:00:00:00:00:00, TPA=targetRouterIp
     */
    fun buildProtectedArpProbeMpdu(
        apBssid: ByteArray,
        chipMac: ByteArray,
        targetIpBytes: ByteArray,
        clientIpBytes: ByteArray,
        protectedBit: Boolean = true,
    ): ByteArray {
        require(apBssid.size == 6) { "apBssid must be 6 bytes" }
        require(chipMac.size == 6) { "chipMac must be 6 bytes" }
        require(targetIpBytes.size == 4) { "targetIpBytes must be 4 bytes" }
        require(clientIpBytes.size == 4) { "clientIpBytes must be 4 bytes" }

        val mpdu = ByteArray(24 + LLC_SNAP_ARP.size + ARP_PAYLOAD_LEN)
        val fc = if (protectedBit) FC_DATA_TODS_PROTECTED else FC_DATA_TODS
        writeLe16(mpdu, 0, fc)
        writeLe16(mpdu, 2, 0x0000)
        apBssid.copyInto(mpdu, destinationOffset = 4)      // A1 = BSSID
        chipMac.copyInto(mpdu, destinationOffset = 10)     // A2 = SA (STA MAC)
        BROADCAST_MAC.copyInto(mpdu, destinationOffset = 16) // A3 = DA (Broadcast)
        writeLe16(mpdu, 22, 0x0000)

        LLC_SNAP_ARP.copyInto(mpdu, destinationOffset = 24)

        val arpOff = 24 + LLC_SNAP_ARP.size
        writeBe16(mpdu, arpOff + 0, ARP_HTYPE_ETHERNET)
        writeBe16(mpdu, arpOff + 2, ARP_PTYPE_IPV4)
        mpdu[arpOff + 4] = 6
        mpdu[arpOff + 5] = 4
        writeBe16(mpdu, arpOff + 6, ARP_OPER_REQUEST)
        chipMac.copyInto(mpdu, destinationOffset = arpOff + 8)      // SHA
        clientIpBytes.copyInto(mpdu, destinationOffset = arpOff + 14) // SPA = unused client IP
        // THA = 00:00:00:00:00:00 (bytes arpOff+18..23 stay 0)
        targetIpBytes.copyInto(mpdu, destinationOffset = arpOff + 24) // TPA = router IP

        return mpdu
    }

    /**
     * Builds a TX USB packet with ACK request. When [wiv] is false (WPA2), hardware pulls IV/EIV
     * from MT_WCID_IV(wcid) and inserts CCMP header + MIC; when [wiv] is true (Open Wi-Fi),
     * hardware transmits unencrypted without IV/MIC insertion.
     */
    fun buildProtectedTxPacketWithAck(
        mpdu: ByteArray,
        wcid: Int = Mt7601uMgmtFrames.STA_WCID_IDX,
        pktId: Int = 11,
        rateCtl: Int = 0x0000,
        wiv: Boolean = false,
        hdrLen: Int = 24,
        ackCtl: Int = Mt7601uActiveScanner.MT_TXWI_ACK_CTL_REQ or Mt7601uActiveScanner.MT_TXWI_ACK_CTL_NSEQ,
        flags: Int = 0,
    ): ByteArray = Mt7601uMgmtFrames.buildTxPacketWithAck(
        mpdu = mpdu,
        hdrLen = hdrLen,
        rateCtl = rateCtl,
        ackCtl = ackCtl,
        wcid = wcid,
        pktId = pktId,
        wiv = wiv,
        qsel = Mt7601uActiveScanner.MT_QSEL_EDCA,
        flags = flags,
    )

    /**
     * Decodes RxFrameFlags from an RXWI rxinfo word + MPDU length.
     */
    fun decodeRxFlags(rxinfo: Int, mpduLen: Int): RxFrameFlags = RxFrameFlags(
        length = mpduLen,
        decrypt = (rxinfo and MT_RXINFO_DECRYPT) != 0,
        icvErr = (rxinfo and MT_RXINFO_ICVERR) != 0,
        micErr = (rxinfo and MT_RXINFO_MICERR) != 0,
        pnLen = (rxinfo ushr MT_RXINFO_PN_LEN_SHIFT) and MT_RXINFO_PN_LEN_MASK,
    )

    /**
     * Parses a post-M4 RX URB for:
     *   1. RxFrameFlags on every Data/relevant frame handled (never logging key bytes or PN).
     *   2. Group Key M1 (either decrypted by HW or plaintext).
     *   3. ARP Reply (OPER=2, SPA == targetIpBytes) with DECRYPT=1, ICVERR=0, MICERR=0,
     *      accepting BOTH unicast (pairwise key) and broadcast (group key) replies from AP.
     *   4. AP Deauth/Disassoc frames.
     */
    fun parsePostM4RxBuffer(
        buffer: ByteArray,
        length: Int,
        chipMac: ByteArray,
        apBssid: ByteArray,
        targetIpBytes: ByteArray,
        wantGroupM1: Boolean,
        wantArpReply: Boolean,
    ): PostM4RxOutcome {
        require(chipMac.size == 6) { "chipMac must be 6 bytes" }
        require(apBssid.size == 6) { "apBssid must be 6 bytes" }
        require(targetIpBytes.size == 4) { "targetIpBytes must be 4 bytes" }

        val totalLen = length.coerceIn(0, buffer.size)
        if (totalLen == 0) {
            return PostM4RxOutcome(0, emptyList(), emptyList(), null, null, null)
        }

        var offset = 0
        var remaining = totalLen
        var frames = 0
        val handledFlags = mutableListOf<RxFrameFlags>()
        val dataFrameDiags = mutableListOf<DataFrameDiag>()
        var groupM1: Mt7601uWpa2Frames.ParsedEapolKey? = null
        var arpReply: ArpReplyMatch? = null
        var deauthReason: Int? = null

        while (remaining >= Mt7601uPassiveScanner.MT_RX_MIN_SEG_LEN) {
            val dmaLen = Mt7601uProtocol.decodeLe16(buffer, offset)
            if (dmaLen == 0 ||
                (dmaLen and 0x03) != 0 ||
                dmaLen < Mt7601uPassiveScanner.MT_RX_MIN_SEG_LEN ||
                dmaLen + Mt7601uPassiveScanner.MT_DMA_HDRS > remaining
            ) {
                break
            }

            val segLen = Mt7601uPassiveScanner.MT_DMA_HDRS + dmaLen
            val fceInfo = Mt7601uProtocol.decodeLe32(
                buffer,
                offset + segLen - Mt7601uPassiveScanner.MT_FCE_INFO_LEN,
            )
            val pktType = (fceInfo ushr Mt7601uPassiveScanner.MT_RXD_INFO_TYPE_SHIFT) and
                Mt7601uPassiveScanner.MT_RXD_INFO_TYPE_MASK

            if (pktType == Mt7601uPassiveScanner.DMA_PACKET) {
                frames++
                val rxwiOffset = offset + Mt7601uPassiveScanner.MT_DMA_HDR_LEN
                val rxinfo = Mt7601uProtocol.decodeLe32(buffer, rxwiOffset + 0)
                val ctl = Mt7601uProtocol.decodeLe32(buffer, rxwiOffset + 4)
                val trueLen = (ctl ushr Mt7601uPassiveScanner.MT_RXWI_CTL_MPDU_LEN_SHIFT) and
                    Mt7601uPassiveScanner.MT_RXWI_CTL_MPDU_LEN_MASK
                val mpduOffset = rxwiOffset + Mt7601uPassiveScanner.MT_RXWI_SIZE
                val mpduAvail = segLen - Mt7601uPassiveScanner.MT_DMA_HDR_LEN -
                    Mt7601uPassiveScanner.MT_RXWI_SIZE - Mt7601uPassiveScanner.MT_FCE_INFO_LEN

                if ((rxinfo and Mt7601uPassiveScanner.MT_RXINFO_CRCERR) == 0 &&
                    trueLen in 24..mpduAvail &&
                    mpduOffset + 24 <= buffer.size
                ) {
                    val fc = Mt7601uProtocol.decodeLe16(buffer, mpduOffset)
                    val fType = (fc ushr 2) and 0x03
                    val fSubtype = (fc ushr 4) and 0x0F
                    val hasL2Pad = (rxinfo and Mt7601uPassiveScanner.MT_RXINFO_L2PAD) != 0
                    val isToUs = macEquals(buffer, mpduOffset + 4, chipMac)
                    val isBroadcast = macEquals(buffer, mpduOffset + 4, BROADCAST_MAC)
                    val isFromApTa = macEquals(buffer, mpduOffset + 10, apBssid)

                    if (fType == Mt7601uWpa2Frames.IEEE80211_FTYPE_MGMT &&
                        isToUs &&
                        (isFromApTa || macEquals(buffer, mpduOffset + 16, apBssid)) &&
                        (fSubtype == Mt7601uWpa2Frames.IEEE80211_STYPE_DEAUTH || fSubtype == Mt7601uWpa2Frames.IEEE80211_STYPE_DISASSOC)
                    ) {
                        val flags = decodeRxFlags(rxinfo, trueLen)
                        handledFlags += flags
                        val hdrLen = 24 + if ((fc and 0x8000) != 0) 4 else 0
                        val padBytes = if (hasL2Pad) 2 else 0
                        val bodyOffset = mpduOffset + hdrLen + padBytes
                        val bodyLen = trueLen - hdrLen
                        if (bodyLen >= 2 && bodyOffset + 2 <= buffer.size && deauthReason == null) {
                            deauthReason = Mt7601uProtocol.decodeLe16(buffer, bodyOffset)
                        }
                    } else if (fType == Mt7601uWpa2Frames.IEEE80211_FTYPE_DATA) {
                        val flags = decodeRxFlags(rxinfo, trueLen)
                        val isProtected = (fc and FC_PROTECTED_BIT) != 0
                        val hdr24Hex = formatHexBytes(buffer, mpduOffset, mpduOffset + 24)
                        dataFrameDiags += DataFrameDiag(
                            flags = flags,
                            isProtected = isProtected,
                            header24Hex = hdr24Hex,
                        )
                        handledFlags += flags

                        if (isFromApTa &&
                            (isToUs || isBroadcast) &&
                            (fSubtype and 0x04) == 0 // ignore Null/QoS-Null frames for payload parsing
                        ) {
                            val hdrLen = Mt7601uWpa2Frames.computeDataHdrLen(fc, fSubtype)
                            val padBytes = if (hasL2Pad) 2 else 0

                            // When PN_LEN != 0 and Protected=1, hardware left an 8-byte CCMP/TKIP IV header before LLC.
                            // Check direct payload first, and if PN_LEN != 0, also check +8B offset (never logging PN!).
                            val baseBodyOffset = mpduOffset + hdrLen + padBytes
                            val baseBodyLen = trueLen - hdrLen
                            val ivCandidateShifts = if (flags.pnLen != 0 && isProtected) intArrayOf(8, 0) else intArrayOf(0)

                            if (wantGroupM1 && isToUs && groupM1 == null && !flags.icvErr && !flags.micErr) {
                                for (ivShift in ivCandidateShifts) {
                                    val parsed = parseEapolAtOffset(
                                        buffer = buffer,
                                        bodyOffset = baseBodyOffset + ivShift,
                                        bodyLen = baseBodyLen - ivShift,
                                        mpduAvailRemaining = mpduAvail - (hdrLen + padBytes + ivShift),
                                    )
                                    if (parsed != null) {
                                        if (isGroupKeyMessage1(parsed)) {
                                            groupM1 = parsed
                                            break
                                        } else {
                                            parsed.zeroSensitive()
                                        }
                                    }
                                }
                            }

                            if (wantArpReply &&
                                arpReply == null &&
                                flags.decrypt &&
                                !flags.icvErr &&
                                !flags.micErr
                            ) {
                                for (ivShift in ivCandidateShifts) {
                                    val matched = parseArpReplyAtOffset(
                                        buffer = buffer,
                                        bodyOffset = baseBodyOffset + ivShift,
                                        bodyLen = baseBodyLen - ivShift,
                                        mpduAvailRemaining = mpduAvail - (hdrLen + padBytes + ivShift),
                                        targetIpBytes = targetIpBytes,
                                        isBroadcast = isBroadcast,
                                        flags = flags,
                                    )
                                    if (matched != null) {
                                        arpReply = matched
                                        break
                                    }
                                }
                            }
                        }
                    }
                }
            }

            offset += segLen
            remaining -= segLen
        }

        return PostM4RxOutcome(
            framesInUrb = frames,
            handledRxFlags = handledFlags,
            dataFrameDiags = dataFrameDiags,
            groupM1 = groupM1,
            arpReply = arpReply,
            mgmtDeauthReason = deauthReason,
        )
    }

    private fun parseEapolAtOffset(
        buffer: ByteArray,
        bodyOffset: Int,
        bodyLen: Int,
        mpduAvailRemaining: Int,
    ): Mt7601uWpa2Frames.ParsedEapolKey? {
        if (bodyLen < Mt7601uWpa2Frames.LLC_SNAP_EAPOL.size + 4 + Mt7601uWpa2Frames.EAPOL_KEY_BODY_FIXED_LEN) return null
        if (bodyLen > mpduAvailRemaining || bodyOffset < 0 || bodyOffset + bodyLen > buffer.size) return null

        for (i in Mt7601uWpa2Frames.LLC_SNAP_EAPOL.indices) {
            if (buffer[bodyOffset + i] != Mt7601uWpa2Frames.LLC_SNAP_EAPOL[i]) return null
        }

        val eapolOffset = bodyOffset + Mt7601uWpa2Frames.LLC_SNAP_EAPOL.size
        val eapolAvail = bodyLen - Mt7601uWpa2Frames.LLC_SNAP_EAPOL.size
        val eapolVersion = buffer[eapolOffset].toInt() and 0xFF
        val eapolType = buffer[eapolOffset + 1].toInt() and 0xFF
        val eapolBodyLen = decodeBe16(buffer, eapolOffset + 2)
        if (eapolType != Mt7601uWpa2Frames.EAPOL_TYPE_KEY ||
            eapolBodyLen < Mt7601uWpa2Frames.EAPOL_KEY_BODY_FIXED_LEN
        ) {
            return null
        }
        val totalEapolLen = 4 + eapolBodyLen
        if (totalEapolLen > eapolAvail || eapolOffset + totalEapolLen > buffer.size) return null

        val rawEapol = buffer.copyOfRange(eapolOffset, eapolOffset + totalEapolLen)
        val descType = rawEapol[4].toInt() and 0xFF
        val keyInfo = decodeBe16(rawEapol, 5)
        val keyLength = decodeBe16(rawEapol, 7)
        val replay = rawEapol.copyOfRange(
            Mt7601uWpa2Frames.EAPOL_KEY_REPLAY_OFFSET,
            Mt7601uWpa2Frames.EAPOL_KEY_REPLAY_OFFSET + Mt7601uWpa2Frames.EAPOL_KEY_REPLAY_LEN,
        )
        val nonce = rawEapol.copyOfRange(
            Mt7601uWpa2Frames.EAPOL_KEY_NONCE_OFFSET,
            Mt7601uWpa2Frames.EAPOL_KEY_NONCE_OFFSET + Mt7601uWpa2Frames.EAPOL_KEY_NONCE_LEN,
        )
        val mic = rawEapol.copyOfRange(
            Mt7601uWpa2Frames.EAPOL_KEY_MIC_OFFSET,
            Mt7601uWpa2Frames.EAPOL_KEY_MIC_OFFSET + Mt7601uWpa2Frames.EAPOL_KEY_MIC_LEN,
        )
        val keyDataLen = decodeBe16(rawEapol, Mt7601uWpa2Frames.EAPOL_KEY_DATA_LEN_OFFSET)
        if (Mt7601uWpa2Frames.EAPOL_KEY_BODY_FIXED_LEN + keyDataLen > eapolBodyLen) {
            nonce.fill(0)
            mic.fill(0)
            rawEapol.fill(0)
            return null
        }

        return Mt7601uWpa2Frames.ParsedEapolKey(
            eapolVersion = eapolVersion,
            eapolType = eapolType,
            bodyLength = eapolBodyLen,
            descriptorType = descType,
            keyInfo = keyInfo,
            keyLength = keyLength,
            replayCounter = replay,
            keyNonce = nonce,
            keyMic = mic,
            keyDataLength = keyDataLen,
            rawEapolBytes = rawEapol,
        )
    }

    private fun parseArpReplyAtOffset(
        buffer: ByteArray,
        bodyOffset: Int,
        bodyLen: Int,
        mpduAvailRemaining: Int,
        targetIpBytes: ByteArray,
        isBroadcast: Boolean,
        flags: RxFrameFlags,
    ): ArpReplyMatch? {
        if (bodyLen < LLC_SNAP_ARP.size + ARP_PAYLOAD_LEN) return null
        if (bodyLen > mpduAvailRemaining || bodyOffset < 0 || bodyOffset + LLC_SNAP_ARP.size + ARP_PAYLOAD_LEN > buffer.size) {
            return null
        }

        for (i in LLC_SNAP_ARP.indices) {
            if (buffer[bodyOffset + i] != LLC_SNAP_ARP[i]) return null
        }

        val arpOff = bodyOffset + LLC_SNAP_ARP.size
        val htype = decodeBe16(buffer, arpOff + 0)
        val ptype = decodeBe16(buffer, arpOff + 2)
        val hlen = buffer[arpOff + 4].toInt() and 0xFF
        val plen = buffer[arpOff + 5].toInt() and 0xFF
        val oper = decodeBe16(buffer, arpOff + 6)
        if (htype != ARP_HTYPE_ETHERNET || ptype != ARP_PTYPE_IPV4 || hlen != 6 || plen != 4 || oper != ARP_OPER_REPLY) {
            return null
        }

        // Verify SPA matches the router IP we probed
        for (i in 0 until 4) {
            if (buffer[arpOff + 14 + i] != targetIpBytes[i]) return null
        }

        return ArpReplyMatch(
            isBroadcast = isBroadcast,
            senderIp = formatIpv4(buffer, arpOff + 14),
            targetIp = formatIpv4(buffer, arpOff + 24),
            flags = flags,
        )
    }

    private fun macEquals(buffer: ByteArray, offset: Int, mac: ByteArray): Boolean {
        if (offset < 0 || offset + 6 > buffer.size) return false
        for (i in 0 until 6) {
            if (buffer[offset + i] != mac[i]) return false
        }
        return true
    }

    private fun decodeBe16(buf: ByteArray, offset: Int): Int =
        ((buf[offset].toInt() and 0xFF) shl 8) or (buf[offset + 1].toInt() and 0xFF)

    private fun writeBe16(dest: ByteArray, offset: Int, value: Int) {
        dest[offset] = ((value ushr 8) and 0xFF).toByte()
        dest[offset + 1] = (value and 0xFF).toByte()
    }

    private fun writeLe16(dest: ByteArray, offset: Int, value: Int) {
        dest[offset] = (value and 0xFF).toByte()
        dest[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    }
}
