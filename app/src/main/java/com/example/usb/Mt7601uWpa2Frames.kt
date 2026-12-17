package com.example.usb

import java.security.MessageDigest

/**
 * Pure IEEE 802.11 / 802.11i frame builders and parsers for Step 15b
 * (WPA2-PSK CCMP Association + 4-Way Handshake M1 -> M2 -> M3 MIC Verify).
 *
 * Security rule: NO key material (passphrase, PMK, PTK, KCK, KEK, TK, SNonce, ANonce)
 * is ever formatted into logs, summaries, or hex dumps.
 */
object Mt7601uWpa2Frames {

    const val WLAN_EID_SSID = 0
    const val WLAN_EID_SUPP_RATES = 1
    const val WLAN_EID_DS_PARAMS = 3
    const val WLAN_EID_ERP = 42
    const val WLAN_EID_HT_CAP = 45
    const val WLAN_EID_RSN = 48
    const val WLAN_EID_EXT_SUPP_RATES = 50
    const val WLAN_EID_HT_OP = 61

    const val RSN_VERSION = 1
    val OUI_IEEE_80211 = byteArrayOf(0x00, 0x0F, 0xAC.toByte())

    const val CIPHER_GROUP_CIPHER_USE = 0
    const val CIPHER_WEP40 = 1
    const val CIPHER_TKIP = 2
    const val CIPHER_CCMP = 4
    const val CIPHER_WEP104 = 5

    const val AKM_8021X = 1
    const val AKM_PSK = 2

    const val IEEE80211_FTYPE_MGMT = 0
    const val IEEE80211_FTYPE_DATA = 2

    const val IEEE80211_STYPE_BEACON = 0x8
    const val IEEE80211_STYPE_PROBE_RESP = 0x5
    const val IEEE80211_STYPE_DEAUTH = 0xC
    const val IEEE80211_STYPE_DISASSOC = 0xA

    val LLC_SNAP_EAPOL = byteArrayOf(
        0xAA.toByte(),
        0xAA.toByte(),
        0x03,
        0x00,
        0x00,
        0x00,
        0x88.toByte(),
        0x8E.toByte(),
    )

    const val EAPOL_TYPE_KEY = 0x03
    const val EAPOL_KEY_DESC_RSN = 0x02

    const val KEY_INFO_VERSION_MASK = 0x0007
    const val KEY_INFO_VERSION_HMAC_SHA1_AES = 2
    const val KEY_INFO_PAIRWISE = 1 shl 3
    const val KEY_INFO_INSTALL = 1 shl 6
    const val KEY_INFO_ACK = 1 shl 7
    const val KEY_INFO_MIC = 1 shl 8
    const val KEY_INFO_SECURE = 1 shl 9
    const val KEY_INFO_ERROR = 1 shl 10
    const val KEY_INFO_REQUEST = 1 shl 11
    const val KEY_INFO_ENCR_KEY_DATA = 1 shl 12

    // Canonical M2 Key Info: Version=2 (HMAC-SHA1-128 / AES) | Pairwise | Key MIC
    const val KEY_INFO_M2 = KEY_INFO_VERSION_HMAC_SHA1_AES or KEY_INFO_PAIRWISE or KEY_INFO_MIC // 0x010A

    const val EAPOL_KEY_BODY_FIXED_LEN = 95
    const val EAPOL_KEY_MIC_OFFSET = 81
    const val EAPOL_KEY_MIC_LEN = 16
    const val EAPOL_KEY_NONCE_OFFSET = 17
    const val EAPOL_KEY_NONCE_LEN = 32
    const val EAPOL_KEY_REPLAY_OFFSET = 9
    const val EAPOL_KEY_REPLAY_LEN = 8
    const val EAPOL_KEY_DATA_LEN_OFFSET = 97

    data class RsnInfo(
        val rawBody: ByteArray,
        val version: Int,
        val groupCipherType: Int?,
        val pairwiseCipherTypes: List<Int>,
        val akmTypes: List<Int>,
        val capabilities: Int?,
        val isValidWpa2PskCcmp: Boolean,
        val validationError: String?,
        val summaryText: String,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is RsnInfo) return false
            return rawBody.contentEquals(other.rawBody) &&
                version == other.version &&
                groupCipherType == other.groupCipherType &&
                pairwiseCipherTypes == other.pairwiseCipherTypes &&
                akmTypes == other.akmTypes &&
                capabilities == other.capabilities &&
                isValidWpa2PskCcmp == other.isValidWpa2PskCcmp &&
                validationError == other.validationError &&
                summaryText == other.summaryText
        }

        override fun hashCode(): Int {
            var r = rawBody.contentHashCode()
            r = 31 * r + version
            r = 31 * r + (groupCipherType ?: -1)
            r = 31 * r + pairwiseCipherTypes.hashCode()
            r = 31 * r + akmTypes.hashCode()
            r = 31 * r + (capabilities ?: -1)
            r = 31 * r + isValidWpa2PskCcmp.hashCode()
            r = 31 * r + (validationError?.hashCode() ?: 0)
            r = 31 * r + summaryText.hashCode()
            return r
        }
    }

    data class Wpa2ApCandidate(
        val ssid: String,
        val ssidRawBytes: ByteArray,
        val bssidBytes: ByteArray,
        val bssidString: String,
        val channel: Int,
        val rssiDbm: Int,
        val capInfo: Int,
        val beaconInterval: Int,
        val basicRatesMask: Int,
        val supportedRates: ByteArray,
        val extendedRates: ByteArray,
        val rsnInfo: RsnInfo?,
        val apSupportsHt: Boolean = false,
        val apHtSummary: String? = null,
        val erpUseProtection: Boolean = false,
        val htOpMode: Int? = null,
    ) {
        val privacyEnabled: Boolean get() = (capInfo and Mt7601uMgmtFrames.WLAN_CAPABILITY_PRIVACY) != 0
        val shortPreamble: Boolean get() = (capInfo and Mt7601uMgmtFrames.WLAN_CAPABILITY_SHORT_PREAMBLE) != 0
        val shortSlot: Boolean get() = (capInfo and Mt7601uMgmtFrames.WLAN_CAPABILITY_SHORT_SLOT_TIME) != 0

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Wpa2ApCandidate) return false
            return ssid == other.ssid &&
                ssidRawBytes.contentEquals(other.ssidRawBytes) &&
                bssidBytes.contentEquals(other.bssidBytes) &&
                channel == other.channel &&
                rssiDbm == other.rssiDbm &&
                capInfo == other.capInfo &&
                beaconInterval == other.beaconInterval &&
                basicRatesMask == other.basicRatesMask &&
                supportedRates.contentEquals(other.supportedRates) &&
                extendedRates.contentEquals(other.extendedRates) &&
                rsnInfo == other.rsnInfo &&
                apSupportsHt == other.apSupportsHt &&
                apHtSummary == other.apHtSummary &&
                erpUseProtection == other.erpUseProtection &&
                htOpMode == other.htOpMode
        }

        override fun hashCode(): Int {
            var r = ssid.hashCode()
            r = 31 * r + ssidRawBytes.contentHashCode()
            r = 31 * r + bssidBytes.contentHashCode()
            r = 31 * r + channel
            r = 31 * r + rssiDbm
            r = 31 * r + capInfo
            r = 31 * r + beaconInterval
            r = 31 * r + basicRatesMask
            r = 31 * r + supportedRates.contentHashCode()
            r = 31 * r + extendedRates.contentHashCode()
            r = 31 * r + (rsnInfo?.hashCode() ?: 0)
            r = 31 * r + apSupportsHt.hashCode()
            r = 31 * r + (apHtSummary?.hashCode() ?: 0)
            r = 31 * r + erpUseProtection.hashCode()
            r = 31 * r + (htOpMode ?: -1)
            return r
        }
    }

    data class Wpa2DiscoveryOutcome(
        val framesInUrb: Int,
        val candidates: List<Wpa2ApCandidate>,
        val seenAps: List<Wpa2ApCandidate>,
    )

    /**
     * Decoded EAPOL-Key frame. Nonce/MIC fields are held strictly inside memory for
     * handshake computation/verification and MUST NEVER be exposed in toString()/logs.
     */
    class ParsedEapolKey(
        val eapolVersion: Int,
        val eapolType: Int,
        val bodyLength: Int,
        val descriptorType: Int,
        val keyInfo: Int,
        val keyLength: Int,
        val replayCounter: ByteArray,
        val keyNonce: ByteArray,
        val keyMic: ByteArray,
        val keyDataLength: Int,
        val rawEapolBytes: ByteArray,
    ) {
        val descriptorVersion: Int get() = keyInfo and KEY_INFO_VERSION_MASK
        val isPairwise: Boolean get() = (keyInfo and KEY_INFO_PAIRWISE) != 0
        val hasInstall: Boolean get() = (keyInfo and KEY_INFO_INSTALL) != 0
        val hasAck: Boolean get() = (keyInfo and KEY_INFO_ACK) != 0
        val hasMic: Boolean get() = (keyInfo and KEY_INFO_MIC) != 0
        val isSecure: Boolean get() = (keyInfo and KEY_INFO_SECURE) != 0
        val isEncryptedKeyData: Boolean get() = (keyInfo and KEY_INFO_ENCR_KEY_DATA) != 0

        val isMessage1: Boolean
            get() = eapolType == EAPOL_TYPE_KEY &&
                descriptorType == EAPOL_KEY_DESC_RSN &&
                isPairwise &&
                hasAck &&
                !hasMic &&
                !hasInstall

        val isMessage3: Boolean
            get() = eapolType == EAPOL_TYPE_KEY &&
                descriptorType == EAPOL_KEY_DESC_RSN &&
                isPairwise &&
                hasAck &&
                hasMic

        fun zeroSensitive() {
            keyNonce.fill(0)
            keyMic.fill(0)
            rawEapolBytes.fill(0)
        }

        fun metadataSummary(): String =
            "ver=$eapolVersion desc=0x%02X info=0x%04X (v%d %s%s%s%s%s) keyLen=%d kdLen=%d"
                .format(
                    descriptorType,
                    keyInfo,
                    descriptorVersion,
                    if (isPairwise) "P" else "G",
                    if (hasInstall) "+I" else "",
                    if (hasAck) "+A" else "",
                    if (hasMic) "+M" else "",
                    if (isSecure) "+S" else "",
                    keyLength,
                    keyDataLength,
                )

        override fun toString(): String = "ParsedEapolKey(${metadataSummary()})"
    }

    data class AssocAndEapolParseOutcome(
        val framesInUrb: Int,
        val assocResponse: Mt7601uMgmtFrames.AssocResponseMatch?,
        val eapolM1: ParsedEapolKey?,
        val unexpectedLabel: String?,
        val unexpectedHex64: String?,
    )

    data class EapolPollParseOutcome(
        val framesInUrb: Int,
        val eapolM1: ParsedEapolKey?,
        val eapolM3: ParsedEapolKey?,
        val mgmtDeauthReason: Int?,
        val unexpectedLabel: String?,
        val unexpectedHex64: String?,
    )

    fun cipherSuiteName(type: Int?): String = when (type) {
        null -> "none"
        CIPHER_GROUP_CIPHER_USE -> "use-group"
        CIPHER_WEP40 -> "WEP-40"
        CIPHER_TKIP -> "TKIP"
        CIPHER_CCMP -> "CCMP"
        CIPHER_WEP104 -> "WEP-104"
        else -> "suite($type)"
    }

    fun akmSuiteName(type: Int): String = when (type) {
        AKM_8021X -> "802.1X"
        AKM_PSK -> "PSK"
        else -> "AKM($type)"
    }

    /**
     * Parses the body of IEEE 802.11 RSN IE (Tag 48, without the 2B tag+len prefix).
     */
    fun parseRsnIeBody(body: ByteArray): RsnInfo {
        if (body.size < 2) {
            return RsnInfo(
                rawBody = body,
                version = -1,
                groupCipherType = null,
                pairwiseCipherTypes = emptyList(),
                akmTypes = emptyList(),
                capabilities = null,
                isValidWpa2PskCcmp = false,
                validationError = "RSN IE truncated (${body.size}B < 2B)",
                summaryText = "RSN truncated (${body.size}B)",
            )
        }

        val version = decodeLe16(body, 0)
        var pos = 2
        var groupCipher: Int? = CIPHER_CCMP
        if (pos + 4 <= body.size) {
            groupCipher = parseOuiSuiteType(body, pos)
            pos += 4
        }

        val pairwiseList = mutableListOf<Int>()
        if (pos + 2 <= body.size) {
            val count = decodeLe16(body, pos)
            pos += 2
            for (i in 0 until count) {
                if (pos + 4 > body.size) {
                    return RsnInfo(
                        rawBody = body,
                        version = version,
                        groupCipherType = groupCipher,
                        pairwiseCipherTypes = pairwiseList,
                        akmTypes = emptyList(),
                        capabilities = null,
                        isValidWpa2PskCcmp = false,
                        validationError = "RSN IE pairwise cipher list truncated",
                        summaryText = "RSN v$version malformed pairwise",
                    )
                }
                parseOuiSuiteType(body, pos)?.let { pairwiseList += it }
                pos += 4
            }
        } else {
            pairwiseList += CIPHER_CCMP
        }

        val akmList = mutableListOf<Int>()
        if (pos + 2 <= body.size) {
            val count = decodeLe16(body, pos)
            pos += 2
            for (i in 0 until count) {
                if (pos + 4 > body.size) {
                    return RsnInfo(
                        rawBody = body,
                        version = version,
                        groupCipherType = groupCipher,
                        pairwiseCipherTypes = pairwiseList,
                        akmTypes = akmList,
                        capabilities = null,
                        isValidWpa2PskCcmp = false,
                        validationError = "RSN IE AKM list truncated",
                        summaryText = "RSN v$version malformed AKM",
                    )
                }
                parseOuiSuiteType(body, pos)?.let { akmList += it }
                pos += 4
            }
        } else {
            akmList += AKM_PSK
        }

        val caps = if (pos + 2 <= body.size) decodeLe16(body, pos) else null

        val hasCcmpPairwise = pairwiseList.contains(CIPHER_CCMP)
        val hasPskAkm = akmList.contains(AKM_PSK)
        val groupOk = groupCipher == CIPHER_CCMP || groupCipher == CIPHER_TKIP

        val err = when {
            version != RSN_VERSION -> "Unsupported RSN version=$version (expected 1)"
            !groupOk -> "Unsupported group cipher=${cipherSuiteName(groupCipher)}"
            !hasCcmpPairwise -> "Pairwise ciphers [${pairwiseList.joinToString { cipherSuiteName(it) }}] lack AES-CCMP"
            !hasPskAkm -> "AKM [${akmList.joinToString { akmSuiteName(it) }}] lacks PSK"
            else -> null
        }

        val pairwiseDesc = if (pairwiseList.isEmpty()) "none" else pairwiseList.joinToString("/") { cipherSuiteName(it) }
        val akmDesc = if (akmList.isEmpty()) "none" else akmList.joinToString("/") { akmSuiteName(it) }
        val summary = "RSN v$version grp=${cipherSuiteName(groupCipher)} pw=$pairwiseDesc akm=$akmDesc"

        return RsnInfo(
            rawBody = body,
            version = version,
            groupCipherType = groupCipher,
            pairwiseCipherTypes = pairwiseList,
            akmTypes = akmList,
            capabilities = caps,
            isValidWpa2PskCcmp = (err == null),
            validationError = err,
            summaryText = summary,
        )
    }

    /**
     * Canonical 22-byte STA RSN Information Element (Tag 48, Len 20):
     *   - Version = 1
     *   - Group cipher = matched from AP (CCMP 04 or TKIP 02; fallback CCMP 04)
     *   - Pairwise cipher = 1 suite: AES-CCMP (00:0F:AC:04)
     *   - AKM = 1 suite: PSK (00:0F:AC:02)
     *   - RSN Capabilities = 0x0000
     * Identical TLV is used in BOTH Assoc Req AND EAPOL-Key M2 Key Data.
     */
    fun buildStaRsnIe(groupCipherType: Int = CIPHER_CCMP): ByteArray {
        val groupByte = if (groupCipherType == CIPHER_TKIP) CIPHER_TKIP else CIPHER_CCMP
        return byteArrayOf(
            WLAN_EID_RSN.toByte(),
            20, // body length
            0x01, 0x00, // RSN version = 1
            0x00, 0x0F, 0xAC.toByte(), groupByte.toByte(), // Group Data Cipher Suite
            0x01, 0x00, // Pairwise Cipher Suite Count = 1
            0x00, 0x0F, 0xAC.toByte(), CIPHER_CCMP.toByte(), // AES-CCMP
            0x01, 0x00, // AKM Suite Count = 1
            0x00, 0x0F, 0xAC.toByte(), AKM_PSK.toByte(), // PSK
            0x00, 0x00, // RSN Capabilities = 0x0000
        )
    }

    /**
     * Builds a 28-byte IEEE 802.11n HT Capabilities IE (Tag 45, 26B body) for a 1x1 20 MHz STA
     * per reference/linux-mt7601u/init.c (mcs.rx_mask[0] = 0xFF for MCS 0..7 single stream):
     *   - 20 MHz only (SUP_WIDTH_20_40 = 0)
     *   - Short GI off by default (SGI_20 = 0, SGI_40 = 0)
     *   - No aggregation when [noAggregation] = true (A-MPDU params = 0x00, Max A-MSDU = 0)
     *   - MCS 0..7 only, single spatial stream (rx_mask[0] = 0xFF, rx_mask[1..15] = 0x00)
     */
    fun buildStaHtCapabilitiesIe20Mhz(
        shortGi20: Boolean = false,
        noAggregation: Boolean = true,
    ): ByteArray {
        val ie = ByteArray(28)
        ie[0] = WLAN_EID_HT_CAP.toByte()
        ie[1] = 26
        // HT Cap Info: SMPS disabled (0x000C) | optional SGI-20 (0x0020) | RX STBC 1-stream (0x0100)
        val htCapInfo = 0x010C or (if (shortGi20) 0x0020 else 0)
        writeLe16(ie, 2, htCapInfo)
        // A-MPDU Parameters: 0x00 when no aggregation; otherwise 64K (3) | 2 us (4) -> 0x13
        ie[4] = if (noAggregation) 0x00 else 0x13
        // Supported MCS Set (16 bytes at offset 5..20): rx_mask[0] = 0xFF (MCS 0..7 only, 1 stream)
        ie[5] = 0xFF.toByte()
        // tx_params byte at MCS offset 12 (ie[17]): TX MCS set defined (0x01)
        ie[17] = 0x01
        return ie
    }

    /**
     * Builds WPA2-PSK (RSN) Association Request MPDU:
     *   - CapInfo: ESS=1 | Privacy=1 | optional AP short preamble / short slot
     *   - Tag 0: Exact raw SSID bytes (preserves trailing spaces!)
     *   - Tag 1: Supported Rates IE
     *   - Tag 50 (optional): Extended Supported Rates IE
     *   - Tag 48 (optional): Canonical 22B RSN IE for WPA2; omitted for Open networks
     *   - Tag 45 (optional): HT Capabilities IE when Phase 2 HT rates toggle is enabled
     */
    fun buildWpa2AssocRequestMpdu(
        apBssid: ByteArray,
        chipMac: ByteArray,
        apCapInfo: Int,
        listenInterval: Int = Mt7601uMgmtFrames.DEFAULT_LISTEN_INTERVAL,
        ssidRawBytes: ByteArray,
        supportedRates: ByteArray = byteArrayOf(),
        extendedRates: ByteArray = byteArrayOf(),
        rsnIe: ByteArray?,
        htCapabilitiesIe: ByteArray? = null,
    ): ByteArray {
        require(apBssid.size == 6) { "apBssid must be 6 bytes" }
        require(chipMac.size == 6) { "chipMac must be 6 bytes" }
        if (rsnIe != null) {
            require(rsnIe.size >= 2 && rsnIe[0].toInt() == WLAN_EID_RSN) { "Invalid RSN IE" }
        }
        if (htCapabilitiesIe != null) {
            require(htCapabilitiesIe.size == 28 && htCapabilitiesIe[0].toInt() == WLAN_EID_HT_CAP) {
                "Invalid HT Capabilities IE"
            }
        }

        val ssidBytes = if (ssidRawBytes.size > 32) ssidRawBytes.copyOf(32) else ssidRawBytes
        val suppRates = if (supportedRates.isNotEmpty()) {
            supportedRates.copyOf(minOf(supportedRates.size, 8))
        } else {
            byteArrayOf(0x82.toByte(), 0x84.toByte(), 0x8B.toByte(), 0x96.toByte())
        }
        val extRates = extendedRates.copyOf(minOf(extendedRates.size, 16))
        val extIeSize = if (extRates.isNotEmpty()) 2 + extRates.size else 0
        val rsnIeSize = rsnIe?.size ?: 0
        val htIeSize = htCapabilitiesIe?.size ?: 0

        val totalLen = 24 + 4 + (2 + ssidBytes.size) + (2 + suppRates.size) + extIeSize + rsnIeSize + htIeSize
        val mpdu = ByteArray(totalLen)

        // Frame Control: Mgmt / Association Request (0x0000)
        mpdu[0] = 0x00
        mpdu[1] = 0x00
        mpdu[2] = 0x00
        mpdu[3] = 0x00
        apBssid.copyInto(mpdu, destinationOffset = 4)
        chipMac.copyInto(mpdu, destinationOffset = 10)
        apBssid.copyInto(mpdu, destinationOffset = 16)
        mpdu[22] = 0x00
        mpdu[23] = 0x00

        // Capability Info: ESS=1, Privacy=1 only when RSN IE is present, plus Short Preamble & Short Slot if AP uses them
        val privacyBit = if (rsnIe != null) Mt7601uMgmtFrames.WLAN_CAPABILITY_PRIVACY else 0
        val reqCap = Mt7601uMgmtFrames.WLAN_CAPABILITY_ESS or
            privacyBit or
            (apCapInfo and (Mt7601uMgmtFrames.WLAN_CAPABILITY_SHORT_PREAMBLE or Mt7601uMgmtFrames.WLAN_CAPABILITY_SHORT_SLOT_TIME))
        writeLe16(mpdu, 24, reqCap)
        writeLe16(mpdu, 26, listenInterval and 0xFFFF)

        var pos = 28
        mpdu[pos++] = WLAN_EID_SSID.toByte()
        mpdu[pos++] = ssidBytes.size.toByte()
        ssidBytes.copyInto(mpdu, destinationOffset = pos)
        pos += ssidBytes.size

        mpdu[pos++] = WLAN_EID_SUPP_RATES.toByte()
        mpdu[pos++] = suppRates.size.toByte()
        suppRates.copyInto(mpdu, destinationOffset = pos)
        pos += suppRates.size

        if (extRates.isNotEmpty()) {
            mpdu[pos++] = WLAN_EID_EXT_SUPP_RATES.toByte()
            mpdu[pos++] = extRates.size.toByte()
            extRates.copyInto(mpdu, destinationOffset = pos)
            pos += extRates.size
        }

        if (rsnIe != null) {
            rsnIe.copyInto(mpdu, destinationOffset = pos)
            pos += rsnIe.size
        }
        if (htCapabilitiesIe != null) {
            htCapabilitiesIe.copyInto(mpdu, destinationOffset = pos)
        }
        return mpdu
    }

    /**
     * Parses a discovery URB into Wpa2ApCandidate entries, preserving BOTH the raw SSID bytes
     * (including any trailing space for PMK PBKDF2) AND the parsed Tag 48 RSN IE.
     */
    fun parseBeaconOrProbeBufferForWpa2Target(
        buffer: ByteArray,
        length: Int,
        targetSsid: String,
        tunedChannel: Int,
        lnaGain: Int,
        rssiOffset0: Int,
    ): Wpa2DiscoveryOutcome {
        val totalLen = length.coerceIn(0, buffer.size)
        if (totalLen == 0) return Wpa2DiscoveryOutcome(0, emptyList(), emptyList())

        var offset = 0
        var remaining = totalLen
        var frames = 0
        val matches = mutableListOf<Wpa2ApCandidate>()
        val seenAps = mutableListOf<Wpa2ApCandidate>()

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
                        tunedChannel = tunedChannel,
                        rssiDbm = rssi,
                    )?.let { ap ->
                        seenAps += ap
                        if (Mt7601uMgmtFrames.isSsidMatch(ap.ssid, targetSsid)) {
                            matches += ap
                        }
                    }
                }
            }

            offset += segLen
            remaining -= segLen
        }

        return Wpa2DiscoveryOutcome(
            framesInUrb = frames,
            candidates = matches,
            seenAps = seenAps,
        )
    }

    fun parseBeaconOrProbeMpdu(
        buffer: ByteArray,
        mpduOffset: Int,
        mpduAvail: Int,
        trueLen: Int,
        hasL2Pad: Boolean,
        tunedChannel: Int,
        rssiDbm: Int,
    ): Wpa2ApCandidate? {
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
        var ssidRaw: ByteArray? = null
        var dsChannel: Int? = null
        var htPrimaryChannel: Int? = null
        var suppRates = byteArrayOf()
        var extRates = byteArrayOf()
        var rsnInfo: RsnInfo? = null
        var hasHtCap = false
        var htSummary: String? = null
        var erpUseProtection = false
        var htOpMode: Int? = null

        while (iePos + 2 <= ieEnd) {
            val tag = buffer[iePos].toInt() and 0xFF
            val ieLen = buffer[iePos + 1].toInt() and 0xFF
            iePos += 2
            if (iePos + ieLen > ieEnd) break

            when (tag) {
                WLAN_EID_SSID -> {
                    if (ssidRaw == null) {
                        ssidRaw = if (ieLen == 0) {
                            byteArrayOf()
                        } else {
                            // Strip trailing NUL bytes if padded, preserve trailing ASCII spaces (0x20)!
                            var end = ieLen
                            while (end > 0 && buffer[iePos + end - 1] == 0.toByte()) {
                                end--
                            }
                            buffer.copyOfRange(iePos, iePos + end)
                        }
                    }
                }
                WLAN_EID_SUPP_RATES -> {
                    if (suppRates.isEmpty() && ieLen > 0) {
                        suppRates = buffer.copyOfRange(iePos, iePos + ieLen)
                    }
                }
                WLAN_EID_DS_PARAMS -> {
                    if (ieLen == 1) {
                        val ch = buffer[iePos].toInt() and 0xFF
                        if (ch in 1..14) dsChannel = ch
                    }
                }
                WLAN_EID_ERP -> {
                    if (ieLen >= 1) {
                        val erp = buffer[iePos].toInt() and 0xFF
                        // IEEE 802.11 ERP bit 1 (0x02) = Use_Protection
                        if ((erp and 0x02) != 0) erpUseProtection = true
                    }
                }
                WLAN_EID_HT_CAP -> {
                    if (ieLen >= 26) {
                        hasHtCap = true
                        val htCapInfo = Mt7601uProtocol.decodeLe16(buffer, iePos)
                        val bw = if ((htCapInfo and 0x0002) != 0) "20/40MHz" else "20MHz"
                        val sgi20 = (htCapInfo and 0x0020) != 0
                        val sgi40 = (htCapInfo and 0x0040) != 0
                        val mcs0 = buffer[iePos + 3].toInt() and 0xFF
                        val mcs1 = buffer[iePos + 4].toInt() and 0xFF
                        val mcs2 = buffer[iePos + 5].toInt() and 0xFF
                        val streams = when {
                            mcs2 != 0 -> "3x3"
                            mcs1 != 0 -> "2x2"
                            else -> "1x1"
                        }
                        val sgiText = when {
                            sgi20 && sgi40 -> "SGI20/40"
                            sgi20 -> "SGI20"
                            sgi40 -> "SGI40"
                            else -> "no-SGI"
                        }
                        htSummary = "$bw $streams $sgiText mcs0=0x%02X".format(mcs0)
                    }
                }
                WLAN_EID_HT_OP -> {
                    if (ieLen >= 1) {
                        val ch = buffer[iePos].toInt() and 0xFF
                        if (ch in 1..14) htPrimaryChannel = ch
                    }
                    if (ieLen >= 22) {
                        htOpMode = Mt7601uProtocol.decodeLe16(buffer, iePos + 2)
                    }
                }
                WLAN_EID_RSN -> {
                    if (rsnInfo == null) {
                        rsnInfo = parseRsnIeBody(buffer.copyOfRange(iePos, iePos + ieLen))
                    }
                }
                WLAN_EID_EXT_SUPP_RATES -> {
                    if (extRates.isEmpty() && ieLen > 0) {
                        extRates = buffer.copyOfRange(iePos, iePos + ieLen)
                    }
                }
            }
            iePos += ieLen
        }

        val resolvedSsidRaw = ssidRaw ?: return null
        val resolvedSsid = resolvedSsidRaw.toString(Charsets.UTF_8)

        return Wpa2ApCandidate(
            ssid = resolvedSsid,
            ssidRawBytes = resolvedSsidRaw,
            bssidBytes = bssidBytes,
            bssidString = bssidString,
            channel = dsChannel ?: htPrimaryChannel ?: tunedChannel,
            rssiDbm = rssiDbm,
            capInfo = capInfo,
            beaconInterval = beaconInterval,
            basicRatesMask = Mt7601uMgmtFrames.computeBasicRatesMask(suppRates, extRates),
            supportedRates = suppRates,
            extendedRates = extRates,
            rsnInfo = rsnInfo,
            apSupportsHt = hasHtCap,
            apHtSummary = htSummary,
            erpUseProtection = erpUseProtection,
            htOpMode = htOpMode,
        )
    }

    /**
     * Parses an RX URB during Association wait, capturing BOTH the Association Response
     * AND an early EAPOL M1 frame if the AP transmitted both back-to-back in the same URB.
     */
    fun parseAssocResponseAndOptionalM1Buffer(
        buffer: ByteArray,
        length: Int,
        chipMac: ByteArray,
        apBssid: ByteArray,
    ): AssocAndEapolParseOutcome {
        require(chipMac.size == 6) { "chipMac must be 6 bytes" }
        require(apBssid.size == 6) { "apBssid must be 6 bytes" }
        val totalLen = length.coerceIn(0, buffer.size)
        if (totalLen == 0) return AssocAndEapolParseOutcome(0, null, null, null, null)

        var offset = 0
        var remaining = totalLen
        var frames = 0
        var assocMatch: Mt7601uMgmtFrames.AssocResponseMatch? = null
        var m1Match: ParsedEapolKey? = null
        var unexpectedLabel: String? = null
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
                    val hasL2Pad = (rxinfo and Mt7601uPassiveScanner.MT_RXINFO_L2PAD) != 0
                    val isToUs = macEquals(buffer, mpduOffset + 4, chipMac)
                    val isFromAp = macEquals(buffer, mpduOffset + 10, apBssid) ||
                        macEquals(buffer, mpduOffset + 16, apBssid)

                    if (fType == IEEE80211_FTYPE_MGMT && isToUs && isFromAp) {
                        val hdrLen = 24 + if ((fc and 0x8000) != 0) 4 else 0
                        val padBytes = if (hasL2Pad) 2 else 0
                        val bodyOffset = mpduOffset + hdrLen + padBytes
                        val bodyLen = trueLen - hdrLen
                        val safeHex = formatSafeHeaderHex64(buffer, mpduOffset, minOf(mpduAvail, buffer.size - mpduOffset), null)

                        if (fSubtype == Mt7601uMgmtFrames.IEEE80211_STYPE_ASSOC_RESP &&
                            assocMatch == null &&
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
                                    WLAN_EID_HT_CAP -> if (ieLen >= 26) hasHtCap = true
                                    WLAN_EID_HT_OP -> if (ieLen >= 22) {
                                        hasHtOp = true
                                        htOpMode = Mt7601uProtocol.decodeLe16(buffer, iePos + 2)
                                    }
                                }
                                iePos += ieLen
                            }
                            assocMatch = Mt7601uMgmtFrames.AssocResponseMatch(
                                capInfo = cap,
                                statusCode = status,
                                rawAid = rawAid,
                                aid = rawAid and 0x3FFF,
                                rawHex64 = safeHex,
                                hasHtCapIe = hasHtCap,
                                hasHtOpIe = hasHtOp,
                                htOpMode = htOpMode,
                            )
                        } else if (fSubtype != IEEE80211_STYPE_BEACON && unexpectedHex64 == null) {
                            val code = if (bodyLen >= 2 && bodyOffset + 2 <= buffer.size) {
                                Mt7601uProtocol.decodeLe16(buffer, bodyOffset)
                            } else {
                                null
                            }
                            unexpectedLabel = "Unexpected mgmt subtype=$fSubtype" + (code?.let { " (code=$it)" } ?: "")
                            unexpectedHex64 = safeHex
                        }
                    } else if (fType == IEEE80211_FTYPE_DATA && isToUs && macEquals(buffer, mpduOffset + 10, apBssid)) {
                        val parsed = parseDataMpduEapol(
                            buffer = buffer,
                            mpduOffset = mpduOffset,
                            mpduAvail = mpduAvail,
                            trueLen = trueLen,
                            hasL2Pad = hasL2Pad,
                        )
                        if (parsed != null && parsed.isMessage1 && m1Match == null) {
                            m1Match = parsed
                        } else {
                            parsed?.zeroSensitive()
                        }
                    }
                }
            }

            offset += segLen
            remaining -= segLen
        }

        return AssocAndEapolParseOutcome(
            framesInUrb = frames,
            assocResponse = assocMatch,
            eapolM1 = m1Match,
            unexpectedLabel = unexpectedLabel,
            unexpectedHex64 = unexpectedHex64,
        )
    }

    /**
     * Parses an RX URB for EAPOL-Key messages (M1 or M3) or unexpected frames from AP.
     * Supports 24B Data, 26B QoS Data, 4-addr, +HTC Order, and MT_RXINFO_L2PAD.
     */
    fun parseEapolBuffer(
        buffer: ByteArray,
        length: Int,
        chipMac: ByteArray,
        apBssid: ByteArray,
        wantM1: Boolean,
        wantM3: Boolean,
    ): EapolPollParseOutcome {
        require(chipMac.size == 6) { "chipMac must be 6 bytes" }
        require(apBssid.size == 6) { "apBssid must be 6 bytes" }
        val totalLen = length.coerceIn(0, buffer.size)
        if (totalLen == 0) return EapolPollParseOutcome(0, null, null, null, null, null)

        var offset = 0
        var remaining = totalLen
        var frames = 0
        var m1Found: ParsedEapolKey? = null
        var m3Found: ParsedEapolKey? = null
        var deauthReason: Int? = null
        var unexpectedLabel: String? = null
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
                    val hasL2Pad = (rxinfo and Mt7601uPassiveScanner.MT_RXINFO_L2PAD) != 0
                    val isToUs = macEquals(buffer, mpduOffset + 4, chipMac)
                    val isFromApTa = macEquals(buffer, mpduOffset + 10, apBssid)

                    if (fType == IEEE80211_FTYPE_DATA && isToUs && isFromApTa) {
                        val parsed = parseDataMpduEapol(
                            buffer = buffer,
                            mpduOffset = mpduOffset,
                            mpduAvail = mpduAvail,
                            trueLen = trueLen,
                            hasL2Pad = hasL2Pad,
                        )
                        if (parsed != null) {
                            when {
                                wantM1 && parsed.isMessage1 && m1Found == null -> {
                                    m1Found = parsed
                                }
                                wantM3 && parsed.isMessage3 && m3Found == null -> {
                                    m3Found = parsed
                                }
                                else -> {
                                    if (unexpectedHex64 == null) {
                                        val dataHdrLen = computeDataHdrLen(fc, fSubtype)
                                        val padBytes = if (hasL2Pad) 2 else 0
                                        val safeCap = dataHdrLen + padBytes + LLC_SNAP_EAPOL.size + EAPOL_KEY_NONCE_OFFSET
                                        unexpectedLabel = "Unexpected EAPOL (${parsed.metadataSummary()})"
                                        unexpectedHex64 = formatSafeHeaderHex64(
                                            buffer,
                                            mpduOffset,
                                            minOf(mpduAvail, buffer.size - mpduOffset),
                                            safeCap,
                                        )
                                    }
                                    parsed.zeroSensitive()
                                }
                            }
                        } else if ((fSubtype and 0x04) == 0 && unexpectedHex64 == null) {
                            // Non-null Data frame that wasn't LLC/SNAP 0x888E
                            val dataHdrLen = computeDataHdrLen(fc, fSubtype)
                            val padBytes = if (hasL2Pad) 2 else 0
                            unexpectedLabel = "Non-EAPOL Data frame (subtype=$fSubtype, len=$trueLen)"
                            unexpectedHex64 = formatSafeHeaderHex64(
                                buffer,
                                mpduOffset,
                                minOf(mpduAvail, buffer.size - mpduOffset),
                                (dataHdrLen + padBytes + 8).coerceAtMost(64),
                            )
                        }
                    } else if (fType == IEEE80211_FTYPE_MGMT &&
                        isToUs &&
                        (isFromApTa || macEquals(buffer, mpduOffset + 16, apBssid))
                    ) {
                        if (fSubtype == IEEE80211_STYPE_DEAUTH || fSubtype == IEEE80211_STYPE_DISASSOC) {
                            val hdrLen = 24 + if ((fc and 0x8000) != 0) 4 else 0
                            val padBytes = if (hasL2Pad) 2 else 0
                            val bodyOffset = mpduOffset + hdrLen + padBytes
                            val bodyLen = trueLen - hdrLen
                            val reason = if (bodyLen >= 2 && bodyOffset + 2 <= buffer.size) {
                                Mt7601uProtocol.decodeLe16(buffer, bodyOffset)
                            } else {
                                null
                            }
                            if (deauthReason == null) {
                                deauthReason = reason
                            }
                            if (unexpectedHex64 == null) {
                                val label = if (fSubtype == IEEE80211_STYPE_DEAUTH) "Deauth" else "Disassoc"
                                unexpectedLabel = "$label from AP (reason=${reason ?: "?"})"
                                unexpectedHex64 = formatSafeHeaderHex64(
                                    buffer,
                                    mpduOffset,
                                    minOf(mpduAvail, buffer.size - mpduOffset),
                                    null,
                                )
                            }
                        }
                    } else if (isToUs && fType != IEEE80211_FTYPE_MGMT && unexpectedHex64 == null) {
                        unexpectedLabel = "Unexpected frame (type=$fType subtype=$fSubtype len=$trueLen)"
                        unexpectedHex64 = formatSafeHeaderHex64(
                            buffer,
                            mpduOffset,
                            minOf(mpduAvail, buffer.size - mpduOffset),
                            minOf(trueLen, 32),
                        )
                    }
                }
            }

            offset += segLen
            remaining -= segLen
        }

        return EapolPollParseOutcome(
            framesInUrb = frames,
            eapolM1 = m1Found,
            eapolM3 = m3Found,
            mgmtDeauthReason = deauthReason,
            unexpectedLabel = unexpectedLabel,
            unexpectedHex64 = unexpectedHex64,
        )
    }

    /**
     * Parses a Data MPDU (including QoS Data and L2PAD) for LLC/SNAP 0x888E + EAPOL-Key.
     * Follows Linux dma.c:46-52 where MT_RXINFO_L2PAD inserts 2 bytes after hdr_len
     * while true_len already excludes those 2 pad bytes.
     */
    fun parseDataMpduEapol(
        buffer: ByteArray,
        mpduOffset: Int,
        mpduAvail: Int,
        trueLen: Int,
        hasL2Pad: Boolean,
    ): ParsedEapolKey? {
        if (trueLen < 24 || mpduOffset + 24 > buffer.size) return null
        val fc = Mt7601uProtocol.decodeLe16(buffer, mpduOffset)
        val fType = (fc ushr 2) and 0x03
        val fSubtype = (fc ushr 4) and 0x0F
        if (fType != IEEE80211_FTYPE_DATA) return null
        // Exclude Null / QoS-Null frames (bit 2 of subtype == 1)
        if ((fSubtype and 0x04) != 0) return null

        val hdrLen = computeDataHdrLen(fc, fSubtype)
        val padBytes = if (hasL2Pad) 2 else 0
        val bodyOffset = mpduOffset + hdrLen + padBytes
        val bodyLen = trueLen - hdrLen
        if (bodyLen < LLC_SNAP_EAPOL.size + 4 + EAPOL_KEY_BODY_FIXED_LEN) return null
        if (hdrLen + padBytes + bodyLen > mpduAvail || bodyOffset + bodyLen > buffer.size) return null

        // Check LLC/SNAP 0x888E header
        for (i in LLC_SNAP_EAPOL.indices) {
            if (buffer[bodyOffset + i] != LLC_SNAP_EAPOL[i]) return null
        }

        val eapolOffset = bodyOffset + LLC_SNAP_EAPOL.size
        val eapolAvail = bodyLen - LLC_SNAP_EAPOL.size
        if (eapolAvail < 4 + EAPOL_KEY_BODY_FIXED_LEN) return null

        val eapolVersion = buffer[eapolOffset].toInt() and 0xFF
        val eapolType = buffer[eapolOffset + 1].toInt() and 0xFF
        val eapolBodyLen = decodeBe16(buffer, eapolOffset + 2)
        if (eapolType != EAPOL_TYPE_KEY || eapolBodyLen < EAPOL_KEY_BODY_FIXED_LEN) return null
        val totalEapolLen = 4 + eapolBodyLen
        if (totalEapolLen > eapolAvail || eapolOffset + totalEapolLen > buffer.size) return null

        val rawEapol = buffer.copyOfRange(eapolOffset, eapolOffset + totalEapolLen)
        val descType = rawEapol[4].toInt() and 0xFF
        val keyInfo = decodeBe16(rawEapol, 5)
        val keyLength = decodeBe16(rawEapol, 7)
        val replay = rawEapol.copyOfRange(EAPOL_KEY_REPLAY_OFFSET, EAPOL_KEY_REPLAY_OFFSET + EAPOL_KEY_REPLAY_LEN)
        val nonce = rawEapol.copyOfRange(EAPOL_KEY_NONCE_OFFSET, EAPOL_KEY_NONCE_OFFSET + EAPOL_KEY_NONCE_LEN)
        val mic = rawEapol.copyOfRange(EAPOL_KEY_MIC_OFFSET, EAPOL_KEY_MIC_OFFSET + EAPOL_KEY_MIC_LEN)
        val keyDataLen = decodeBe16(rawEapol, EAPOL_KEY_DATA_LEN_OFFSET)
        if (EAPOL_KEY_BODY_FIXED_LEN + keyDataLen > eapolBodyLen) {
            nonce.fill(0)
            mic.fill(0)
            rawEapol.fill(0)
            return null
        }

        return ParsedEapolKey(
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

    /**
     * Builds unencrypted 802.11 Data (24B, ToDS=1) + LLC/SNAP (0x888E) + EAPOL-Key M2 MPDU
     * with MIC computed via Mt7601uWpa2Crypto.eapolMic(kck, zeroedM2).
     */
    fun buildEapolM2Mpdu(
        apBssid: ByteArray,
        chipMac: ByteArray,
        eapolVersion: Int,
        replayCounter: ByteArray,
        snonce: ByteArray,
        rsnIe: ByteArray,
        kck: ByteArray,
    ): ByteArray {
        require(apBssid.size == 6) { "apBssid must be 6 bytes" }
        require(chipMac.size == 6) { "chipMac must be 6 bytes" }
        require(replayCounter.size == EAPOL_KEY_REPLAY_LEN) { "replayCounter must be 8 bytes" }
        require(snonce.size == EAPOL_KEY_NONCE_LEN) { "snonce must be 32 bytes" }
        require(kck.size == 16) { "kck must be 16 bytes" }
        require(rsnIe.size >= 2) { "rsnIe must not be empty" }

        val eapolBodyLen = EAPOL_KEY_BODY_FIXED_LEN + rsnIe.size
        val eapolBytes = ByteArray(4 + eapolBodyLen)
        eapolBytes[0] = (eapolVersion.coerceIn(1, 2)).toByte()
        eapolBytes[1] = EAPOL_TYPE_KEY.toByte()
        writeBe16(eapolBytes, 2, eapolBodyLen)

        eapolBytes[4] = EAPOL_KEY_DESC_RSN.toByte()
        writeBe16(eapolBytes, 5, KEY_INFO_M2)
        writeBe16(eapolBytes, 7, 0) // Key Length = 0 in M2
        replayCounter.copyInto(eapolBytes, destinationOffset = EAPOL_KEY_REPLAY_OFFSET)
        snonce.copyInto(eapolBytes, destinationOffset = EAPOL_KEY_NONCE_OFFSET)
        // Key IV (49..64), RSC (65..72), Reserved (73..80), MIC (81..96) remain 0x00
        writeBe16(eapolBytes, EAPOL_KEY_DATA_LEN_OFFSET, rsnIe.size)
        rsnIe.copyInto(eapolBytes, destinationOffset = 4 + EAPOL_KEY_BODY_FIXED_LEN)

        // Compute HMAC-SHA1-128 MIC over the entire EAPOL frame (MIC field = 0)
        val mic = Mt7601uWpa2Crypto.eapolMic(kck, eapolBytes)
        mic.copyInto(eapolBytes, destinationOffset = EAPOL_KEY_MIC_OFFSET)

        val mpdu = ByteArray(24 + LLC_SNAP_EAPOL.size + eapolBytes.size)
        // 802.11 Data (type=2, subtype=0) | ToDS=1 => 0x0108 LE
        mpdu[0] = 0x08
        mpdu[1] = 0x01
        mpdu[2] = 0x00
        mpdu[3] = 0x00
        apBssid.copyInto(mpdu, destinationOffset = 4) // A1 = BSSID
        chipMac.copyInto(mpdu, destinationOffset = 10) // A2 = SA (STA MAC)
        apBssid.copyInto(mpdu, destinationOffset = 16) // A3 = DA (BSSID / Authenticator)
        mpdu[22] = 0x00
        mpdu[23] = 0x00

        LLC_SNAP_EAPOL.copyInto(mpdu, destinationOffset = 24)
        eapolBytes.copyInto(mpdu, destinationOffset = 24 + LLC_SNAP_EAPOL.size)
        eapolBytes.fill(0)
        mic.fill(0)
        return mpdu
    }

    /**
     * Verifies EAPOL-Key M3 MIC against our derived KCK in constant time without mutating [m3].
     */
    fun verifyEapolM3Mic(kck: ByteArray, m3: ParsedEapolKey): Boolean {
        if (kck.size != 16) return false
        if (m3.rawEapolBytes.size < EAPOL_KEY_MIC_OFFSET + EAPOL_KEY_MIC_LEN) return false
        val zeroed = m3.rawEapolBytes.copyOf()
        return try {
            for (i in EAPOL_KEY_MIC_OFFSET until EAPOL_KEY_MIC_OFFSET + EAPOL_KEY_MIC_LEN) {
                zeroed[i] = 0
            }
            val expectedMic = Mt7601uWpa2Crypto.eapolMic(kck, zeroed)
            try {
                MessageDigest.isEqual(expectedMic, m3.keyMic)
            } finally {
                expectedMic.fill(0)
            }
        } finally {
            zeroed.fill(0)
        }
    }

    /**
     * Formats up to 64 header bytes (optionally capped at [maxHeaderBytes]) cleanly,
     * never leaking EAPOL nonces or key fields.
     */
    fun formatSafeHeaderHex64(
        buffer: ByteArray,
        offset: Int,
        availableLen: Int,
        maxHeaderBytes: Int?,
    ): String {
        val cap = minOf(64, maxHeaderBytes ?: 64, availableLen.coerceAtLeast(0))
        return Mt7601uPassiveScanner.formatHex64(buffer, offset, cap)
    }

    fun computeDataHdrLen(fc: Int, subtype: Int): Int {
        var hdrLen = 24
        if ((fc and 0x0300) == 0x0300) hdrLen += 6 // FromDS + ToDS
        if ((subtype and 0x08) != 0) hdrLen += 2   // QoS Control
        if ((fc and 0x8000) != 0) hdrLen += 4      // Order / +HTC
        return hdrLen
    }

    private fun parseOuiSuiteType(buf: ByteArray, offset: Int): Int? {
        if (offset + 4 > buf.size) return null
        if (buf[offset] == OUI_IEEE_80211[0] &&
            buf[offset + 1] == OUI_IEEE_80211[1] &&
            buf[offset + 2] == OUI_IEEE_80211[2]
        ) {
            return buf[offset + 3].toInt() and 0xFF
        }
        return -1
    }

    private fun macEquals(buffer: ByteArray, offset: Int, mac: ByteArray): Boolean {
        if (offset + 6 > buffer.size) return false
        for (i in 0 until 6) {
            if (buffer[offset + i] != mac[i]) return false
        }
        return true
    }

    private fun decodeLe16(buf: ByteArray, offset: Int): Int =
        (buf[offset].toInt() and 0xFF) or ((buf[offset + 1].toInt() and 0xFF) shl 8)

    private fun writeLe16(dest: ByteArray, offset: Int, value: Int) {
        dest[offset] = (value and 0xFF).toByte()
        dest[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    }

    private fun decodeBe16(buf: ByteArray, offset: Int): Int =
        ((buf[offset].toInt() and 0xFF) shl 8) or (buf[offset + 1].toInt() and 0xFF)

    private fun writeBe16(dest: ByteArray, offset: Int, value: Int) {
        dest[offset] = ((value ushr 8) and 0xFF).toByte()
        dest[offset + 1] = (value and 0xFF).toByte()
    }
}
