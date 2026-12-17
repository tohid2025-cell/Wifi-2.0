package com.example.usb

/**
 * Pure IEEE 802.11 management frame builders, TX/RX parsers, and TX_STAT_FIFO decoders
 * for Step 14 (Open Authentication + Association with AP "Tawhid").
 *
 * Strictly matches Linux mainline drivers/net/wireless/mediatek/mt7601u/:
 *   - dma.h / dma.c / mac.h / mac.c / tx.c / regs.h / main.c
 */
object Mt7601uMgmtFrames {

    const val TARGET_SSID = "Tawhid"
    const val STA_WCID_IDX = 1
    const val DEFAULT_LISTEN_INTERVAL = 10

    // MT_TX_STAT_FIFO (0x1718) bitfields (regs.h:510-517, mac.c:157-172)
    const val MT_TX_STAT_FIFO_VALID = 1 shl 0
    const val MT_TX_STAT_FIFO_PID_SHIFT = 1
    const val MT_TX_STAT_FIFO_PID_MASK = 0x0F
    const val MT_TX_STAT_FIFO_SUCCESS = 1 shl 5
    const val MT_TX_STAT_FIFO_AGGR = 1 shl 6
    const val MT_TX_STAT_FIFO_ACKREQ = 1 shl 7
    const val MT_TX_STAT_FIFO_WCID_SHIFT = 8
    const val MT_TX_STAT_FIFO_WCID_MASK = 0xFF
    const val MT_TX_STAT_FIFO_RATE_SHIFT = 16
    const val MT_TX_STAT_FIFO_RATE_MASK = 0xFFFF

    // 802.11 Management subtypes & constants
    const val IEEE80211_FTYPE_MGMT = 0
    const val IEEE80211_STYPE_ASSOC_REQ = 0x0
    const val IEEE80211_STYPE_ASSOC_RESP = 0x1
    const val IEEE80211_STYPE_PROBE_RESP = 0x5
    const val IEEE80211_STYPE_BEACON = 0x8
    const val IEEE80211_STYPE_DISASSOC = 0xA
    const val IEEE80211_STYPE_AUTH = 0xB
    const val IEEE80211_STYPE_DEAUTH = 0xC

    const val WLAN_CAPABILITY_ESS = 0x0001
    const val WLAN_CAPABILITY_PRIVACY = 0x0010
    const val WLAN_CAPABILITY_SHORT_PREAMBLE = 0x0020
    const val WLAN_CAPABILITY_SHORT_SLOT_TIME = 0x0400

    const val WLAN_AUTH_OPEN = 0
    const val WLAN_REASON_DEAUTH_LEAVING = 3
    const val DEFAULT_LEGACY_BASIC_RATE = 0x0000013F // mac_common_vals (initvals.h)

    data class ApCandidate(
        val ssid: String,
        val bssidBytes: ByteArray,
        val bssidString: String,
        val channel: Int,
        val rssiDbm: Int,
        val capInfo: Int,
        val beaconInterval: Int,
        val basicRatesMask: Int,
        val supportedRates: ByteArray,
        val extendedRates: ByteArray,
    ) {
        val privacyEnabled: Boolean get() = (capInfo and WLAN_CAPABILITY_PRIVACY) != 0
        val shortPreamble: Boolean get() = (capInfo and WLAN_CAPABILITY_SHORT_PREAMBLE) != 0
        val shortSlot: Boolean get() = (capInfo and WLAN_CAPABILITY_SHORT_SLOT_TIME) != 0

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is ApCandidate) return false
            return ssid == other.ssid &&
                bssidBytes.contentEquals(other.bssidBytes) &&
                channel == other.channel &&
                rssiDbm == other.rssiDbm &&
                capInfo == other.capInfo &&
                beaconInterval == other.beaconInterval &&
                basicRatesMask == other.basicRatesMask &&
                supportedRates.contentEquals(other.supportedRates) &&
                extendedRates.contentEquals(other.extendedRates)
        }

        override fun hashCode(): Int {
            var r = ssid.hashCode()
            r = 31 * r + bssidBytes.contentHashCode()
            r = 31 * r + channel
            r = 31 * r + rssiDbm
            r = 31 * r + capInfo
            r = 31 * r + beaconInterval
            r = 31 * r + basicRatesMask
            r = 31 * r + supportedRates.contentHashCode()
            r = 31 * r + extendedRates.contentHashCode()
            return r
        }
    }

    data class DiscoveryParseOutcome(
        val framesInUrb: Int,
        val candidates: List<ApCandidate>,
        val firstFrameSample64: String?,
        val seenAps: List<ApCandidate> = candidates,
    )

    fun isSsidMatch(beaconSsid: String, targetSsid: String): Boolean {
        val normalizedTarget = targetSsid.trim()
        return normalizedTarget.isNotEmpty() && beaconSsid.trim() == normalizedTarget
    }

    data class TxStatDecoded(
        val raw: Int,
        val valid: Boolean,
        val pktId: Int,
        val success: Boolean,
        val aggr: Boolean,
        val ackReq: Boolean,
        val wcid: Int,
        val rate: Int,
    ) {
        fun toEntry(): Mt7601uTxStatEntry = Mt7601uTxStatEntry(
            raw = raw,
            pktId = pktId,
            success = success,
            ackReq = ackReq,
            wcid = wcid,
            rate = rate,
        )
    }

    data class AuthResponseMatch(
        val authAlg: Int,
        val authSeq: Int,
        val statusCode: Int,
        val rawHex64: String,
    )

    data class AuthParseOutcome(
        val framesInUrb: Int,
        val authResponse: AuthResponseMatch?,
        val unexpectedSubtype: Int? = null,
        val unexpectedDetail: String? = null,
        val unexpectedHex64: String? = null,
    )

    data class AssocResponseMatch(
        val capInfo: Int,
        val statusCode: Int,
        val rawAid: Int,
        val aid: Int,
        val rawHex64: String,
        val hasHtCapIe: Boolean = false,
        val hasHtOpIe: Boolean = false,
        val htOpMode: Int? = null,
    )

    data class AssocParseOutcome(
        val framesInUrb: Int,
        val assocResponse: AssocResponseMatch?,
        val unexpectedSubtype: Int? = null,
        val unexpectedDetail: String? = null,
        val unexpectedHex64: String? = null,
    )

    fun decodeTxStatFifo(raw: Int): TxStatDecoded {
        return TxStatDecoded(
            raw = raw,
            valid = (raw and MT_TX_STAT_FIFO_VALID) != 0,
            pktId = (raw ushr MT_TX_STAT_FIFO_PID_SHIFT) and MT_TX_STAT_FIFO_PID_MASK,
            success = (raw and MT_TX_STAT_FIFO_SUCCESS) != 0,
            aggr = (raw and MT_TX_STAT_FIFO_AGGR) != 0,
            ackReq = (raw and MT_TX_STAT_FIFO_ACKREQ) != 0,
            wcid = (raw ushr MT_TX_STAT_FIFO_WCID_SHIFT) and MT_TX_STAT_FIFO_WCID_MASK,
            rate = (raw ushr MT_TX_STAT_FIFO_RATE_SHIFT) and MT_TX_STAT_FIFO_RATE_MASK,
        )
    }

    /**
     * Builds the complete USB bulk-OUT frame per Linux tx.c + dma.c:
     *   [4B TXINFO] + [20B mt76_txwi] + [optional 2B hdr pad] + [mpdu] + [4B pad] + [4B zero trailer]
     * Defaults to ackCtl = REQ|NSEQ (0x03) and wcid = 1 for unicast AP management frames.
     */
    fun buildTxPacketWithAck(
        mpdu: ByteArray,
        hdrLen: Int = 24,
        rateCtl: Int = 0x0000, // MT_PHY_TYPE_CCK(0) | BW20(0) | MCS=0 (1 Mbps)
        ackCtl: Int = Mt7601uActiveScanner.MT_TXWI_ACK_CTL_REQ or Mt7601uActiveScanner.MT_TXWI_ACK_CTL_NSEQ,
        wcid: Int = STA_WCID_IDX,
        pktId: Int = 1,
        wiv: Boolean = true,
        qsel: Int = Mt7601uActiveScanner.MT_QSEL_EDCA,
        flags: Int = 0,
    ): ByteArray {
        require(mpdu.size >= 24) { "MPDU must be at least 24 bytes" }
        val hdrPad = if ((hdrLen % 4) != 0) 2 else 0
        val innerUnpaddedLen = Mt7601uActiveScanner.MT_TXWI_SIZE + hdrPad + mpdu.size
        val innerRounded = (innerUnpaddedLen + 3) and 3.inv()
        val withTxInfoLen = 4 + innerUnpaddedLen
        val totalLen = ((withTxInfoLen + 3) and 3.inv()) + 4

        val buf = ByteArray(totalLen)
        var txInfo = (innerRounded and Mt7601uActiveScanner.MT_TXD_INFO_LEN_MASK) or
            Mt7601uActiveScanner.MT_TXD_PKT_INFO_80211 or
            ((qsel and 0x03) shl Mt7601uActiveScanner.MT_TXD_PKT_INFO_QSEL_SHIFT) or
            ((Mt7601uActiveScanner.WLAN_PORT and 0x07) shl Mt7601uActiveScanner.MT_TXD_INFO_D_PORT_SHIFT) or
            ((Mt7601uActiveScanner.DMA_PACKET and 0x03) shl Mt7601uActiveScanner.MT_TXD_INFO_TYPE_SHIFT)
        if (wiv) {
            txInfo = txInfo or Mt7601uActiveScanner.MT_TXD_PKT_INFO_WIV
        }
        Mt7601uProtocol.writeLe32(buf, 0, txInfo)

        val txwiOff = 4
        writeLe16(buf, txwiOff + 0, flags and 0xFFFF)
        writeLe16(buf, txwiOff + 2, rateCtl and 0xFFFF)
        buf[txwiOff + 4] = (ackCtl and 0xFF).toByte()
        buf[txwiOff + 5] = (wcid and 0xFF).toByte()
        val clampedPktId = pktId.coerceIn(1, 15)
        val lenCtl = (mpdu.size and Mt7601uActiveScanner.MT_TXWI_LEN_BYTE_CNT_MASK) or
            ((clampedPktId and 0x0F) shl Mt7601uActiveScanner.MT_TXWI_LEN_PKTID_SHIFT)
        writeLe16(buf, txwiOff + 6, lenCtl)

        if (hdrPad == 0) {
            mpdu.copyInto(buf, destinationOffset = txwiOff + Mt7601uActiveScanner.MT_TXWI_SIZE)
        } else {
            mpdu.copyInto(
                buf,
                destinationOffset = txwiOff + Mt7601uActiveScanner.MT_TXWI_SIZE,
                startIndex = 0,
                endIndex = hdrLen,
            )
            mpdu.copyInto(
                buf,
                destinationOffset = txwiOff + Mt7601uActiveScanner.MT_TXWI_SIZE + hdrLen + 2,
                startIndex = hdrLen,
            )
        }
        return buf
    }

    /**
     * IEEE 802.11 Open System Authentication Request (30B):
     *   - 24B Mgmt header: FC=0x00B0, Dur=0, A1=apBssid, A2=chipMac, A3=apBssid, Seq=0 (HW assigns).
     *   - 6B Auth body: authAlg=0 (Open), authSeq=1, statusCode=0.
     */
    fun buildAuthRequestMpdu(apBssid: ByteArray, chipMac: ByteArray): ByteArray {
        require(apBssid.size == 6) { "apBssid must be 6 bytes" }
        require(chipMac.size == 6) { "chipMac must be 6 bytes" }
        val mpdu = ByteArray(30)
        mpdu[0] = 0xB0.toByte()
        mpdu[1] = 0x00
        mpdu[2] = 0x00
        mpdu[3] = 0x00
        apBssid.copyInto(mpdu, destinationOffset = 4)
        chipMac.copyInto(mpdu, destinationOffset = 10)
        apBssid.copyInto(mpdu, destinationOffset = 16)
        mpdu[22] = 0x00
        mpdu[23] = 0x00
        // Auth Algorithm = 0x0000 (Open System)
        writeLe16(mpdu, 24, WLAN_AUTH_OPEN)
        // Auth Transaction Sequence Number = 0x0001
        writeLe16(mpdu, 26, 1)
        // Status Code = 0x0000
        writeLe16(mpdu, 28, 0)
        return mpdu
    }

    /**
     * IEEE 802.11 Association Request MPDU (NO HT Caps IE 45):
     *   - 24B Mgmt header: FC=0x0000, Dur=0, A1=apBssid, A2=chipMac, A3=apBssid, Seq=0.
     *   - 4B Fixed fields: Capability Info (ESS=1, Privacy=0, matching short preamble/slot) + Listen Interval.
     *   - Tag 0: SSID IE
     *   - Tag 1: Supported Rates IE (from AP beacon, fallback 1/2/5.5/11 Mbps basic)
     *   - Tag 50 (optional): Extended Supported Rates IE (if present in AP beacon)
     *   - Explicitly omits HT Capabilities IE (45).
     */
    fun buildAssocRequestMpdu(
        apBssid: ByteArray,
        chipMac: ByteArray,
        apCapInfo: Int,
        listenInterval: Int = DEFAULT_LISTEN_INTERVAL,
        ssid: String = TARGET_SSID,
        supportedRates: ByteArray = byteArrayOf(),
        extendedRates: ByteArray = byteArrayOf(),
    ): ByteArray {
        require(apBssid.size == 6) { "apBssid must be 6 bytes" }
        require(chipMac.size == 6) { "chipMac must be 6 bytes" }

        val ssidBytes = ssid.toByteArray(Charsets.UTF_8).let {
            if (it.size > 32) it.copyOf(32) else it
        }
        val suppRates = if (supportedRates.isNotEmpty()) {
            supportedRates.copyOf(minOf(supportedRates.size, 8))
        } else {
            byteArrayOf(0x82.toByte(), 0x84.toByte(), 0x8B.toByte(), 0x96.toByte())
        }
        val extRates = extendedRates.copyOf(minOf(extendedRates.size, 16))

        val extIeSize = if (extRates.isNotEmpty()) 2 + extRates.size else 0
        val totalLen = 24 + 4 + (2 + ssidBytes.size) + (2 + suppRates.size) + extIeSize
        val mpdu = ByteArray(totalLen)

        // Frame Control: type=0 (Mgmt), subtype=0 (Association Request) => 0x0000
        mpdu[0] = 0x00
        mpdu[1] = 0x00
        mpdu[2] = 0x00
        mpdu[3] = 0x00
        apBssid.copyInto(mpdu, destinationOffset = 4)
        chipMac.copyInto(mpdu, destinationOffset = 10)
        apBssid.copyInto(mpdu, destinationOffset = 16)
        mpdu[22] = 0x00
        mpdu[23] = 0x00

        // Capability Info: ESS=1, Privacy=0, copy Short Preamble & Short Slot bits from AP
        val reqCap = WLAN_CAPABILITY_ESS or
            (apCapInfo and (WLAN_CAPABILITY_SHORT_PREAMBLE or WLAN_CAPABILITY_SHORT_SLOT_TIME))
        writeLe16(mpdu, 24, reqCap)
        writeLe16(mpdu, 26, listenInterval and 0xFFFF)

        var pos = 28
        // Tag 0: SSID
        mpdu[pos++] = 0x00
        mpdu[pos++] = ssidBytes.size.toByte()
        ssidBytes.copyInto(mpdu, destinationOffset = pos)
        pos += ssidBytes.size

        // Tag 1: Supported Rates
        mpdu[pos++] = 0x01
        mpdu[pos++] = suppRates.size.toByte()
        suppRates.copyInto(mpdu, destinationOffset = pos)
        pos += suppRates.size

        // Tag 50: Extended Supported Rates (only if AP advertised them)
        if (extRates.isNotEmpty()) {
            mpdu[pos++] = 50
            mpdu[pos++] = extRates.size.toByte()
            extRates.copyInto(mpdu, destinationOffset = pos)
        }
        return mpdu
    }

    /**
     * IEEE 802.11 Deauthentication MPDU (26B):
     *   - 24B Mgmt header: FC=0x00C0, Dur=0, A1=apBssid, A2=chipMac, A3=apBssid, Seq=0.
     *   - 2B Reason code (default 3 = Deauthenticated because sending STA is leaving).
     */
    fun buildDeauthMpdu(
        apBssid: ByteArray,
        chipMac: ByteArray,
        reasonCode: Int = WLAN_REASON_DEAUTH_LEAVING,
    ): ByteArray {
        require(apBssid.size == 6) { "apBssid must be 6 bytes" }
        require(chipMac.size == 6) { "chipMac must be 6 bytes" }
        val mpdu = ByteArray(26)
        mpdu[0] = 0xC0.toByte()
        mpdu[1] = 0x00
        mpdu[2] = 0x00
        mpdu[3] = 0x00
        apBssid.copyInto(mpdu, destinationOffset = 4)
        chipMac.copyInto(mpdu, destinationOffset = 10)
        apBssid.copyInto(mpdu, destinationOffset = 16)
        mpdu[22] = 0x00
        mpdu[23] = 0x00
        writeLe16(mpdu, 24, reasonCode and 0xFFFF)
        return mpdu
    }

    fun macBytesToBssidDw0(mac: ByteArray): Int {
        require(mac.size == 6) { "mac must be 6 bytes" }
        return Mt7601uMacInitializer.buildMacAddrDw0(mac)
    }

    fun macBytesToBssidDw1(mac: ByteArray): Int {
        require(mac.size == 6) { "mac must be 6 bytes" }
        return Mt7601uMacInitializer.buildMacAddrDw1(mac)
    }

    fun computeBasicRatesMask(supportedRates: ByteArray, extendedRates: ByteArray): Int {
        var mask = 0
        fun applyByte(b: Byte) {
            val u = b.toInt() and 0xFF
            if ((u and 0x80) == 0) return
            val bit = when (u and 0x7F) {
                2 -> 0    // 1 Mbps
                4 -> 1    // 2 Mbps
                11 -> 2   // 5.5 Mbps
                22 -> 3   // 11 Mbps
                12 -> 4   // 6 Mbps
                18 -> 5   // 9 Mbps
                24 -> 6   // 12 Mbps
                36 -> 7   // 18 Mbps
                48 -> 8   // 24 Mbps
                72 -> 9   // 36 Mbps
                96 -> 10  // 48 Mbps
                108 -> 11 // 54 Mbps
                else -> -1
            }
            if (bit >= 0) {
                mask = mask or (1 shl bit)
            }
        }
        supportedRates.forEach(::applyByte)
        extendedRates.forEach(::applyByte)
        return if (mask != 0) mask else DEFAULT_LEGACY_BASIC_RATE
    }

    fun parseBeaconOrProbeBufferForTargetAp(
        buffer: ByteArray,
        length: Int,
        targetSsid: String = TARGET_SSID,
        tunedChannel: Int,
        lnaGain: Int,
        rssiOffset0: Int,
    ): DiscoveryParseOutcome {
        val totalLen = length.coerceIn(0, buffer.size)
        if (totalLen == 0) return DiscoveryParseOutcome(0, emptyList(), null)

        var offset = 0
        var remaining = totalLen
        var frames = 0
        val matches = mutableListOf<ApCandidate>()
        val seenAps = mutableListOf<ApCandidate>()
        var firstHex64: String? = null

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
                if (firstHex64 == null) {
                    firstHex64 = Mt7601uPassiveScanner.formatHex64(buffer, offset, segLen)
                }

                val rxwiOffset = offset + Mt7601uPassiveScanner.MT_DMA_HDR_LEN
                val rxinfo = Mt7601uProtocol.decodeLe32(buffer, rxwiOffset + 0)
                val ctl = Mt7601uProtocol.decodeLe32(buffer, rxwiOffset + 4)
                val rate = Mt7601uProtocol.decodeLe16(buffer, rxwiOffset + 10)
                val ant = buffer[rxwiOffset + 17].toInt() and 0xFF
                val gain = buffer[rxwiOffset + 18].toInt() and 0xFF

                val trueLen = (ctl ushr Mt7601uPassiveScanner.MT_RXWI_CTL_MPDU_LEN_SHIFT) and
                    Mt7601uPassiveScanner.MT_RXWI_CTL_MPDU_LEN_MASK
                val mpduOffset = rxwiOffset + Mt7601uPassiveScanner.MT_RXWI_SIZE
                val mpduAvail = segLen - Mt7601uPassiveScanner.MT_DMA_HDR_LEN -
                    Mt7601uPassiveScanner.MT_RXWI_SIZE - Mt7601uPassiveScanner.MT_FCE_INFO_LEN

                if ((rxinfo and Mt7601uPassiveScanner.MT_RXINFO_CRCERR) == 0 && trueLen in 24..mpduAvail) {
                    val hasL2Pad = (rxinfo and Mt7601uPassiveScanner.MT_RXINFO_L2PAD) != 0
                    val rssi = Mt7601uPassiveScanner.calculateRssi(
                        rate = rate,
                        antByte = ant,
                        gainByte = gain,
                        lnaGain = lnaGain,
                        rssiOffset0 = rssiOffset0,
                    )
                    parseBeaconOrProbeMpdu(
                        buffer = buffer,
                        mpduOffset = mpduOffset,
                        mpduAvail = mpduAvail,
                        trueLen = trueLen,
                        hasL2Pad = hasL2Pad,
                        targetSsid = targetSsid,
                        tunedChannel = tunedChannel,
                        rssiDbm = rssi,
                        filterByTargetSsid = false,
                    )?.let { ap ->
                        seenAps += ap
                        if (isSsidMatch(ap.ssid, targetSsid)) {
                            matches += ap
                        }
                    }
                }
            }

            offset += segLen
            remaining -= segLen
        }

        if (frames == 0 && firstHex64 == null && totalLen > 0) {
            firstHex64 = Mt7601uPassiveScanner.formatHex64(buffer, 0, totalLen)
        }

        return DiscoveryParseOutcome(
            framesInUrb = frames,
            candidates = matches,
            firstFrameSample64 = firstHex64,
            seenAps = seenAps,
        )
    }

    fun parseBeaconOrProbeMpdu(
        buffer: ByteArray,
        mpduOffset: Int,
        mpduAvail: Int,
        trueLen: Int,
        hasL2Pad: Boolean,
        targetSsid: String = TARGET_SSID,
        tunedChannel: Int,
        rssiDbm: Int,
        filterByTargetSsid: Boolean = true,
    ): ApCandidate? {
        if (trueLen < 24 || mpduOffset + 24 > buffer.size) return null
        val fc = Mt7601uProtocol.decodeLe16(buffer, mpduOffset)
        val frameType = (fc ushr 2) and 0x03
        val frameSubtype = (fc ushr 4) and 0x0F
        if (frameType != IEEE80211_FTYPE_MGMT ||
            (frameSubtype != IEEE80211_STYPE_BEACON && frameSubtype != IEEE80211_STYPE_PROBE_RESP)
        ) {
            return null
        }

        val hdrLen = 24 + if ((fc and 0x8000) != 0) 4 else 0
        val padBytes = if (hasL2Pad) 2 else 0
        val bodyOffset = mpduOffset + hdrLen + padBytes
        val bodyLen = trueLen - hdrLen
        if (bodyLen < 12 || hdrLen + padBytes + bodyLen > mpduAvail || bodyOffset + bodyLen > buffer.size) {
            return null
        }

        val bssidBytes = buffer.copyOfRange(mpduOffset + 16, mpduOffset + 22)
        val bssidString = Mt7601uMacInitializer.formatMacBytes(bssidBytes)
        val beaconInterval = Mt7601uProtocol.decodeLe16(buffer, bodyOffset + 8)
        val capInfo = Mt7601uProtocol.decodeLe16(buffer, bodyOffset + 10)

        var iePos = bodyOffset + 12
        val ieEnd = bodyOffset + bodyLen
        var ssid: String? = null
        var dsChannel: Int? = null
        var htPrimaryChannel: Int? = null
        var suppRates = byteArrayOf()
        var extRates = byteArrayOf()

        while (iePos + 2 <= ieEnd) {
            val tag = buffer[iePos].toInt() and 0xFF
            val ieLen = buffer[iePos + 1].toInt() and 0xFF
            iePos += 2
            if (iePos + ieLen > ieEnd) break

            when (tag) {
                0 -> {
                    if (ssid == null) {
                        ssid = if (ieLen == 0) {
                            ""
                        } else {
                            buffer.copyOfRange(iePos, iePos + ieLen)
                                .toString(Charsets.UTF_8)
                                .trimEnd('\u0000')
                        }
                    }
                }
                1 -> {
                    if (suppRates.isEmpty() && ieLen > 0) {
                        suppRates = buffer.copyOfRange(iePos, iePos + ieLen)
                    }
                }
                3 -> {
                    if (ieLen == 1) {
                        val ch = buffer[iePos].toInt() and 0xFF
                        if (ch in 1..14) dsChannel = ch
                    }
                }
                50 -> {
                    if (extRates.isEmpty() && ieLen > 0) {
                        extRates = buffer.copyOfRange(iePos, iePos + ieLen)
                    }
                }
                61 -> {
                    if (ieLen >= 1) {
                        val ch = buffer[iePos].toInt() and 0xFF
                        if (ch in 1..14) htPrimaryChannel = ch
                    }
                }
            }
            iePos += ieLen
        }

        val resolvedSsid = ssid ?: return null
        if (filterByTargetSsid && !isSsidMatch(resolvedSsid, targetSsid)) return null

        return ApCandidate(
            ssid = resolvedSsid,
            bssidBytes = bssidBytes,
            bssidString = bssidString,
            channel = dsChannel ?: htPrimaryChannel ?: tunedChannel,
            rssiDbm = rssiDbm,
            capInfo = capInfo,
            beaconInterval = beaconInterval,
            basicRatesMask = computeBasicRatesMask(suppRates, extRates),
            supportedRates = suppRates,
            extendedRates = extRates,
        )
    }

    fun parseAuthResponseBuffer(
        buffer: ByteArray,
        length: Int,
        chipMac: ByteArray,
        apBssid: ByteArray,
    ): AuthParseOutcome {
        require(chipMac.size == 6) { "chipMac must be 6 bytes" }
        require(apBssid.size == 6) { "apBssid must be 6 bytes" }
        val totalLen = length.coerceIn(0, buffer.size)
        if (totalLen == 0) return AuthParseOutcome(0, null)

        var offset = 0
        var remaining = totalLen
        var frames = 0
        var unexpectedSubtype: Int? = null
        var unexpectedDetail: String? = null
        var unexpectedHex64: String? = null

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
                    val isToUs = macEquals(buffer, mpduOffset + 4, chipMac)
                    val isFromAp = macEquals(buffer, mpduOffset + 10, apBssid) ||
                        macEquals(buffer, mpduOffset + 16, apBssid)

                    if (fType == IEEE80211_FTYPE_MGMT && isToUs && isFromAp) {
                        val hdrLen = 24 + if ((fc and 0x8000) != 0) 4 else 0
                        val padBytes = if ((rxinfo and Mt7601uPassiveScanner.MT_RXINFO_L2PAD) != 0) 2 else 0
                        val bodyOffset = mpduOffset + hdrLen + padBytes
                        val bodyLen = trueLen - hdrLen
                        val mpduHex64 = Mt7601uPassiveScanner.formatHex64(
                            buffer,
                            mpduOffset,
                            minOf(mpduAvail, buffer.size - mpduOffset),
                        )

                        if (fSubtype == IEEE80211_STYPE_AUTH &&
                            bodyLen >= 6 &&
                            hdrLen + padBytes + bodyLen <= mpduAvail &&
                            bodyOffset + 6 <= buffer.size
                        ) {
                            val alg = Mt7601uProtocol.decodeLe16(buffer, bodyOffset + 0)
                            val seq = Mt7601uProtocol.decodeLe16(buffer, bodyOffset + 2)
                            val status = Mt7601uProtocol.decodeLe16(buffer, bodyOffset + 4)
                            if (alg == WLAN_AUTH_OPEN && seq == 2) {
                                return AuthParseOutcome(
                                    framesInUrb = frames,
                                    authResponse = AuthResponseMatch(
                                        authAlg = alg,
                                        authSeq = seq,
                                        statusCode = status,
                                        rawHex64 = mpduHex64,
                                    ),
                                )
                            } else if (unexpectedHex64 == null) {
                                unexpectedSubtype = fSubtype
                                unexpectedDetail = "Auth frame alg=$alg seq=$seq status=$status (expected alg=0 seq=2)"
                                unexpectedHex64 = mpduHex64
                            }
                        } else if (fSubtype != IEEE80211_STYPE_BEACON && unexpectedHex64 == null) {
                            val reason = if (bodyLen >= 2 && bodyOffset + 2 <= buffer.size) {
                                Mt7601uProtocol.decodeLe16(buffer, bodyOffset)
                            } else {
                                null
                            }
                            unexpectedSubtype = fSubtype
                            unexpectedDetail = "Unexpected mgmt subtype=$fSubtype from AP" +
                                (reason?.let { " (code=$it)" } ?: "")
                            unexpectedHex64 = mpduHex64
                        }
                    }
                }
            }

            offset += segLen
            remaining -= segLen
        }

        return AuthParseOutcome(
            framesInUrb = frames,
            authResponse = null,
            unexpectedSubtype = unexpectedSubtype,
            unexpectedDetail = unexpectedDetail,
            unexpectedHex64 = unexpectedHex64,
        )
    }

    fun parseAssocResponseBuffer(
        buffer: ByteArray,
        length: Int,
        chipMac: ByteArray,
        apBssid: ByteArray,
    ): AssocParseOutcome {
        require(chipMac.size == 6) { "chipMac must be 6 bytes" }
        require(apBssid.size == 6) { "apBssid must be 6 bytes" }
        val totalLen = length.coerceIn(0, buffer.size)
        if (totalLen == 0) return AssocParseOutcome(0, null)

        var offset = 0
        var remaining = totalLen
        var frames = 0
        var unexpectedSubtype: Int? = null
        var unexpectedDetail: String? = null
        var unexpectedHex64: String? = null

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
                    val isToUs = macEquals(buffer, mpduOffset + 4, chipMac)
                    val isFromAp = macEquals(buffer, mpduOffset + 10, apBssid) ||
                        macEquals(buffer, mpduOffset + 16, apBssid)

                    if (fType == IEEE80211_FTYPE_MGMT && isToUs && isFromAp) {
                        val hdrLen = 24 + if ((fc and 0x8000) != 0) 4 else 0
                        val padBytes = if ((rxinfo and Mt7601uPassiveScanner.MT_RXINFO_L2PAD) != 0) 2 else 0
                        val bodyOffset = mpduOffset + hdrLen + padBytes
                        val bodyLen = trueLen - hdrLen
                        val mpduHex64 = Mt7601uPassiveScanner.formatHex64(
                            buffer,
                            mpduOffset,
                            minOf(mpduAvail, buffer.size - mpduOffset),
                        )

                        if (fSubtype == IEEE80211_STYPE_ASSOC_RESP &&
                            bodyLen >= 6 &&
                            hdrLen + padBytes + bodyLen <= mpduAvail &&
                            bodyOffset + 6 <= buffer.size
                        ) {
                            val cap = Mt7601uProtocol.decodeLe16(buffer, bodyOffset + 0)
                            val status = Mt7601uProtocol.decodeLe16(buffer, bodyOffset + 2)
                            val rawAid = Mt7601uProtocol.decodeLe16(buffer, bodyOffset + 4)
                            var hasHtCap = false
                            var hasHtOp = false
                            var htOpMode: Int? = null
                            var iePos = bodyOffset + 6
                            val ieEnd = (bodyOffset + bodyLen).coerceAtMost(buffer.size)
                            while (iePos + 2 <= ieEnd) {
                                val tag = buffer[iePos].toInt() and 0xFF
                                val ieLen = buffer[iePos + 1].toInt() and 0xFF
                                iePos += 2
                                if (iePos + ieLen > ieEnd) break
                                when (tag) {
                                    Mt7601uWpa2Frames.WLAN_EID_HT_CAP -> if (ieLen >= 26) hasHtCap = true
                                    Mt7601uWpa2Frames.WLAN_EID_HT_OP -> if (ieLen >= 22) {
                                        hasHtOp = true
                                        htOpMode = Mt7601uProtocol.decodeLe16(buffer, iePos + 2)
                                    }
                                }
                                iePos += ieLen
                            }
                            return AssocParseOutcome(
                                framesInUrb = frames,
                                assocResponse = AssocResponseMatch(
                                    capInfo = cap,
                                    statusCode = status,
                                    rawAid = rawAid,
                                    aid = rawAid and 0x3FFF,
                                    rawHex64 = mpduHex64,
                                    hasHtCapIe = hasHtCap,
                                    hasHtOpIe = hasHtOp,
                                    htOpMode = htOpMode,
                                ),
                            )
                        } else if (fSubtype != IEEE80211_STYPE_BEACON && unexpectedHex64 == null) {
                            val code = if (bodyLen >= 2 && bodyOffset + 2 <= buffer.size) {
                                Mt7601uProtocol.decodeLe16(buffer, bodyOffset)
                            } else {
                                null
                            }
                            unexpectedSubtype = fSubtype
                            unexpectedDetail = "Unexpected mgmt subtype=$fSubtype from AP" +
                                (code?.let { " (code=$it)" } ?: "")
                            unexpectedHex64 = mpduHex64
                        }
                    }
                }
            }

            offset += segLen
            remaining -= segLen
        }

        return AssocParseOutcome(
            framesInUrb = frames,
            assocResponse = null,
            unexpectedSubtype = unexpectedSubtype,
            unexpectedDetail = unexpectedDetail,
            unexpectedHex64 = unexpectedHex64,
        )
    }

    private fun macEquals(buffer: ByteArray, offset: Int, mac: ByteArray): Boolean {
        if (offset + 6 > buffer.size) return false
        for (i in 0 until 6) {
            if (buffer[offset + i] != mac[i]) return false
        }
        return true
    }

    private fun writeLe16(dest: ByteArray, offset: Int, value: Int) {
        dest[offset] = (value and 0xFF).toByte()
        dest[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    }
}
