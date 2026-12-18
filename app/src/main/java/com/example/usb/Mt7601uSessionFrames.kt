package com.example.usb

/**
 * Pure frame builders, OFDM rate controller, and RX event parser for Step 17a
 * persistent session (no VpnService, no HT/AMPDU).
 *
 * All rate values come strictly from reference/linux-mt7601u/ (init.c:496-515, mac.h:97-142).
 * All TX encrypted MPDUs use WIV=0 (NO 8-byte IV slot in MPDU); Null-Data keepalives use WIV=1.
 *
 * Security rule: NEVER log passphrases, PMK, PTK, KCK, KEK, TK, GTK, or Packet Numbers.
 */
object Mt7601uSessionFrames {

    // reference/linux-mt7601u/mac.h:97-102, 138-142 & init.c:496-515
    const val MT_PHY_TYPE_OFDM = 1
    const val MT_PHY_TYPE_HT = 2
    const val MT_PHY_TYPE_HT_GF = 3
    const val MT_TXWI_RATE_PHY_SHIFT = 14

    val OFDM_RATES_MBPS = intArrayOf(6, 9, 12, 18, 24, 36, 48, 54)
    val OFDM_RATE_CTLS = IntArray(OFDM_RATES_MBPS.size) { idx ->
        (MT_PHY_TYPE_OFDM shl MT_TXWI_RATE_PHY_SHIFT) or idx // 0x4000..0x4007
    }

    // 802.11n 20 MHz 1x1 LGI MCS 0..7 rates rounded to integer Mbps (6.5..65 Mbps)
    val HT_RATES_MBPS = intArrayOf(7, 13, 20, 26, 39, 52, 59, 65)
    val HT_RATE_CTLS = IntArray(HT_RATES_MBPS.size) { mcs ->
        (MT_PHY_TYPE_HT shl MT_TXWI_RATE_PHY_SHIFT) or mcs // 0x8000..0x8007 (BW=0 -> 20 MHz)
    }

    // Standard IEEE 802.11 rate units (500 kbps) for OFDM 6..54 Mbps
    val IEEE_OFDM_RATE_BYTES = byteArrayOf(
        0x0C, // 6 Mbps
        0x12, // 9 Mbps
        0x18, // 12 Mbps
        0x24, // 18 Mbps
        0x30, // 24 Mbps
        0x48, // 36 Mbps
        0x60, // 48 Mbps
        0x6C, // 54 Mbps
    )

    // IEEE 802.11 Data (Type=2 -> 0x08), Subtype=Null (4 -> 0x40), ToDS=1 (0x0100) => 0x0148
    const val FC_DATA_NULL_TODS = 0x0148

    const val DHCP_OPT_RENEWAL_T1 = 58
    val PARAM_REQ_LIST_17A = byteArrayOf(1, 3, 6, 51, 54, 58)

    const val DNS_PORT = 53
    const val DNS_HDR_LEN = 12
    const val DNS_TYPE_A = 1
    const val DNS_CLASS_IN = 1
    const val DEFAULT_DNS_QUERY_DOMAIN = "example.com"

    // reference/linux-mt7601u/mac.h:57, 67-70 & dma.h:39, 95-99
    const val MT_RXINFO_AMSDU = 1 shl 11
    const val MT_RXINFO_TCP_SUM_BYPASS = 1 shl 28
    const val MT_RXINFO_IP_SUM_BYPASS = 1 shl 29
    const val MT_RXINFO_TCP_SUM_ERR = 1 shl 30
    const val MT_RXINFO_IP_SUM_ERR = 1 shl 31
    const val MT_RXD_PKT_INFO_UDP_ERR = 1 shl 16
    const val MT_RXD_PKT_INFO_TCP_ERR = 1 shl 17
    const val MT_RXD_PKT_INFO_IP_ERR = 1 shl 18
    const val MT_RXD_PKT_INFO_L3L4_DONE = 1 shl 20
    const val MT_TXD_PKT_INFO_NEXT_VLD = 1 shl 16

    private val IV_SHIFTS_PROTECTED = intArrayOf(8, 0)
    private val IV_SHIFTS_NONE = intArrayOf(0)
    const val DEFAULT_TX_AGGR_MAX_BYTES = 16384
    const val MT_TXWI_FLAGS_AMPDU = 1 shl 4
    const val MT_TXWI_FLAGS_MPDU_DENSITY_SHIFT = 5
    const val MT_TXWI_ACK_CTL_BA_WINDOW_SHIFT = 2
    const val MT_MAX_LEN_CFG_AMPDU_64K = 0x000A3FFF
    const val IEEE80211_STYPE_ACTION = 0x0D
    const val WLAN_CATEGORY_BACK = 3
    const val WLAN_ACTION_ADDBA_REQ = 0
    const val WLAN_ACTION_ADDBA_RESP = 1
    const val WLAN_ACTION_DELBA = 2

    data class PackedTxBatch(
        val transferBytes: ByteArray,
        val packetCount: Int,
    )

    /**
     * Packs 1 or more already-framed TX packets ([4B TXINFO][TXWI+pad+MPDU+pad][4B zero])
     * into a single USB bulk-OUT transfer up to [maxTransferBytes] using MT_TXD_PKT_INFO_NEXT_VLD
     * (reference/linux-mt7601u/dma.h:39), terminated by a single 4-byte 0x00000000 trailer.
     */
    fun packAggregatedTxBatch(
        packets: List<ByteArray>,
        maxTransferBytes: Int = DEFAULT_TX_AGGR_MAX_BYTES,
    ): PackedTxBatch {
        require(packets.isNotEmpty()) { "packets must not be empty" }
        val first = packets[0]
        if (packets.size == 1 || first.size < 28 || (first.size and 0x03) != 0 || first.size >= maxTransferBytes) {
            return PackedTxBatch(transferBytes = first, packetCount = 1)
        }

        var segBytesTotal = first.size - 4
        var count = 1
        for (i in 1 until packets.size) {
            val pkt = packets[i]
            if (pkt.size < 28 || (pkt.size and 0x03) != 0) break
            val segLen = pkt.size - 4
            if (segBytesTotal + segLen + 4 > maxTransferBytes) break
            segBytesTotal += segLen
            count++
        }

        if (count == 1) {
            return PackedTxBatch(transferBytes = first, packetCount = 1)
        }

        val out = ByteArray(segBytesTotal + 4)
        var outPos = 0
        for (i in 0 until count) {
            val pkt = packets[i]
            val segLen = pkt.size - 4
            pkt.copyInto(out, destinationOffset = outPos, startIndex = 0, endIndex = segLen)
            val txInfo = Mt7601uProtocol.decodeLe32(out, outPos)
            val updatedTxInfo = if (i < count - 1) {
                txInfo or MT_TXD_PKT_INFO_NEXT_VLD
            } else {
                txInfo and MT_TXD_PKT_INFO_NEXT_VLD.inv()
            }
            Mt7601uProtocol.writeLe32(out, outPos, updatedTxInfo)
            outPos += segLen
        }
        // Final 4 bytes remain 0x00000000 (DMA end-of-chain sentinel)
        return PackedTxBatch(transferBytes = out, packetCount = count)
    }
    val LLC_SNAP_IPV6 = byteArrayOf(
        0xAA.toByte(),
        0xAA.toByte(),
        0x03,
        0x00,
        0x00,
        0x00,
        0x86.toByte(),
        0xDD.toByte(),
    )

    /**
     * Thread-safe OFDM TX rate fallback controller driven by MT_TX_STAT_FIFO ACK feedback.
     * Starts high (54 Mbps / index 7), steps down after [STEP_DOWN_FAIL_STREAK] failed ACKs,
     * and steps up slowly after [STEP_UP_SUCCESS_STREAK] consecutive successful ACKs.
     */
    class OfdmRateController(
        initialIndex: Int = OFDM_RATES_MBPS.lastIndex,
        private val maxIndex: Int = OFDM_RATES_MBPS.lastIndex,
    ) {
        companion object {
            const val STEP_DOWN_FAIL_STREAK = 2
            const val STEP_UP_SUCCESS_STREAK = 8
        }

        private var currentIdx: Int = initialIndex.coerceIn(0, maxIndex.coerceIn(0, OFDM_RATES_MBPS.lastIndex))
        private var consecutiveFailures: Int = 0
        private var consecutiveSuccesses: Int = 0
        private val transitions = mutableListOf<String>()
        private val initialMbps: Int = OFDM_RATES_MBPS[currentIdx]

        @Synchronized
        fun currentRateCtl(): Int = OFDM_RATE_CTLS[currentIdx]

        @Synchronized
        fun currentMbps(): Int = OFDM_RATES_MBPS[currentIdx]

        @Synchronized
        fun currentIndex(): Int = currentIdx

        @Synchronized
        fun onTxStat(stat: Mt7601uTxStatEntry): String? {
            if (!stat.ackReq) return null
            if (!stat.success) {
                consecutiveSuccesses = 0
                consecutiveFailures++
                if (consecutiveFailures >= STEP_DOWN_FAIL_STREAK && currentIdx > 0) {
                    val prev = OFDM_RATES_MBPS[currentIdx]
                    currentIdx--
                    consecutiveFailures = 0
                    val next = OFDM_RATES_MBPS[currentIdx]
                    val note = "${prev}->${next} Mbps"
                    if (transitions.size < 40) transitions += note
                    return "Rate fallback $note"
                }
            } else {
                consecutiveFailures = 0
                consecutiveSuccesses++
                if (consecutiveSuccesses >= STEP_UP_SUCCESS_STREAK && currentIdx < maxIndex) {
                    val prev = OFDM_RATES_MBPS[currentIdx]
                    currentIdx++
                    consecutiveSuccesses = 0
                    val next = OFDM_RATES_MBPS[currentIdx]
                    val note = "${prev}->${next} Mbps"
                    if (transitions.size < 40) transitions += note
                    return "Rate step-up $note"
                }
            }
            return null
        }

        @Synchronized
        fun formatSummary(): String {
            val cur = OFDM_RATES_MBPS[currentIdx]
            return if (transitions.isEmpty()) {
                "$cur Mbps (start=$initialMbps Mbps, 0 transitions)"
            } else {
                "$cur Mbps (start=$initialMbps Mbps, transitions=${transitions.joinToString(", ")})"
            }
        }
    }

    /**
     * Session TX rate controller supporting 802.11n HT 20 MHz (HT mixed mode, LGI, MCS 0..7)
     * with retry-based fallback ladder:
     *   MCS7 (65 Mbps, 0x8007) -> MCS5 (52 Mbps, 0x8005) -> MCS3 (26 Mbps, 0x8003) -> OFDM 54 (0x4007)
     * and automatic delegation to [OfdmRateController] once in legacy OFDM mode.
     */
    class AdaptiveSessionRateController(
        private val htEnabled: Boolean = false,
        initialHtMcs: Int = HT_FALLBACK_MCS_STEPS.first(),
        initialFallbackReason: String = if (htEnabled) "none" else "HT disabled at assoc",
    ) {
        companion object {
            val HT_FALLBACK_MCS_STEPS = intArrayOf(7, 5, 3)
            const val RETRY_FAIL_THRESHOLD = 6
            const val STEP_UP_SUCCESS_STREAK = 12
            const val HT_RECOVERY_INITIAL_STREAK = 16
            private val CCK_RATES_MBPS = intArrayOf(1, 2, 5, 11)

            /**
             * Encodes the requested TX rate in the 4-bit TXWI pktId (1..15) so stale
             * MT_TX_STAT_FIFO entries from earlier rates or handshakes are never misattributed.
             *   - HT MCS 0..7 -> 1..8 (MCS3=4, MCS5=6, MCS7=8)
             *   - OFDM 6..54 (idx 0..7) -> 9..15 (OFDM54=15)
             */
            fun encodePktIdForRateCtl(rateCtl: Int): Int {
                val phy = (rateCtl ushr MT_TXWI_RATE_PHY_SHIFT) and 0x03
                val idx = rateCtl and 0x07
                return if (phy == MT_PHY_TYPE_HT || phy == MT_PHY_TYPE_HT_GF) {
                    (idx + 1).coerceIn(1, 8)
                } else {
                    (9 + ((idx * 6) / 7)).coerceIn(9, 15)
                }
            }

            fun decodeRateLabel(rateWord: Int): String {
                val phy = (rateWord ushr MT_TXWI_RATE_PHY_SHIFT) and 0x03
                val mcs = rateWord and 0x7F
                return when (phy) {
                    MT_PHY_TYPE_HT -> "HT MCS$mcs"
                    MT_PHY_TYPE_HT_GF -> "HT-GF MCS$mcs"
                    MT_PHY_TYPE_OFDM -> {
                        val mbps = OFDM_RATES_MBPS.getOrNull(mcs and 0x07) ?: 0
                        "OFDM $mbps"
                    }
                    else -> {
                        val mbps = CCK_RATES_MBPS.getOrNull(mcs and 0x03) ?: 1
                        "CCK $mbps"
                    }
                }
            }
        }

        private class RateStatCounter(var ok: Long = 0L, var fail: Long = 0L)

        private val ofdmDelegate = OfdmRateController()
        private var activeHtMode: Boolean = htEnabled
        private var canRecoverToHt: Boolean = htEnabled
        private var htStepIdx: Int = resolveInitialStepIdx(initialHtMcs)
        private var htConsecutiveRetries: Int = 0
        private var htConsecutiveSuccesses: Int = 0
        private var htHoldCleanAcks: Int = 0
        private var ofdmCleanRecoveryStreak: Int = 0
        private var htRecoveryProbeCount: Int = 0
        private var fallbackReason: String = initialFallbackReason
        private val htTransitions = mutableListOf<String>()
        private val perRateCounts = LinkedHashMap<String, RateStatCounter>()

        private fun resolveInitialStepIdx(requestedMcs: Int): Int {
            val exact = HT_FALLBACK_MCS_STEPS.indexOf(requestedMcs)
            if (exact >= 0) return exact
            for (i in HT_FALLBACK_MCS_STEPS.indices) {
                if (HT_FALLBACK_MCS_STEPS[i] <= requestedMcs) return i
            }
            return HT_FALLBACK_MCS_STEPS.lastIndex
        }

        private fun currentHtMcs(): Int = HT_FALLBACK_MCS_STEPS[htStepIdx]

        @Synchronized
        fun isUsingHt(): Boolean = activeHtMode

        @Synchronized
        fun currentHtMcsIndex(): Int? = if (activeHtMode) currentHtMcs() else null

        @Synchronized
        fun currentRateCtl(): Int = if (activeHtMode) HT_RATE_CTLS[currentHtMcs()] else ofdmDelegate.currentRateCtl()

        @Synchronized
        fun currentPktId(): Int = encodePktIdForRateCtl(currentRateCtl())

        @Synchronized
        fun currentRateCtlHex(): String = "0x%04X".format(currentRateCtl() and 0xFFFF)

        @Synchronized
        fun currentMbps(): Int = if (activeHtMode) HT_RATES_MBPS[currentHtMcs()] else ofdmDelegate.currentMbps()

        @Synchronized
        fun currentPhyLabel(): String = if (activeHtMode) "HT MCS${currentHtMcs()}" else "OFDM"

        @Synchronized
        fun currentFallbackReason(): String = fallbackReason

        @Synchronized
        fun perRateStatsSnapshot(): Map<String, Pair<Long, Long>> =
            perRateCounts.mapValues { (_, v) -> v.ok to v.fail }

        @Synchronized
        fun formatPerRateStatsSummary(): String {
            if (perRateCounts.isEmpty()) return "none"
            return perRateCounts.entries.joinToString(" | ") { (label, c) ->
                "$label: ${c.ok} ok / ${c.fail} fail"
            }
        }

        @Synchronized
        fun forceFallbackToOfdm(
            reason: String = "AP/PHY fallback",
            permanent: Boolean = false,
        ): String? {
            if (permanent) {
                canRecoverToHt = false
            }
            if (!activeHtMode) {
                if (reason.isNotBlank()) fallbackReason = reason
                return null
            }
            val prevMcs = currentHtMcs()
            activeHtMode = false
            htConsecutiveRetries = 0
            htConsecutiveSuccesses = 0
            htHoldCleanAcks = 0
            ofdmCleanRecoveryStreak = 0
            fallbackReason = reason
            val note = "MCS$prevMcs->OFDM (${ofdmDelegate.currentMbps()} Mbps, $reason)"
            if (htTransitions.size < 40) htTransitions += note
            return "HT fallback to OFDM: $note"
        }

        @Synchronized
        fun onRetryCount(retries: Int): String? {
            if (!activeHtMode || retries <= 0) return null
            htConsecutiveSuccesses = 0
            htHoldCleanAcks = 0
            htConsecutiveRetries += retries
            if (htConsecutiveRetries >= RETRY_FAIL_THRESHOLD) {
                htConsecutiveRetries = 0
                return stepDownHtOrFallbackToOfdm("retries")
            }
            return null
        }

        private fun stepDownHtOrFallbackToOfdm(reason: String): String? {
            val prevMcs = currentHtMcs()
            return if (htStepIdx < HT_FALLBACK_MCS_STEPS.lastIndex) {
                htStepIdx++
                htConsecutiveSuccesses = 0
                htHoldCleanAcks = 0
                val nextMcs = currentHtMcs()
                val note = "MCS$prevMcs->MCS$nextMcs (${HT_RATES_MBPS[nextMcs]} Mbps)"
                if (htTransitions.size < 40) htTransitions += note
                "HT rate fallback $note"
            } else {
                forceFallbackToOfdm("MCS$prevMcs $reason", permanent = false)
            }
        }

        private fun recordPerRateStat(stat: Mt7601uTxStatEntry) {
            val label = decodeRateLabel(stat.rate)
            val counter = perRateCounts.getOrPut(label) { RateStatCounter() }
            if (stat.success) counter.ok++ else counter.fail++
        }

        @Synchronized
        fun onTxStat(
            stat: Mt7601uTxStatEntry,
            strictPktIdMatch: Boolean = false,
        ): String? {
            if (!stat.ackReq) return null
            if (strictPktIdMatch && stat.wcid != Mt7601uWpa2Connector.STA_WCID) return null

            val statPhy = (stat.rate ushr MT_TXWI_RATE_PHY_SHIFT) and 0x03
            val statMcs = stat.rate and 0x7F

            if (!activeHtMode) {
                // Ignore stale HT TX_STAT entries left in the FIFO before OFDM fallback
                if (strictPktIdMatch && stat.pktId in 1..8) return null
                recordPerRateStat(stat)
                val ofdmEvent = ofdmDelegate.onTxStat(stat)
                if (canRecoverToHt) {
                    if (stat.success && ofdmDelegate.currentMbps() >= 48 && statPhy == MT_PHY_TYPE_OFDM && statMcs >= 6) {
                        ofdmCleanRecoveryStreak++
                        val neededStreak = HT_RECOVERY_INITIAL_STREAK shl htRecoveryProbeCount.coerceAtMost(1)
                        if (ofdmCleanRecoveryStreak >= neededStreak) {
                            htRecoveryProbeCount++
                            ofdmCleanRecoveryStreak = 0
                            activeHtMode = true
                            htStepIdx = 1 // Re-enter cleanly at HT MCS5 (52 Mbps)
                            htConsecutiveRetries = 0
                            htConsecutiveSuccesses = 0
                            htHoldCleanAcks = 0
                            fallbackReason = "recovered to HT (probe #$htRecoveryProbeCount)"
                            val note = "OFDM 54->MCS5 (probe #$htRecoveryProbeCount)"
                            if (htTransitions.size < 40) htTransitions += note
                            return "HT recovery $note"
                        }
                    } else if (!stat.success) {
                        ofdmCleanRecoveryStreak = 0
                    }
                }
                return ofdmEvent
            }

            // Ignore stale non-HT / mismatched-MCS TX_STAT entries when strict pktId correlation is enabled
            if (strictPktIdMatch && stat.pktId in 9..15) return null
            recordPerRateStat(stat)

            val curMcs = currentHtMcs()
            val statIsHt = statPhy == MT_PHY_TYPE_HT || statPhy == MT_PHY_TYPE_HT_GF
            // Minor 1..2 step HW retry inside HT that still ACKed (e.g. MCS7->MCS6 or MCS5->MCS4)
            // is normal 802.11n rate probing/retry in hardware and must not trigger fallback.
            val hwMinorHtRetryOk = stat.success && statIsHt && statMcs in (curMcs - 2).coerceAtLeast(0) until curMcs
            val hwSevereHtDowngrade = stat.success && statIsHt && statMcs < (curMcs - 2)
            val hwRateDowngradedLegacy = stat.success && !statIsHt

            if (!stat.success || hwSevereHtDowngrade || hwRateDowngradedLegacy) {
                htConsecutiveSuccesses = 0
                htHoldCleanAcks = 0
                htConsecutiveRetries++
                if (htConsecutiveRetries >= RETRY_FAIL_THRESHOLD) {
                    htConsecutiveRetries = 0
                    val reason = when {
                        !stat.success -> "ack fail"
                        hwRateDowngradedLegacy -> "hw rate fell back to legacy"
                        else -> "hw rate retry"
                    }
                    return stepDownHtOrFallbackToOfdm(reason)
                }
            } else if (hwMinorHtRetryOk) {
                // Packet succeeded in HT with minor HW retry; don't advance step-up streak, don't penalize either
                htConsecutiveRetries = 0
            } else {
                htConsecutiveRetries = 0
                htConsecutiveSuccesses++
                htHoldCleanAcks++
                if (htHoldCleanAcks >= STEP_UP_SUCCESS_STREAK) {
                    htRecoveryProbeCount = 0
                }
                if (htConsecutiveSuccesses >= STEP_UP_SUCCESS_STREAK && htStepIdx > 0) {
                    val prevMcs = currentHtMcs()
                    htStepIdx--
                    val nextMcs = currentHtMcs()
                    htConsecutiveSuccesses = 0
                    val note = "MCS$prevMcs->MCS$nextMcs (${HT_RATES_MBPS[nextMcs]} Mbps)"
                    if (htTransitions.size < 40) htTransitions += note
                    return "HT rate step-up $note"
                }
            }
            return null
        }

        @Synchronized
        fun formatSummary(): String {
            return if (activeHtMode) {
                val curMcs = currentHtMcs()
                val cur = HT_RATES_MBPS[curMcs]
                if (htTransitions.isEmpty()) {
                    "HT MCS$curMcs ($cur Mbps, 0 transitions)"
                } else {
                    "HT MCS$curMcs ($cur Mbps, transitions=${htTransitions.joinToString(", ")})"
                }
            } else if (htTransitions.isNotEmpty()) {
                "${ofdmDelegate.formatSummary()} [HT transitions: ${htTransitions.joinToString(", ")}]"
            } else {
                ofdmDelegate.formatSummary()
            }
        }
    }

    /**
     * Computes MT_CCK_PROT_CFG..MT_GF40_PROT_CFG (0x1364..0x1378, 6 words) per
     * reference/linux-mt7601u/mac.c:mt7601u_mac_set_protection.
     */
    fun computeHtProtectionRegisters(
        legacyProt: Boolean,
        htOpMode: Int,
    ): IntArray {
        val protNavShort = 1 shl 18
        val protRtsThrEn = 1 shl 26
        val protCtrlRtsCts = 1 shl 16
        val protCtrlCts2Self = 1 shl 17
        val protTxopAllowAll = 0x3F shl 20
        val protTxopAllowBw20 = protTxopAllowAll and ((1 shl 23) or (1 shl 25)).inv()
        val rateCck11 = 0x0003
        val rateOfdm24 = 0x4004
        val rateDupOfdm24 = 0x4084

        val prot = IntArray(6)
        prot[0] = protNavShort or protTxopAllowAll or protRtsThrEn
        prot[1] = prot[0] or (if (legacyProt) protCtrlCts2Self else 0)
        prot[2] = protNavShort or protTxopAllowBw20
        prot[4] = prot[2]
        prot[3] = protNavShort or protTxopAllowAll
        prot[5] = prot[3]

        if (legacyProt) {
            for (i in 2..5) prot[i] = prot[i] or rateCck11
        } else {
            prot[2] = prot[2] or rateOfdm24
            prot[3] = prot[3] or rateDupOfdm24
            prot[4] = prot[4] or rateOfdm24
            prot[5] = prot[5] or rateDupOfdm24
        }

        val mode = htOpMode and 0x03
        val nonGf = (htOpMode and 0x04) != 0
        val htRts = BooleanArray(4)
        when (mode) {
            1, 3 -> { // NONMEMBER, NONHT_MIXED
                htRts[0] = true; htRts[1] = true; htRts[2] = true; htRts[3] = true
            }
            2 -> { // 20MHZ
                htRts[1] = true; htRts[3] = true
            }
        }
        if (nonGf) {
            htRts[2] = true; htRts[3] = true
        }
        for (i in 0 until 4) {
            if (htRts[i]) {
                prot[i + 2] = prot[i + 2] or protCtrlRtsCts
            }
        }
        return prot
    }

    /**
     * Merges AP CCK rates with all 8 OFDM rates (6, 9, 12, 18, 24, 36, 48, 54 Mbps),
     * preserving basic-rate bits (0x80) advertised by the AP, with max 8 bytes in Tag 1
     * (Supported Rates) and remaining bytes in Tag 50 (Extended Supported Rates).
     * Never adds HT (Tag 45) rates.
     */
    fun mergeOfdmRatesForAssoc(
        apSupportedRates: ByteArray,
        apExtendedRates: ByteArray,
    ): Pair<ByteArray, ByteArray> {
        val byBaseRate = LinkedHashMap<Int, Int>()
        fun ingest(bytes: ByteArray) {
            for (raw in bytes) {
                val u = raw.toInt() and 0xFF
                val base = u and 0x7F
                if (base == 0 || base == 0x7F) continue // ignore BSS membership selectors
                val existing = byBaseRate[base]
                if (existing == null || (u and 0x80) != 0) {
                    byBaseRate[base] = u
                }
            }
        }
        ingest(apSupportedRates)
        ingest(apExtendedRates)

        for (ofdmRaw in IEEE_OFDM_RATE_BYTES) {
            val base = ofdmRaw.toInt() and 0x7F
            if (!byBaseRate.containsKey(base)) {
                byBaseRate[base] = base
            }
        }

        val sorted = byBaseRate.entries
            .sortedBy { it.key }
            .map { it.value.toByte() }
            .toByteArray()

        val suppCount = minOf(8, sorted.size)
        val supp = sorted.copyOfRange(0, suppCount)
        val ext = if (sorted.size > 8) sorted.copyOfRange(8, sorted.size) else ByteArray(0)
        return supp to ext
    }

    /**
     * Builds unencrypted 24-byte 802.11 Null-Data keepalive (ToDS=1, PM=0, Protected=0).
     * Transmit with WIV=1 so hardware does not look up a key/IV.
     */
    fun buildNullDataKeepaliveMpdu(
        apBssid: ByteArray,
        chipMac: ByteArray,
    ): ByteArray {
        require(apBssid.size == 6) { "apBssid must be 6 bytes" }
        require(chipMac.size == 6) { "chipMac must be 6 bytes" }
        val mpdu = ByteArray(24)
        writeLe16(mpdu, 0, FC_DATA_NULL_TODS)
        writeLe16(mpdu, 2, 0x0000)
        apBssid.copyInto(mpdu, destinationOffset = 4)  // A1 = BSSID
        chipMac.copyInto(mpdu, destinationOffset = 10) // A2 = STA MAC
        apBssid.copyInto(mpdu, destinationOffset = 16) // A3 = BSSID
        writeLe16(mpdu, 22, 0x0000)
        return mpdu
    }

    /**
     * Builds a 60-byte Protected ARP Reply MPDU (NO 8B IV slot; WIV=0) answering an
     * incoming ARP Request targeting our leased IP.
     */
    fun buildProtectedArpReplyMpdu(
        apBssid: ByteArray,
        chipMac: ByteArray,
        requesterMac: ByteArray,
        requesterIpBytes: ByteArray,
        ourIpBytes: ByteArray,
        protectedBit: Boolean = true,
    ): ByteArray {
        require(apBssid.size == 6) { "apBssid must be 6 bytes" }
        require(chipMac.size == 6) { "chipMac must be 6 bytes" }
        require(requesterMac.size == 6) { "requesterMac must be 6 bytes" }
        require(requesterIpBytes.size == 4) { "requesterIpBytes must be 4 bytes" }
        require(ourIpBytes.size == 4) { "ourIpBytes must be 4 bytes" }

        val mpdu = ByteArray(24 + Mt7601uWpa2CompleteFrames.LLC_SNAP_ARP.size + Mt7601uWpa2CompleteFrames.ARP_PAYLOAD_LEN)
        val fc = if (protectedBit) Mt7601uWpa2CompleteFrames.FC_DATA_TODS_PROTECTED else Mt7601uWpa2CompleteFrames.FC_DATA_TODS
        writeLe16(mpdu, 0, fc)
        writeLe16(mpdu, 2, 0x0000)
        apBssid.copyInto(mpdu, destinationOffset = 4)
        chipMac.copyInto(mpdu, destinationOffset = 10)
        requesterMac.copyInto(mpdu, destinationOffset = 16)
        writeLe16(mpdu, 22, 0x0000)

        Mt7601uWpa2CompleteFrames.LLC_SNAP_ARP.copyInto(mpdu, destinationOffset = 24)
        val arpOff = 24 + Mt7601uWpa2CompleteFrames.LLC_SNAP_ARP.size
        writeBe16(mpdu, arpOff + 0, Mt7601uWpa2CompleteFrames.ARP_HTYPE_ETHERNET)
        writeBe16(mpdu, arpOff + 2, Mt7601uWpa2CompleteFrames.ARP_PTYPE_IPV4)
        mpdu[arpOff + 4] = 6
        mpdu[arpOff + 5] = 4
        writeBe16(mpdu, arpOff + 6, Mt7601uWpa2CompleteFrames.ARP_OPER_REPLY)
        chipMac.copyInto(mpdu, destinationOffset = arpOff + 8)           // SHA = our MAC
        ourIpBytes.copyInto(mpdu, destinationOffset = arpOff + 14)       // SPA = our IP
        requesterMac.copyInto(mpdu, destinationOffset = arpOff + 18)     // THA = requester MAC
        requesterIpBytes.copyInto(mpdu, destinationOffset = arpOff + 24) // TPA = requester IP
        return mpdu
    }

    /**
     * Builds a Protected 802.11 Data MPDU carrying a DHCP RENEW REQUEST (RFC 2131 RENEWING state:
     * ciaddr = leasedIp, srcIp = leasedIp, dstIp = serverIp (or broadcast), flags=0, option 53=3).
     */
    fun buildProtectedDhcpRenewMpdu(
        apBssid: ByteArray,
        chipMac: ByteArray,
        dstMac: ByteArray?,
        serverIpBytes: ByteArray?,
        clientIpBytes: ByteArray,
        xid: Int,
        protectedBit: Boolean = true,
    ): ByteArray {
        require(apBssid.size == 6) { "apBssid must be 6 bytes" }
        require(chipMac.size == 6) { "chipMac must be 6 bytes" }
        require(dstMac == null || dstMac.size == 6) { "dstMac must be 6 bytes" }
        require(serverIpBytes == null || serverIpBytes.size == 4) { "serverIpBytes must be 4 bytes" }
        require(clientIpBytes.size == 4) { "clientIpBytes must be 4 bytes" }

        val udpTotalLen = Mt7601uDhcpFrames.UDP_HDR_LEN + Mt7601uDhcpFrames.DHCP_MIN_BOOTP_LEN
        val ipTotalLen = Mt7601uDhcpFrames.IPV4_HDR_LEN + udpTotalLen
        val mpdu = ByteArray(24 + Mt7601uDhcpFrames.LLC_SNAP_IPV4.size + ipTotalLen)

        val l2Dst = dstMac ?: byteArrayOf(-1, -1, -1, -1, -1, -1)
        val ipDst = serverIpBytes ?: byteArrayOf(-1, -1, -1, -1)

        val fc = if (protectedBit) Mt7601uWpa2CompleteFrames.FC_DATA_TODS_PROTECTED else Mt7601uWpa2CompleteFrames.FC_DATA_TODS
        writeLe16(mpdu, 0, fc)
        writeLe16(mpdu, 2, 0x0000)
        apBssid.copyInto(mpdu, destinationOffset = 4)
        chipMac.copyInto(mpdu, destinationOffset = 10)
        l2Dst.copyInto(mpdu, destinationOffset = 16)
        writeLe16(mpdu, 22, 0x0000)

        Mt7601uDhcpFrames.LLC_SNAP_IPV4.copyInto(mpdu, destinationOffset = 24)
        val ipOff = 24 + Mt7601uDhcpFrames.LLC_SNAP_IPV4.size
        mpdu[ipOff + 0] = 0x45
        mpdu[ipOff + 1] = 0x00
        writeBe16(mpdu, ipOff + 2, ipTotalLen)
        writeBe16(mpdu, ipOff + 4, ((xid ushr 16) xor 0x0003) and 0xFFFF)
        writeBe16(mpdu, ipOff + 6, 0x0000)
        mpdu[ipOff + 8] = 64
        mpdu[ipOff + 9] = Mt7601uDhcpFrames.IP_PROTO_UDP.toByte()
        clientIpBytes.copyInto(mpdu, destinationOffset = ipOff + 12)
        ipDst.copyInto(mpdu, destinationOffset = ipOff + 16)
        writeBe16(mpdu, ipOff + 10, Mt7601uDhcpFrames.computeIpv4HeaderChecksum(mpdu, ipOff))

        val udpOff = ipOff + Mt7601uDhcpFrames.IPV4_HDR_LEN
        writeBe16(mpdu, udpOff + 0, Mt7601uDhcpFrames.DHCP_CLIENT_PORT)
        writeBe16(mpdu, udpOff + 2, Mt7601uDhcpFrames.DHCP_SERVER_PORT)
        writeBe16(mpdu, udpOff + 4, udpTotalLen)
        writeBe16(mpdu, udpOff + 6, 0x0000)

        val bootpOff = udpOff + Mt7601uDhcpFrames.UDP_HDR_LEN
        mpdu[bootpOff + 0] = Mt7601uDhcpFrames.BOOTP_OP_REQUEST.toByte()
        mpdu[bootpOff + 1] = Mt7601uDhcpFrames.BOOTP_HTYPE_ETHERNET.toByte()
        mpdu[bootpOff + 2] = Mt7601uDhcpFrames.BOOTP_HLEN_ETHERNET.toByte()
        mpdu[bootpOff + 3] = 0x00
        writeBe32(mpdu, bootpOff + 4, xid)
        clientIpBytes.copyInto(mpdu, destinationOffset = bootpOff + 12) // ciaddr = leasedIp
        chipMac.copyInto(mpdu, destinationOffset = bootpOff + 28)
        Mt7601uDhcpFrames.DHCP_MAGIC_COOKIE.copyInto(mpdu, destinationOffset = bootpOff + Mt7601uDhcpFrames.BOOTP_FIXED_LEN)

        var optPos = bootpOff + Mt7601uDhcpFrames.BOOTP_FIXED_LEN + Mt7601uDhcpFrames.BOOTP_MAGIC_COOKIE_LEN
        mpdu[optPos++] = Mt7601uDhcpFrames.DHCP_OPT_MSG_TYPE.toByte()
        mpdu[optPos++] = 1
        mpdu[optPos++] = Mt7601uDhcpPingFrames.DHCP_MSG_REQUEST.toByte()
        mpdu[optPos++] = Mt7601uDhcpFrames.DHCP_OPT_PARAM_REQ_LIST.toByte()
        mpdu[optPos++] = PARAM_REQ_LIST_17A.size.toByte()
        PARAM_REQ_LIST_17A.copyInto(mpdu, destinationOffset = optPos)
        optPos += PARAM_REQ_LIST_17A.size
        mpdu[optPos] = Mt7601uDhcpFrames.DHCP_OPT_END.toByte()
        return mpdu
    }

    /**
     * Builds a Protected 802.11 Data MPDU carrying an ICMP Echo Request with configurable
     * [payloadLen] (e.g., 1000 bytes for Step 17a validation) and valid IPv4 + ICMP checksums.
     */
    fun buildProtectedIcmpEchoRequestPayloadMpdu(
        apBssid: ByteArray,
        chipMac: ByteArray,
        routerMac: ByteArray,
        srcIpBytes: ByteArray,
        dstIpBytes: ByteArray,
        id: Int,
        seq: Int,
        payloadLen: Int = 1000,
        protectedBit: Boolean = true,
    ): ByteArray {
        require(apBssid.size == 6) { "apBssid must be 6 bytes" }
        require(chipMac.size == 6) { "chipMac must be 6 bytes" }
        require(routerMac.size == 6) { "routerMac must be 6 bytes" }
        require(srcIpBytes.size == 4) { "srcIpBytes must be 4 bytes" }
        require(dstIpBytes.size == 4) { "dstIpBytes must be 4 bytes" }
        require(payloadLen in 8..1472) { "payloadLen must be in 8..1472 bytes" }

        val icmpMsgLen = Mt7601uDhcpPingFrames.ICMP_HDR_LEN + payloadLen
        val ipTotalLen = Mt7601uDhcpFrames.IPV4_HDR_LEN + icmpMsgLen
        val mpdu = ByteArray(24 + Mt7601uDhcpFrames.LLC_SNAP_IPV4.size + ipTotalLen)

        val fc = if (protectedBit) Mt7601uWpa2CompleteFrames.FC_DATA_TODS_PROTECTED else Mt7601uWpa2CompleteFrames.FC_DATA_TODS
        writeLe16(mpdu, 0, fc)
        writeLe16(mpdu, 2, 0x0000)
        apBssid.copyInto(mpdu, destinationOffset = 4)
        chipMac.copyInto(mpdu, destinationOffset = 10)
        routerMac.copyInto(mpdu, destinationOffset = 16)
        writeLe16(mpdu, 22, 0x0000)

        Mt7601uDhcpFrames.LLC_SNAP_IPV4.copyInto(mpdu, destinationOffset = 24)
        val ipOff = 24 + Mt7601uDhcpFrames.LLC_SNAP_IPV4.size
        mpdu[ipOff + 0] = 0x45
        mpdu[ipOff + 1] = 0x00
        writeBe16(mpdu, ipOff + 2, ipTotalLen)
        writeBe16(mpdu, ipOff + 4, (id xor seq) and 0xFFFF)
        writeBe16(mpdu, ipOff + 6, 0x0000)
        mpdu[ipOff + 8] = 64
        mpdu[ipOff + 9] = Mt7601uDhcpPingFrames.IP_PROTO_ICMP.toByte()
        srcIpBytes.copyInto(mpdu, destinationOffset = ipOff + 12)
        dstIpBytes.copyInto(mpdu, destinationOffset = ipOff + 16)
        writeBe16(mpdu, ipOff + 10, Mt7601uDhcpFrames.computeIpv4HeaderChecksum(mpdu, ipOff))

        val icmpOff = ipOff + Mt7601uDhcpFrames.IPV4_HDR_LEN
        mpdu[icmpOff + 0] = Mt7601uDhcpPingFrames.ICMP_TYPE_ECHO_REQUEST.toByte()
        mpdu[icmpOff + 1] = 0x00
        writeBe16(mpdu, icmpOff + 2, 0x0000)
        writeBe16(mpdu, icmpOff + 4, id and 0xFFFF)
        writeBe16(mpdu, icmpOff + 6, seq and 0xFFFF)

        val payloadOff = icmpOff + Mt7601uDhcpPingFrames.ICMP_HDR_LEN
        for (i in 0 until payloadLen) {
            mpdu[payloadOff + i] = (0x61 + (i % 23)).toByte()
        }
        val icmpCsum = Mt7601uDhcpPingFrames.computeInternetChecksum(mpdu, icmpOff, icmpMsgLen)
        writeBe16(mpdu, icmpOff + 2, icmpCsum)
        return mpdu
    }

    /**
     * Builds a Protected 802.11 Data MPDU carrying a standard UDP DNS A-record query
     * (RD=1, QTYPE=A, QCLASS=IN) with valid IPv4 + RFC 768 UDP pseudo-header checksum.
     */
    fun buildProtectedUdpDnsQueryMpdu(
        apBssid: ByteArray,
        chipMac: ByteArray,
        dstMac: ByteArray,
        srcIpBytes: ByteArray,
        dnsIpBytes: ByteArray,
        srcPort: Int,
        txId: Int,
        qname: String = DEFAULT_DNS_QUERY_DOMAIN,
        protectedBit: Boolean = true,
    ): ByteArray {
        require(apBssid.size == 6) { "apBssid must be 6 bytes" }
        require(chipMac.size == 6) { "chipMac must be 6 bytes" }
        require(dstMac.size == 6) { "dstMac must be 6 bytes" }
        require(srcIpBytes.size == 4) { "srcIpBytes must be 4 bytes" }
        require(dnsIpBytes.size == 4) { "dnsIpBytes must be 4 bytes" }

        val encodedName = encodeDnsQname(qname)
        val dnsLen = DNS_HDR_LEN + encodedName.size + 4
        val udpTotalLen = Mt7601uDhcpFrames.UDP_HDR_LEN + dnsLen
        val ipTotalLen = Mt7601uDhcpFrames.IPV4_HDR_LEN + udpTotalLen
        val mpdu = ByteArray(24 + Mt7601uDhcpFrames.LLC_SNAP_IPV4.size + ipTotalLen)

        val fc = if (protectedBit) Mt7601uWpa2CompleteFrames.FC_DATA_TODS_PROTECTED else Mt7601uWpa2CompleteFrames.FC_DATA_TODS
        writeLe16(mpdu, 0, fc)
        writeLe16(mpdu, 2, 0x0000)
        apBssid.copyInto(mpdu, destinationOffset = 4)
        chipMac.copyInto(mpdu, destinationOffset = 10)
        dstMac.copyInto(mpdu, destinationOffset = 16)
        writeLe16(mpdu, 22, 0x0000)

        Mt7601uDhcpFrames.LLC_SNAP_IPV4.copyInto(mpdu, destinationOffset = 24)
        val ipOff = 24 + Mt7601uDhcpFrames.LLC_SNAP_IPV4.size
        mpdu[ipOff + 0] = 0x45
        mpdu[ipOff + 1] = 0x00
        writeBe16(mpdu, ipOff + 2, ipTotalLen)
        writeBe16(mpdu, ipOff + 4, txId and 0xFFFF)
        writeBe16(mpdu, ipOff + 6, 0x0000)
        mpdu[ipOff + 8] = 64
        mpdu[ipOff + 9] = Mt7601uDhcpFrames.IP_PROTO_UDP.toByte()
        srcIpBytes.copyInto(mpdu, destinationOffset = ipOff + 12)
        dnsIpBytes.copyInto(mpdu, destinationOffset = ipOff + 16)
        writeBe16(mpdu, ipOff + 10, Mt7601uDhcpFrames.computeIpv4HeaderChecksum(mpdu, ipOff))

        val udpOff = ipOff + Mt7601uDhcpFrames.IPV4_HDR_LEN
        writeBe16(mpdu, udpOff + 0, srcPort and 0xFFFF)
        writeBe16(mpdu, udpOff + 2, DNS_PORT)
        writeBe16(mpdu, udpOff + 4, udpTotalLen)
        writeBe16(mpdu, udpOff + 6, 0x0000)

        val dnsOff = udpOff + Mt7601uDhcpFrames.UDP_HDR_LEN
        writeBe16(mpdu, dnsOff + 0, txId and 0xFFFF)
        writeBe16(mpdu, dnsOff + 2, 0x0100) // Standard query, Recursion Desired
        writeBe16(mpdu, dnsOff + 4, 1)      // QDCOUNT = 1
        encodedName.copyInto(mpdu, destinationOffset = dnsOff + DNS_HDR_LEN)
        val qTail = dnsOff + DNS_HDR_LEN + encodedName.size
        writeBe16(mpdu, qTail + 0, DNS_TYPE_A)
        writeBe16(mpdu, qTail + 2, DNS_CLASS_IN)

        val udpChecksum = computeUdpIpv4Checksum(mpdu, ipOff, udpOff, udpTotalLen)
        writeBe16(mpdu, udpOff + 6, if (udpChecksum == 0) 0xFFFF else udpChecksum)
        return mpdu
    }

    private fun encodeDnsQname(qname: String): ByteArray {
        val labels = qname.trim().trimEnd('.').split('.').filter { it.isNotEmpty() }
        val total = labels.sumOf { 1 + it.length } + 1
        val out = ByteArray(total)
        var pos = 0
        for (lbl in labels) {
            val raw = lbl.toByteArray(Charsets.US_ASCII)
            val len = raw.size.coerceAtMost(63)
            out[pos++] = len.toByte()
            raw.copyInto(out, destinationOffset = pos, endIndex = len)
            pos += len
        }
        out[pos] = 0x00
        return out
    }

    private fun computeUdpIpv4Checksum(buf: ByteArray, ipOff: Int, udpOff: Int, udpLen: Int): Int {
        var sum = 0L
        // Pseudo-header: srcIp (4B) + dstIp (4B)
        for (i in 0 until 4 step 2) {
            sum += (((buf[ipOff + 12 + i].toInt() and 0xFF) shl 8) or (buf[ipOff + 13 + i].toInt() and 0xFF)).toLong()
            sum += (((buf[ipOff + 16 + i].toInt() and 0xFF) shl 8) or (buf[ipOff + 17 + i].toInt() and 0xFF)).toLong()
        }
        sum += Mt7601uDhcpFrames.IP_PROTO_UDP.toLong()
        sum += udpLen.toLong()
        var idx = 0
        while (idx + 1 < udpLen) {
            val word = if (idx == 6) {
                0
            } else {
                ((buf[udpOff + idx].toInt() and 0xFF) shl 8) or (buf[udpOff + idx + 1].toInt() and 0xFF)
            }
            sum += word.toLong()
            idx += 2
        }
        if (idx < udpLen) {
            sum += ((buf[udpOff + idx].toInt() and 0xFF) shl 8).toLong()
        }
        while ((sum ushr 16) != 0L) {
            sum = (sum and 0xFFFFL) + (sum ushr 16)
        }
        return (sum.inv() and 0xFFFFL).toInt()
    }

    // ---- Session RX Events & URB Parser ----

    data class SessionDhcpReply(
        val msgType: Int, // ACK (5) or NAK (6)
        val xid: Int,
        val leasedIp: String?,
        val serverId: String?,
        val subnetMask: String?,
        val routers: List<String>,
        val dnsServers: List<String>,
        val leaseTimeSec: Long?,
        val t1RenewalSec: Long?,
        val nakMessage: String?,
    )

    data class IncomingArpRequest(
        val senderMac: ByteArray,
        val senderIp: ByteArray,
    )

    data class IncomingIcmpEchoReply(
        val srcIp: String,
        val dstIp: String,
        val id: Int,
        val seq: Int,
        val payloadLen: Int,
        val ttl: Int,
    )

    data class DnsReplyMatch(
        val txId: Int,
        val dstPort: Int,
        val rcode: Int,
        val answersIpv4: List<String>,
    )

    data class AddbaRequestInfo(
        val dialogToken: Int,
        val tid: Int,
        val amsduSupported: Boolean,
        val immediatePolicy: Boolean,
        val bufSize: Int,
        val timeout: Int,
        val startSeqNum: Int,
    )

    data class AddbaResponseInfo(
        val dialogToken: Int,
        val statusCode: Int,
        val tid: Int,
        val amsduSupported: Boolean,
        val immediatePolicy: Boolean,
        val bufSize: Int,
        val timeout: Int,
    )

    data class DelbaInfo(
        val isInitiator: Boolean,
        val tid: Int,
        val reasonCode: Int,
    )

    sealed interface SessionRxEvent {
        data class DeauthOrDisassoc(val reason: Int) : SessionRxEvent
        data class GroupM1(val eapol: Mt7601uWpa2Frames.ParsedEapolKey) : SessionRxEvent
        data class ArpRequestForUs(val req: IncomingArpRequest) : SessionRxEvent
        data class ArpReply(val match: Mt7601uDhcpPingFrames.RouterArpReplyMatch) : SessionRxEvent
        data class DhcpOffer(val offer: Mt7601uDhcpFrames.DhcpOfferMatch) : SessionRxEvent
        data class DhcpReply(val reply: SessionDhcpReply) : SessionRxEvent
        data class IcmpEchoReply(val reply: IncomingIcmpEchoReply) : SessionRxEvent
        data class DnsResponse(val reply: DnsReplyMatch) : SessionRxEvent
        data class AddbaRequest(val info: AddbaRequestInfo) : SessionRxEvent
        data class AddbaResponse(val info: AddbaResponseInfo) : SessionRxEvent
        data class Delba(val info: DelbaInfo) : SessionRxEvent
    }

    data class TunIpv4Candidate(
        val rawPacket: ByteArray,
        val matchedEvent: SessionRxEvent? = null,
    )

    data class SessionRxUrbResult(
        val framesInUrb: Int,
        val malformedSegments: Int,
        val crcErrors: Int,
        val icvErrors: Int,
        val micErrors: Int,
        val badLengthDrops: Int,
        val groupEncryptedDecryptOk: Int,
        val events: List<SessionRxEvent>,
        val amsduDrops: Int = 0,
        val ipv6Drops: Int = 0,
        val otherProtoDrops: Int = 0,
        val badIpv4Drops: Int = 0,
        val notDecryptedDrops: Int = 0,
        val echoedMulticastDrops: Int = 0,
        val tunIpv4Packets: List<TunIpv4Candidate> = emptyList(),
        val apBeaconCount: Int = 0,
        val checksumErrors: Int = 0,
        val checksumHwFlagged: Int = 0,
        val checksumHwFalsePositives: Int = 0,
        val checksumSwCorruptDrops: Int = 0,
        val checksumSamples: List<String> = emptyList(),
        val amsduDecoded: Int = 0,
        val amsduSubframes: Int = 0,
        val fragReassembled: Int = 0,
        val fragDrops: Int = 0,
        val dupDrops: Int = 0,
        val latestApRssiDbm: Int? = null,
    )

    /**
     * Thread-safe 802.11 unicast retry deduplicator & fragment reassembler for RX data MPDUs.
     */
    class RxFragAndDupTracker(
        private val fragTimeoutMs: Long = 2_000L,
        private val maxFragEntries: Int = 16,
        private val maxRecentSeqs: Int = 64,
    ) {
        private data class FragAssembly(
            val createdAtMs: Long,
            val expectedIvShift: Int,
            var expectedFragNum: Int,
            var totalBytes: Int,
            val chunks: MutableList<ByteArray> = mutableListOf(),
        )

        private val recentKeys = ArrayDeque<Int>(maxRecentSeqs)
        private val activeFrags = LinkedHashMap<Int, FragAssembly>()

        private fun seqKey(tid: Int, seqNum: Int, fragNum: Int): Int =
            ((tid and 0x1F) shl 16) or ((seqNum and 0x0FFF) shl 4) or (fragNum and 0x0F)

        private fun fragEntryKey(tid: Int, seqNum: Int): Int =
            ((tid and 0x1F) shl 12) or (seqNum and 0x0FFF)

        @Synchronized
        fun checkAndRecordDuplicate(
            tid: Int,
            seqNum: Int,
            fragNum: Int,
            isRetry: Boolean,
        ): Boolean {
            val k = seqKey(tid, seqNum, fragNum)
            if (isRetry && recentKeys.contains(k)) {
                return true
            }
            if (!recentKeys.contains(k)) {
                if (recentKeys.size >= maxRecentSeqs) {
                    recentKeys.removeFirst()
                }
                recentKeys.addLast(k)
            }
            return false
        }

        enum class FragStepOutcomeKind {
            BUFFERED,
            ASSEMBLED,
            DROPPED,
        }

        data class FragStepResult(
            val kind: FragStepOutcomeKind,
            val assembledBody: ByteArray? = null,
            val expiredCount: Int = 0,
        )

        @Synchronized
        fun ingestFragment(
            tid: Int,
            seqNum: Int,
            fragNum: Int,
            moreFragments: Boolean,
            nowMs: Long = System.currentTimeMillis(),
            ivShiftForFrag0: Int,
            extractSlice: (ivShift: Int) -> ByteArray?,
        ): FragStepResult {
            var expired = 0
            val it = activeFrags.entries.iterator()
            while (it.hasNext()) {
                val entry = it.next()
                if (nowMs - entry.value.createdAtMs > fragTimeoutMs) {
                    it.remove()
                    expired++
                }
            }
            val key = fragEntryKey(tid, seqNum)
            if (fragNum == 0) {
                val slice = extractSlice(ivShiftForFrag0)
                if (slice == null || slice.isEmpty()) {
                    return FragStepResult(FragStepOutcomeKind.DROPPED, expiredCount = expired)
                }
                val existing = activeFrags.remove(key)
                if (existing != null) {
                    expired++
                }
                while (activeFrags.size >= maxFragEntries) {
                    val eldest = activeFrags.entries.iterator().next().key
                    activeFrags.remove(eldest)
                    expired++
                }
                activeFrags[key] = FragAssembly(
                    createdAtMs = nowMs,
                    expectedIvShift = ivShiftForFrag0,
                    expectedFragNum = 1,
                    totalBytes = slice.size,
                    chunks = mutableListOf(slice),
                )
                return FragStepResult(FragStepOutcomeKind.BUFFERED, expiredCount = expired)
            }

            val assembly = activeFrags[key]
                ?: return FragStepResult(FragStepOutcomeKind.DROPPED, expiredCount = expired)
            if (fragNum != assembly.expectedFragNum) {
                if (fragNum < assembly.expectedFragNum) {
                    // Duplicate earlier fragment
                    return FragStepResult(FragStepOutcomeKind.DROPPED, expiredCount = expired)
                }
                activeFrags.remove(key)
                return FragStepResult(FragStepOutcomeKind.DROPPED, expiredCount = expired)
            }
            val slice = extractSlice(assembly.expectedIvShift)
            if (slice == null || slice.isEmpty() || assembly.totalBytes + slice.size > 4096) {
                activeFrags.remove(key)
                return FragStepResult(FragStepOutcomeKind.DROPPED, expiredCount = expired)
            }
            assembly.chunks += slice
            assembly.totalBytes += slice.size
            assembly.expectedFragNum = fragNum + 1
            if (!moreFragments) {
                activeFrags.remove(key)
                val combined = ByteArray(assembly.totalBytes)
                var pos = 0
                for (c in assembly.chunks) {
                    c.copyInto(combined, pos)
                    pos += c.size
                }
                return FragStepResult(
                    kind = FragStepOutcomeKind.ASSEMBLED,
                    assembledBody = combined,
                    expiredCount = expired,
                )
            }
            return FragStepResult(FragStepOutcomeKind.BUFFERED, expiredCount = expired)
        }

        @Synchronized
        fun clear() {
            recentKeys.clear()
            activeFrags.clear()
        }
    }

    /**
     * Parses a complete EP 0x84 URB during an active Step 17a session.
     * Collects RX error/drop counters, group-key decrypted frame count (DECRYPT=1 on
     * multicast/broadcast DA), A-MSDU subframes, 802.11 fragments, and high-level L2/L3 events.
     */
    fun parseSessionRxBuffer(
        buffer: ByteArray,
        length: Int,
        chipMac: ByteArray,
        apBssid: ByteArray,
        ourIpBytes: ByteArray?,
        fragTracker: RxFragAndDupTracker? = null,
        allowUnencryptedData: Boolean = false,
        lnaGain: Int = 0,
        rssiOffset0: Int = 0,
    ): SessionRxUrbResult {
        require(chipMac.size == 6) { "chipMac must be 6 bytes" }
        require(apBssid.size == 6) { "apBssid must be 6 bytes" }

        val totalLen = length.coerceIn(0, buffer.size)
        if (totalLen == 0) {
            return SessionRxUrbResult(0, 0, 0, 0, 0, 0, 0, emptyList())
        }

        var offset = 0
        var remaining = totalLen
        var frames = 0
        var malformedSegments = 0
        var crcErrors = 0
        var icvErrors = 0
        var micErrors = 0
        var badLengthDrops = 0
        var groupDecryptOk = 0
        var amsduDrops = 0
        var ipv6Drops = 0
        var otherProtoDrops = 0
        var badIpv4Drops = 0
        var notDecryptedDrops = 0
        var echoedMulticastDrops = 0
        var apBeacons = 0
        var latestApRssiDbm: Int? = null
        var checksumErrors = 0
        var checksumHwFlagged = 0
        var checksumHwFalsePositives = 0
        var checksumSwCorruptDrops = 0
        val checksumSamples = mutableListOf<String>()
        var amsduDecoded = 0
        var amsduSubframes = 0
        var fragReassembled = 0
        var fragDrops = 0
        var dupDrops = 0
        val events = mutableListOf<SessionRxEvent>()
        val tunIpv4Packets = mutableListOf<TunIpv4Candidate>()
        val csumListener = CsumEvalCollector { verdict ->
            checksumHwFlagged++
            if (verdict.isCorrupt) {
                checksumSwCorruptDrops++
                checksumErrors++
            } else {
                checksumHwFalsePositives++
            }
            if (checksumSamples.size < 4) {
                checksumSamples += verdict.sampleLine
            }
        }

        while (remaining >= Mt7601uPassiveScanner.MT_RX_MIN_SEG_LEN) {
            val dmaLen = Mt7601uProtocol.decodeLe16(buffer, offset)
            if (dmaLen == 0 && frames > 0 && isAllZeroSlice(buffer, offset, totalLen)) {
                break
            }
            if (dmaLen == 0 ||
                (dmaLen and 0x03) != 0 ||
                dmaLen < Mt7601uPassiveScanner.MT_RX_MIN_SEG_LEN ||
                dmaLen + Mt7601uPassiveScanner.MT_DMA_HDRS > remaining
            ) {
                malformedSegments++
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

                if ((rxinfo and Mt7601uPassiveScanner.MT_RXINFO_CRCERR) != 0) {
                    crcErrors++
                } else if (trueLen !in 24..mpduAvail || mpduOffset + 24 > buffer.size) {
                    badLengthDrops++
                } else {
                    val fc = Mt7601uProtocol.decodeLe16(buffer, mpduOffset)
                    val fType = (fc ushr 2) and 0x03
                    val fSubtype = (fc ushr 4) and 0x0F
                    val hasL2Pad = (rxinfo and Mt7601uPassiveScanner.MT_RXINFO_L2PAD) != 0
                    val isToUs = bytesEqual(buffer, mpduOffset + 4, chipMac)
                    val isMulticastOrBroadcast = (buffer[mpduOffset + 4].toInt() and 0x01) != 0
                    val isFromApTa = bytesEqual(buffer, mpduOffset + 10, apBssid)

                    if (fType == Mt7601uWpa2Frames.IEEE80211_FTYPE_MGMT &&
                        isToUs &&
                        (isFromApTa || bytesEqual(buffer, mpduOffset + 16, apBssid)) &&
                        (fSubtype == Mt7601uWpa2Frames.IEEE80211_STYPE_DEAUTH ||
                            fSubtype == Mt7601uWpa2Frames.IEEE80211_STYPE_DISASSOC)
                    ) {
                        val hdrLen = 24 + if ((fc and 0x8000) != 0) 4 else 0
                        val padBytes = if (hasL2Pad) 2 else 0
                        val bodyOffset = mpduOffset + hdrLen + padBytes
                        val bodyLen = trueLen - hdrLen
                        val reason = if (bodyLen >= 2 && bodyOffset + 2 <= buffer.size) {
                            Mt7601uProtocol.decodeLe16(buffer, bodyOffset)
                        } else {
                            0
                        }
                        events += SessionRxEvent.DeauthOrDisassoc(reason)
                    } else if (fType == Mt7601uWpa2Frames.IEEE80211_FTYPE_MGMT &&
                        isToUs &&
                        (isFromApTa || bytesEqual(buffer, mpduOffset + 16, apBssid)) &&
                        fSubtype == IEEE80211_STYPE_ACTION
                    ) {
                        val hdrLen = 24 + if ((fc and 0x8000) != 0) 4 else 0
                        val padBytes = if (hasL2Pad) 2 else 0
                        val bodyOffset = mpduOffset + hdrLen + padBytes
                        val bodyLen = trueLen - hdrLen
                        parseBlockAckActionBody(buffer, bodyOffset, minOf(bodyLen, mpduAvail - hdrLen - padBytes))?.let {
                            events += it
                        }
                    } else if (fType == Mt7601uWpa2Frames.IEEE80211_FTYPE_MGMT &&
                        fSubtype == 8 &&
                        (isFromApTa || bytesEqual(buffer, mpduOffset + 16, apBssid))
                    ) {
                        apBeacons++
                        val rxRate = Mt7601uProtocol.decodeLe16(buffer, rxwiOffset + 10)
                        val rxAnt = buffer[rxwiOffset + 17].toInt() and 0xFF
                        val rxGain = buffer[rxwiOffset + 18].toInt() and 0xFF
                        latestApRssiDbm = Mt7601uPassiveScanner.calculateRssi(
                            rate = rxRate,
                            antByte = rxAnt,
                            gainByte = rxGain,
                            lnaGain = lnaGain,
                            rssiOffset0 = rssiOffset0,
                        )
                    } else if (fType == Mt7601uWpa2Frames.IEEE80211_FTYPE_DATA) {
                        val flags = Mt7601uWpa2CompleteFrames.decodeRxFlags(rxinfo, trueLen)
                        if (flags.icvErr) icvErrors++
                        if (flags.micErr) micErrors++
                        val isProtected = (fc and Mt7601uWpa2CompleteFrames.FC_PROTECTED_BIT) != 0
                        val rxInfoIpErr = (rxinfo and MT_RXINFO_IP_SUM_BYPASS) == 0 && (rxinfo and MT_RXINFO_IP_SUM_ERR) != 0
                        val rxInfoTcpErr = (rxinfo and MT_RXINFO_TCP_SUM_BYPASS) == 0 && (rxinfo and MT_RXINFO_TCP_SUM_ERR) != 0
                        val l3l4Done = (fceInfo and MT_RXD_PKT_INFO_L3L4_DONE) != 0
                        val fceCsumErr = l3l4Done &&
                            (fceInfo and (MT_RXD_PKT_INFO_UDP_ERR or MT_RXD_PKT_INFO_TCP_ERR or MT_RXD_PKT_INFO_IP_ERR)) != 0
                        val hwCsumFlagged = rxInfoIpErr || rxInfoTcpErr || fceCsumErr

                        if (isFromApTa && isMulticastOrBroadcast && flags.decrypt && !flags.icvErr && !flags.micErr) {
                            groupDecryptOk++
                        }

                        if (isFromApTa && (isToUs || isMulticastOrBroadcast) && (fSubtype and 0x04) == 0 && !flags.icvErr && !flags.micErr) {
                            if (isToUs) {
                                val rxRate = Mt7601uProtocol.decodeLe16(buffer, rxwiOffset + 10)
                                val rxAnt = buffer[rxwiOffset + 17].toInt() and 0xFF
                                val rxGain = buffer[rxwiOffset + 18].toInt() and 0xFF
                                latestApRssiDbm = Mt7601uPassiveScanner.calculateRssi(
                                    rate = rxRate,
                                    antByte = rxAnt,
                                    gainByte = rxGain,
                                    lnaGain = lnaGain,
                                    rssiOffset0 = rssiOffset0,
                                )
                            }
                            val isEchoedFromUs = (fc and 0x0300) == 0x0200 && bytesEqual(buffer, mpduOffset + 16, chipMac)
                            if (isEchoedFromUs) {
                                echoedMulticastDrops++
                            } else {
                                val hdrLen = Mt7601uWpa2Frames.computeDataHdrLen(fc, fSubtype)
                                val padBytes = if (hasL2Pad) 2 else 0
                                val isQosData = (fSubtype and 0x08) != 0
                                val qosCtrlOffset = mpduOffset + 24 + if ((fc and 0x0300) == 0x0300) 6 else 0
                                val qosCtrlWord = if (isQosData && qosCtrlOffset + 2 <= buffer.size) {
                                    Mt7601uProtocol.decodeLe16(buffer, qosCtrlOffset)
                                } else {
                                    0
                                }
                                val qosAmsduPresent = isQosData && (qosCtrlWord and 0x0080) != 0
                                val seqCtrl = Mt7601uProtocol.decodeLe16(buffer, mpduOffset + 22)
                                val fragNum = seqCtrl and 0x0F
                                val seqNum = (seqCtrl ushr 4) and 0x0FFF
                                val moreFragments = (fc and 0x0400) != 0
                                val isRetry = (fc and 0x0800) != 0
                                val tid = if (isQosData) (qosCtrlWord and 0x0F) else 16

                                val isDuplicate = if (fragTracker != null && isToUs) {
                                    fragTracker.checkAndRecordDuplicate(
                                        tid = tid,
                                        seqNum = seqNum,
                                        fragNum = fragNum,
                                        isRetry = isRetry,
                                    )
                                } else {
                                    false
                                }

                                if (isDuplicate) {
                                    dupDrops++
                                } else {
                                    val baseBodyOffset = mpduOffset + hdrLen + padBytes
                                    val baseBodyLen = trueLen - hdrLen
                                    val baseAvailRemaining = mpduAvail - (hdrLen + padBytes)
                                    val isAmsdu = (rxinfo and MT_RXINFO_AMSDU) != 0 || qosAmsduPresent
                                    val effectiveDecryptOk = flags.decrypt || (allowUnencryptedData && !isProtected)

                                    if (isAmsdu) {
                                        if (!effectiveDecryptOk) {
                                            notDecryptedDrops++
                                        } else {
                                            val ivShifts = if (flags.pnLen != 0 && isProtected) IV_SHIFTS_PROTECTED else IV_SHIFTS_NONE
                                            var subframesCount = 0
                                            for (shift in ivShifts) {
                                                val subRes = parseAmsduBody(
                                                    buffer = buffer,
                                                    bodyOffset = baseBodyOffset + shift,
                                                    bodyLen = minOf(baseBodyLen - shift, baseAvailRemaining - shift),
                                                    flags = flags,
                                                    isToUs = isToUs,
                                                    isBroadcast = isMulticastOrBroadcast,
                                                    chipMac = chipMac,
                                                    ourIpBytes = ourIpBytes,
                                                    allowUnencryptedData = allowUnencryptedData && !isProtected,
                                                    hwCsumFlagged = hwCsumFlagged,
                                                    rxInfo = rxinfo,
                                                    fceInfo = fceInfo,
                                                    csumCollector = csumListener,
                                                    onOutcome = { outcome ->
                                                        when (outcome) {
                                                            is PayloadParseOutcome.MatchedEvent -> {
                                                                events += outcome.event
                                                                outcome.tunCandidate?.let { tunIpv4Packets += it }
                                                            }
                                                            is PayloadParseOutcome.TunIpv4Only -> {
                                                                tunIpv4Packets += outcome.tunCandidate
                                                            }
                                                            PayloadParseOutcome.DropIpv6 -> ipv6Drops++
                                                            PayloadParseOutcome.DropOtherProto -> otherProtoDrops++
                                                            PayloadParseOutcome.DropBadIpv4 -> badIpv4Drops++
                                                            PayloadParseOutcome.DropBadChecksum -> badIpv4Drops++
                                                        }
                                                    },
                                                )
                                                if (subRes > 0) {
                                                    subframesCount = subRes
                                                    break
                                                }
                                            }
                                            if (subframesCount > 0) {
                                                amsduDecoded++
                                                amsduSubframes += subframesCount
                                            } else {
                                                amsduDrops++
                                            }
                                        }
                                    } else if (fragTracker != null && (fragNum > 0 || moreFragments)) {
                                        if (!effectiveDecryptOk) {
                                            notDecryptedDrops++
                                        } else {
                                            val ivShiftForFrag0 = resolveIvShiftForBody(
                                                buffer = buffer,
                                                baseBodyOffset = baseBodyOffset,
                                                baseBodyLen = minOf(baseBodyLen, baseAvailRemaining),
                                                hasPnSlot = flags.pnLen != 0 && isProtected,
                                            )
                                            val fragStep = fragTracker.ingestFragment(
                                                tid = tid,
                                                seqNum = seqNum,
                                                fragNum = fragNum,
                                                moreFragments = moreFragments,
                                                ivShiftForFrag0 = ivShiftForFrag0,
                                            ) { ivShift ->
                                                val sOff = baseBodyOffset + ivShift
                                                val sLen = minOf(baseBodyLen - ivShift, baseAvailRemaining - ivShift)
                                                if (sOff >= 0 && sLen > 0 && sOff + sLen <= buffer.size) {
                                                    buffer.copyOfRange(sOff, sOff + sLen)
                                                } else {
                                                    null
                                                }
                                            }
                                            if (fragStep.expiredCount > 0) {
                                                fragDrops += fragStep.expiredCount
                                            }
                                            when (fragStep.kind) {
                                                RxFragAndDupTracker.FragStepOutcomeKind.DROPPED -> fragDrops++
                                                RxFragAndDupTracker.FragStepOutcomeKind.BUFFERED -> {}
                                                RxFragAndDupTracker.FragStepOutcomeKind.ASSEMBLED -> {
                                                    fragReassembled++
                                                    val fullBody = fragStep.assembledBody
                                                    if (fullBody != null) {
                                                        val outcome = parseDecryptedOrEapolPayload(
                                                            buffer = fullBody,
                                                            bodyOffset = 0,
                                                            bodyLen = fullBody.size,
                                                            mpduAvailRemaining = fullBody.size,
                                                            flags = flags,
                                                            isToUs = isToUs,
                                                            isBroadcast = isMulticastOrBroadcast,
                                                            chipMac = chipMac,
                                                            ourIpBytes = ourIpBytes,
                                                            allowUnencryptedData = allowUnencryptedData && !isProtected,
                                                            hwCsumFlagged = hwCsumFlagged,
                                                            rxInfo = rxinfo,
                                                            fceInfo = fceInfo,
                                                            csumCollector = csumListener,
                                                        )
                                                        if (outcome != null) {
                                                            when (outcome) {
                                                                is PayloadParseOutcome.MatchedEvent -> {
                                                                    events += outcome.event
                                                                    outcome.tunCandidate?.let { tunIpv4Packets += it }
                                                                }
                                                                is PayloadParseOutcome.TunIpv4Only -> {
                                                                    tunIpv4Packets += outcome.tunCandidate
                                                                }
                                                                PayloadParseOutcome.DropIpv6 -> ipv6Drops++
                                                                PayloadParseOutcome.DropOtherProto -> otherProtoDrops++
                                                                PayloadParseOutcome.DropBadIpv4 -> badIpv4Drops++
                                                                PayloadParseOutcome.DropBadChecksum -> badIpv4Drops++
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    } else {
                                        val ivShifts = if (flags.pnLen != 0 && isProtected) IV_SHIFTS_PROTECTED else IV_SHIFTS_NONE
                                        var matchedAny = false
                                        for (shift in ivShifts) {
                                            val off = baseBodyOffset + shift
                                            val len = baseBodyLen - shift
                                            val maxAvail = mpduAvail - (hdrLen + padBytes + shift)
                                            val outcome = parseDecryptedOrEapolPayload(
                                                buffer = buffer,
                                                bodyOffset = off,
                                                bodyLen = len,
                                                mpduAvailRemaining = maxAvail,
                                                flags = flags,
                                                isToUs = isToUs,
                                                isBroadcast = isMulticastOrBroadcast,
                                                chipMac = chipMac,
                                                ourIpBytes = ourIpBytes,
                                                allowUnencryptedData = allowUnencryptedData && !isProtected,
                                                hwCsumFlagged = hwCsumFlagged,
                                                rxInfo = rxinfo,
                                                fceInfo = fceInfo,
                                                csumCollector = csumListener,
                                            )
                                            if (outcome != null) {
                                                matchedAny = true
                                                when (outcome) {
                                                    is PayloadParseOutcome.MatchedEvent -> {
                                                        events += outcome.event
                                                        outcome.tunCandidate?.let { tunIpv4Packets += it }
                                                    }
                                                    is PayloadParseOutcome.TunIpv4Only -> {
                                                        tunIpv4Packets += outcome.tunCandidate
                                                    }
                                                    PayloadParseOutcome.DropIpv6 -> ipv6Drops++
                                                    PayloadParseOutcome.DropOtherProto -> otherProtoDrops++
                                                    PayloadParseOutcome.DropBadIpv4 -> badIpv4Drops++
                                                    PayloadParseOutcome.DropBadChecksum -> badIpv4Drops++
                                                }
                                                break
                                            }
                                        }
                                        if (!matchedAny && !effectiveDecryptOk) {
                                            notDecryptedDrops++
                                        }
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

        return SessionRxUrbResult(
            framesInUrb = frames,
            malformedSegments = malformedSegments,
            crcErrors = crcErrors,
            icvErrors = icvErrors,
            micErrors = micErrors,
            badLengthDrops = badLengthDrops,
            groupEncryptedDecryptOk = groupDecryptOk,
            events = events,
            amsduDrops = amsduDrops,
            ipv6Drops = ipv6Drops,
            otherProtoDrops = otherProtoDrops,
            badIpv4Drops = badIpv4Drops,
            notDecryptedDrops = notDecryptedDrops,
            echoedMulticastDrops = echoedMulticastDrops,
            tunIpv4Packets = tunIpv4Packets,
            apBeaconCount = apBeacons,
            checksumErrors = checksumErrors,
            checksumHwFlagged = checksumHwFlagged,
            checksumHwFalsePositives = checksumHwFalsePositives,
            checksumSwCorruptDrops = checksumSwCorruptDrops,
            checksumSamples = checksumSamples,
            amsduDecoded = amsduDecoded,
            amsduSubframes = amsduSubframes,
            fragReassembled = fragReassembled,
            fragDrops = fragDrops,
            dupDrops = dupDrops,
            latestApRssiDbm = latestApRssiDbm,
        )
    }

    private fun resolveIvShiftForBody(
        buffer: ByteArray,
        baseBodyOffset: Int,
        baseBodyLen: Int,
        hasPnSlot: Boolean,
    ): Int {
        if (!hasPnSlot) return 0
        for (shift in IV_SHIFTS_PROTECTED) {
            val off = baseBodyOffset + shift
            if (off >= 0 && off + 6 <= buffer.size && baseBodyLen - shift >= 8) {
                if (buffer[off] == 0xAA.toByte() &&
                    buffer[off + 1] == 0xAA.toByte() &&
                    buffer[off + 2] == 0x03.toByte() &&
                    buffer[off + 3] == 0x00.toByte() &&
                    buffer[off + 4] == 0x00.toByte() &&
                    buffer[off + 5] == 0x00.toByte()
                ) {
                    return shift
                }
            }
        }
        return 8
    }

    private data class CsumEvalVerdict(
        val isCorrupt: Boolean,
        val sampleLine: String,
    )

    private fun interface CsumEvalCollector {
        fun onEvaluated(verdict: CsumEvalVerdict)
    }

    private fun parseAmsduBody(
        buffer: ByteArray,
        bodyOffset: Int,
        bodyLen: Int,
        flags: Mt7601uWpa2CompleteFrames.RxFrameFlags,
        isToUs: Boolean,
        isBroadcast: Boolean,
        chipMac: ByteArray,
        ourIpBytes: ByteArray?,
        allowUnencryptedData: Boolean,
        hwCsumFlagged: Boolean = false,
        rxInfo: Int = 0,
        fceInfo: Int = 0,
        csumCollector: CsumEvalCollector? = null,
        onOutcome: (PayloadParseOutcome) -> Unit,
    ): Int {
        if (bodyOffset < 0 || bodyLen < 22 || bodyOffset + bodyLen > buffer.size) return 0
        val usableEnd = bodyOffset + bodyLen
        var pos = bodyOffset
        var subframes = 0
        while (pos + 14 < usableEnd) {
            val subLen = decodeBe16(buffer, pos + 12)
            if (subLen !in 8..2304) break
            val snapOff = pos + 14
            if (snapOff + subLen > usableEnd) break
            val hasSnap = buffer[snapOff] == 0xAA.toByte() &&
                buffer[snapOff + 1] == 0xAA.toByte() &&
                buffer[snapOff + 2] == 0x03.toByte() &&
                buffer[snapOff + 3] == 0x00.toByte() &&
                buffer[snapOff + 4] == 0x00.toByte() &&
                buffer[snapOff + 5] == 0x00.toByte()
            if (!hasSnap) break
            val outcome = parseDecryptedOrEapolPayload(
                buffer = buffer,
                bodyOffset = snapOff,
                bodyLen = subLen,
                mpduAvailRemaining = subLen,
                flags = flags,
                isToUs = isToUs,
                isBroadcast = isBroadcast,
                chipMac = chipMac,
                ourIpBytes = ourIpBytes,
                allowUnencryptedData = allowUnencryptedData,
                hwCsumFlagged = hwCsumFlagged,
                rxInfo = rxInfo,
                fceInfo = fceInfo,
                csumCollector = csumCollector,
            )
            if (outcome != null) {
                onOutcome(outcome)
                subframes++
            }
            val nextRel = ((14 + subLen) + 3) and 3.inv()
            if (nextRel <= 0) break
            pos += nextRel
        }
        return subframes
    }

    private sealed interface PayloadParseOutcome {
        data class MatchedEvent(
            val event: SessionRxEvent,
            val tunCandidate: TunIpv4Candidate? = null,
        ) : PayloadParseOutcome
        data class TunIpv4Only(val tunCandidate: TunIpv4Candidate) : PayloadParseOutcome
        data object DropIpv6 : PayloadParseOutcome
        data object DropOtherProto : PayloadParseOutcome
        data object DropBadIpv4 : PayloadParseOutcome
        data object DropBadChecksum : PayloadParseOutcome
    }

    private fun parseDecryptedOrEapolPayload(
        buffer: ByteArray,
        bodyOffset: Int,
        bodyLen: Int,
        mpduAvailRemaining: Int,
        flags: Mt7601uWpa2CompleteFrames.RxFrameFlags,
        isToUs: Boolean,
        isBroadcast: Boolean,
        chipMac: ByteArray,
        ourIpBytes: ByteArray?,
        allowUnencryptedData: Boolean = false,
        hwCsumFlagged: Boolean = false,
        rxInfo: Int = 0,
        fceInfo: Int = 0,
        csumCollector: CsumEvalCollector? = null,
    ): PayloadParseOutcome? {
        val usableLen = minOf(bodyLen, mpduAvailRemaining)
        if (usableLen < 8 || bodyOffset < 0 || bodyOffset + usableLen > buffer.size) return null

        if (isToUs && bytesEqual(buffer, bodyOffset, Mt7601uWpa2Frames.LLC_SNAP_EAPOL)) {
            val eapol = parseEapolKeyAt(buffer, bodyOffset, usableLen)
            if (eapol != null) {
                if (Mt7601uWpa2CompleteFrames.isGroupKeyMessage1(eapol)) {
                    return PayloadParseOutcome.MatchedEvent(SessionRxEvent.GroupM1(eapol))
                }
                eapol.zeroSensitive()
            }
            return PayloadParseOutcome.DropOtherProto
        }

        if (!flags.decrypt && !allowUnencryptedData) return null

        if (bytesEqual(buffer, bodyOffset, Mt7601uWpa2CompleteFrames.LLC_SNAP_ARP)) {
            val arpEv = parseSessionArpAt(buffer, bodyOffset, usableLen, isBroadcast, flags, chipMac, ourIpBytes)
            return if (arpEv != null) PayloadParseOutcome.MatchedEvent(arpEv) else PayloadParseOutcome.DropOtherProto
        }

        if (bytesEqual(buffer, bodyOffset, Mt7601uDhcpFrames.LLC_SNAP_IPV4)) {
            return parseSessionIpv4At(
                buffer = buffer,
                bodyOffset = bodyOffset,
                usableLen = usableLen,
                isToUs = isToUs,
                isBroadcast = isBroadcast,
                flags = flags,
                hwCsumFlagged = hwCsumFlagged,
                rxInfo = rxInfo,
                fceInfo = fceInfo,
                csumCollector = csumCollector,
            )
        }

        if (bytesEqual(buffer, bodyOffset, LLC_SNAP_IPV6)) {
            return PayloadParseOutcome.DropIpv6
        }

        // Only count valid SNAP header frames (AA-AA-03-00-00-00) as other protocols so unaligned ivShift=8 doesn't false-count
        if (buffer[bodyOffset] == 0xAA.toByte() &&
            buffer[bodyOffset + 1] == 0xAA.toByte() &&
            buffer[bodyOffset + 2] == 0x03.toByte() &&
            buffer[bodyOffset + 3] == 0x00.toByte() &&
            buffer[bodyOffset + 4] == 0x00.toByte() &&
            buffer[bodyOffset + 5] == 0x00.toByte()
        ) {
            return PayloadParseOutcome.DropOtherProto
        }

        return null
    }

    private fun parseEapolKeyAt(buffer: ByteArray, bodyOffset: Int, usableLen: Int): Mt7601uWpa2Frames.ParsedEapolKey? {
        val eapolOff = bodyOffset + Mt7601uWpa2Frames.LLC_SNAP_EAPOL.size
        val eapolAvail = usableLen - Mt7601uWpa2Frames.LLC_SNAP_EAPOL.size
        if (eapolAvail < 4 + Mt7601uWpa2Frames.EAPOL_KEY_BODY_FIXED_LEN) return null
        val version = buffer[eapolOff].toInt() and 0xFF
        val type = buffer[eapolOff + 1].toInt() and 0xFF
        val bodyLen = decodeBe16(buffer, eapolOff + 2)
        if (type != Mt7601uWpa2Frames.EAPOL_TYPE_KEY || bodyLen < Mt7601uWpa2Frames.EAPOL_KEY_BODY_FIXED_LEN) return null
        val total = 4 + bodyLen
        if (total > eapolAvail || eapolOff + total > buffer.size) return null
        val raw = buffer.copyOfRange(eapolOff, eapolOff + total)
        val descType = raw[4].toInt() and 0xFF
        val keyInfo = decodeBe16(raw, 5)
        val keyLen = decodeBe16(raw, 7)
        val replay = raw.copyOfRange(
            Mt7601uWpa2Frames.EAPOL_KEY_REPLAY_OFFSET,
            Mt7601uWpa2Frames.EAPOL_KEY_REPLAY_OFFSET + Mt7601uWpa2Frames.EAPOL_KEY_REPLAY_LEN,
        )
        val nonce = raw.copyOfRange(
            Mt7601uWpa2Frames.EAPOL_KEY_NONCE_OFFSET,
            Mt7601uWpa2Frames.EAPOL_KEY_NONCE_OFFSET + Mt7601uWpa2Frames.EAPOL_KEY_NONCE_LEN,
        )
        val mic = raw.copyOfRange(
            Mt7601uWpa2Frames.EAPOL_KEY_MIC_OFFSET,
            Mt7601uWpa2Frames.EAPOL_KEY_MIC_OFFSET + Mt7601uWpa2Frames.EAPOL_KEY_MIC_LEN,
        )
        val kdLen = decodeBe16(raw, Mt7601uWpa2Frames.EAPOL_KEY_DATA_LEN_OFFSET)
        if (Mt7601uWpa2Frames.EAPOL_KEY_BODY_FIXED_LEN + kdLen > bodyLen) {
            nonce.fill(0); mic.fill(0); raw.fill(0)
            return null
        }
        return Mt7601uWpa2Frames.ParsedEapolKey(version, type, bodyLen, descType, keyInfo, keyLen, replay, nonce, mic, kdLen, raw)
    }

    private fun parseSessionArpAt(
        buffer: ByteArray,
        bodyOffset: Int,
        usableLen: Int,
        isBroadcast: Boolean,
        flags: Mt7601uWpa2CompleteFrames.RxFrameFlags,
        chipMac: ByteArray,
        ourIpBytes: ByteArray?,
    ): SessionRxEvent? {
        if (usableLen < Mt7601uWpa2CompleteFrames.LLC_SNAP_ARP.size + Mt7601uWpa2CompleteFrames.ARP_PAYLOAD_LEN) return null
        val arpOff = bodyOffset + Mt7601uWpa2CompleteFrames.LLC_SNAP_ARP.size
        val htype = decodeBe16(buffer, arpOff + 0)
        val ptype = decodeBe16(buffer, arpOff + 2)
        val hlen = buffer[arpOff + 4].toInt() and 0xFF
        val plen = buffer[arpOff + 5].toInt() and 0xFF
        val oper = decodeBe16(buffer, arpOff + 6)
        if (htype != Mt7601uWpa2CompleteFrames.ARP_HTYPE_ETHERNET ||
            ptype != Mt7601uWpa2CompleteFrames.ARP_PTYPE_IPV4 ||
            hlen != 6 ||
            plen != 4
        ) {
            return null
        }

        if (oper == Mt7601uWpa2CompleteFrames.ARP_OPER_REQUEST && ourIpBytes != null && ourIpBytes.size == 4) {
            if (!bytesEqual(buffer, arpOff + 24, ourIpBytes)) return null
            if (bytesEqual(buffer, arpOff + 8, chipMac)) return null // ignore our own reflected request
            val senderMac = buffer.copyOfRange(arpOff + 8, arpOff + 14)
            val senderIp = buffer.copyOfRange(arpOff + 14, arpOff + 18)
            return SessionRxEvent.ArpRequestForUs(IncomingArpRequest(senderMac, senderIp))
        }

        if (oper == Mt7601uWpa2CompleteFrames.ARP_OPER_REPLY) {
            val routerMac = buffer.copyOfRange(arpOff + 8, arpOff + 14)
            if (routerMac.all { it == 0.toByte() } || routerMac.all { it == 0xFF.toByte() }) return null
            return SessionRxEvent.ArpReply(
                Mt7601uDhcpPingFrames.RouterArpReplyMatch(
                    isBroadcast = isBroadcast,
                    routerMac = routerMac,
                    routerMacString = Mt7601uDhcpPingFrames.formatMac(routerMac),
                    senderIp = Mt7601uWpa2CompleteFrames.formatIpv4(buffer, arpOff + 14),
                    targetIp = Mt7601uWpa2CompleteFrames.formatIpv4(buffer, arpOff + 24),
                    flags = flags,
                ),
            )
        }
        return null
    }

    private fun parseSessionIpv4At(
        buffer: ByteArray,
        bodyOffset: Int,
        usableLen: Int,
        isToUs: Boolean,
        isBroadcast: Boolean,
        flags: Mt7601uWpa2CompleteFrames.RxFrameFlags,
        hwCsumFlagged: Boolean = false,
        rxInfo: Int = 0,
        fceInfo: Int = 0,
        csumCollector: CsumEvalCollector? = null,
    ): PayloadParseOutcome {
        val ipOff = bodyOffset + Mt7601uDhcpFrames.LLC_SNAP_IPV4.size
        val ipAvail = usableLen - Mt7601uDhcpFrames.LLC_SNAP_IPV4.size
        if (ipAvail < Mt7601uDhcpFrames.IPV4_HDR_LEN) return PayloadParseOutcome.DropBadIpv4

        val verIhl = buffer[ipOff].toInt() and 0xFF
        val version = verIhl ushr 4
        if (version == 6) return PayloadParseOutcome.DropIpv6
        val ihlBytes = (verIhl and 0x0F) * 4
        if (version != 4 || ihlBytes < Mt7601uDhcpFrames.IPV4_HDR_LEN || ihlBytes > ipAvail) {
            return PayloadParseOutcome.DropBadIpv4
        }
        val ipTotalLen = decodeBe16(buffer, ipOff + 2)
        if (ipTotalLen < ihlBytes || ipTotalLen > ipAvail || ipOff + ipTotalLen > buffer.size) {
            return PayloadParseOutcome.DropBadIpv4
        }
        val ipEnd = ipOff + ipTotalLen
        val flagsFrag = decodeBe16(buffer, ipOff + 6)
        val fragOffset = flagsFrag and 0x1FFF
        val proto = buffer[ipOff + 9].toInt() and 0xFF

        if (hwCsumFlagged) {
            val verify = verifyIpv4PacketChecksums(
                buffer = buffer,
                ipOff = ipOff,
                ipTotalLen = ipTotalLen,
                ihlBytes = ihlBytes,
                flagsFrag = flagsFrag,
                proto = proto,
            )
            val isCorrupt = !verify.ipOk || (verify.l4Checked && !verify.l4Ok)
            val sample = formatRedactedCsumSample(
                buffer = buffer,
                ipOff = ipOff,
                ipTotalLen = ipTotalLen,
                ihlBytes = ihlBytes,
                proto = proto,
                rxInfo = rxInfo,
                fceInfo = fceInfo,
                verify = verify,
                isCorrupt = isCorrupt,
            )
            csumCollector?.onEvaluated(CsumEvalVerdict(isCorrupt = isCorrupt, sampleLine = sample))
            if (isCorrupt) {
                return PayloadParseOutcome.DropBadChecksum
            }
        }

        var matchedEvent: SessionRxEvent? = null

        if (fragOffset == 0 && proto == Mt7601uDhcpPingFrames.IP_PROTO_ICMP && isToUs) {
            val icmpOff = ipOff + ihlBytes
            if (icmpOff + Mt7601uDhcpPingFrames.ICMP_HDR_LEN <= ipEnd) {
                val icmpType = buffer[icmpOff].toInt() and 0xFF
                val icmpCode = buffer[icmpOff + 1].toInt() and 0xFF
                if (icmpType == Mt7601uDhcpPingFrames.ICMP_TYPE_ECHO_REPLY && icmpCode == 0) {
                    val payloadLen = (ipEnd - icmpOff - Mt7601uDhcpPingFrames.ICMP_HDR_LEN).coerceAtLeast(0)
                    matchedEvent = SessionRxEvent.IcmpEchoReply(
                        IncomingIcmpEchoReply(
                            srcIp = Mt7601uWpa2CompleteFrames.formatIpv4(buffer, ipOff + 12),
                            dstIp = Mt7601uWpa2CompleteFrames.formatIpv4(buffer, ipOff + 16),
                            id = decodeBe16(buffer, icmpOff + 4),
                            seq = decodeBe16(buffer, icmpOff + 6),
                            payloadLen = payloadLen,
                            ttl = buffer[ipOff + 8].toInt() and 0xFF,
                        ),
                    )
                }
            }
        } else if (fragOffset == 0 && proto == Mt7601uDhcpFrames.IP_PROTO_UDP) {
            val udpOff = ipOff + ihlBytes
            if (udpOff + Mt7601uDhcpFrames.UDP_HDR_LEN <= ipEnd) {
                val srcPort = decodeBe16(buffer, udpOff + 0)
                val dstPort = decodeBe16(buffer, udpOff + 2)
                val udpLen = decodeBe16(buffer, udpOff + 4)
                val payloadOff = udpOff + Mt7601uDhcpFrames.UDP_HDR_LEN
                val payloadEnd = minOf(ipEnd, udpOff + udpLen)
                if (payloadEnd > payloadOff) {
                    if (dstPort == Mt7601uDhcpFrames.DHCP_CLIENT_PORT) {
                        // DHCP client replies remain handled exclusively by Step 17a
                        val dhcpEv = parseSessionDhcpAt(buffer, payloadOff, payloadEnd - payloadOff, isBroadcast, flags)
                        return if (dhcpEv != null) {
                            PayloadParseOutcome.MatchedEvent(dhcpEv, tunCandidate = null)
                        } else {
                            PayloadParseOutcome.DropOtherProto
                        }
                    }
                    if (isToUs && srcPort == DNS_PORT) {
                        matchedEvent = parseDnsResponseAt(buffer, payloadOff, payloadEnd - payloadOff, dstPort)
                    }
                }
            }
        }

        val tunCandidate = TunIpv4Candidate(
            rawPacket = buffer.copyOfRange(ipOff, ipEnd),
            matchedEvent = matchedEvent,
        )
        return if (matchedEvent != null) {
            PayloadParseOutcome.MatchedEvent(matchedEvent, tunCandidate = tunCandidate)
        } else {
            PayloadParseOutcome.TunIpv4Only(tunCandidate)
        }
    }

    private fun parseSessionDhcpAt(
        buffer: ByteArray,
        bootpOff: Int,
        bootpAvail: Int,
        isBroadcast: Boolean,
        flags: Mt7601uWpa2CompleteFrames.RxFrameFlags,
    ): SessionRxEvent? {
        if (bootpAvail < Mt7601uDhcpFrames.BOOTP_FIXED_LEN + Mt7601uDhcpFrames.BOOTP_MAGIC_COOKIE_LEN) return null
        if ((buffer[bootpOff].toInt() and 0xFF) != Mt7601uDhcpFrames.BOOTP_OP_REPLY) return null
        if (!bytesEqual(buffer, bootpOff + Mt7601uDhcpFrames.BOOTP_FIXED_LEN, Mt7601uDhcpFrames.DHCP_MAGIC_COOKIE)) {
            return null
        }

        val rxXid = decodeBe32Int(buffer, bootpOff + 4)
        val yiaddr = if (isZeroIpv4At(buffer, bootpOff + 16)) null else Mt7601uWpa2CompleteFrames.formatIpv4(buffer, bootpOff + 16)

        var msgType: Int? = null
        var serverId: String? = null
        var subnetMask: String? = null
        val routers = mutableListOf<String>()
        val dnsList = mutableListOf<String>()
        var leaseTimeSec: Long? = null
        var t1RenewalSec: Long? = null
        var nakMessage: String? = null
        var overloadFlags = 0

        fun scanOpts(startPos: Int, endPos: Int) {
            var pos = startPos
            while (pos < endPos) {
                val code = buffer[pos].toInt() and 0xFF
                if (code == Mt7601uDhcpFrames.DHCP_OPT_PAD) { pos++; continue }
                if (code == Mt7601uDhcpFrames.DHCP_OPT_END) break
                if (pos + 1 >= endPos) break
                val optLen = buffer[pos + 1].toInt() and 0xFF
                val dataPos = pos + 2
                if (dataPos + optLen > endPos) break
                when (code) {
                    Mt7601uDhcpFrames.DHCP_OPT_MSG_TYPE -> if (optLen >= 1) msgType = buffer[dataPos].toInt() and 0xFF
                    Mt7601uDhcpFrames.DHCP_OPT_SERVER_ID -> if (optLen >= 4 && !isZeroIpv4At(buffer, dataPos)) serverId = Mt7601uWpa2CompleteFrames.formatIpv4(buffer, dataPos)
                    Mt7601uDhcpFrames.DHCP_OPT_SUBNET_MASK -> if (optLen >= 4 && !isZeroIpv4At(buffer, dataPos)) subnetMask = Mt7601uWpa2CompleteFrames.formatIpv4(buffer, dataPos)
                    Mt7601uDhcpFrames.DHCP_OPT_ROUTER -> {
                        var off = 0
                        while (off + 4 <= optLen) {
                            if (!isZeroIpv4At(buffer, dataPos + off)) routers += Mt7601uWpa2CompleteFrames.formatIpv4(buffer, dataPos + off)
                            off += 4
                        }
                    }
                    Mt7601uDhcpFrames.DHCP_OPT_DNS -> {
                        var off = 0
                        while (off + 4 <= optLen) {
                            if (!isZeroIpv4At(buffer, dataPos + off)) dnsList += Mt7601uWpa2CompleteFrames.formatIpv4(buffer, dataPos + off)
                            off += 4
                        }
                    }
                    Mt7601uDhcpFrames.DHCP_OPT_LEASE_TIME -> if (optLen >= 4) leaseTimeSec = decodeBe32Unsigned(buffer, dataPos)
                    DHCP_OPT_RENEWAL_T1 -> if (optLen >= 4) t1RenewalSec = decodeBe32Unsigned(buffer, dataPos)
                    Mt7601uDhcpPingFrames.DHCP_OPT_MESSAGE -> if (optLen > 0) {
                        nakMessage = String(buffer, dataPos, optLen, Charsets.UTF_8).filter { it in ' '..'~' }.trim().ifEmpty { null }
                    }
                    Mt7601uDhcpFrames.DHCP_OPT_OVERLOAD -> if (optLen >= 1) overloadFlags = buffer[dataPos].toInt() and 0xFF
                }
                pos = dataPos + optLen
            }
        }

        val optStart = bootpOff + Mt7601uDhcpFrames.BOOTP_FIXED_LEN + Mt7601uDhcpFrames.BOOTP_MAGIC_COOKIE_LEN
        val optEnd = bootpOff + bootpAvail
        scanOpts(optStart, optEnd)
        if ((overloadFlags and 0x01) != 0) scanOpts(bootpOff + 108, bootpOff + 236)
        if ((overloadFlags and 0x02) != 0) scanOpts(bootpOff + 44, bootpOff + 108)

        return when (msgType) {
            Mt7601uDhcpFrames.DHCP_MSG_OFFER -> if (yiaddr != null) {
                SessionRxEvent.DhcpOffer(
                    Mt7601uDhcpFrames.DhcpOfferMatch(
                        isBroadcast = isBroadcast,
                        xid = rxXid,
                        offeredIp = yiaddr,
                        serverId = serverId,
                        subnetMask = subnetMask,
                        routers = if (routers.isEmpty()) null else routers.joinToString(", "),
                        dnsServers = if (dnsList.isEmpty()) null else dnsList.joinToString(", "),
                        leaseTimeSec = leaseTimeSec,
                        flags = flags,
                    ),
                )
            } else {
                null
            }
            Mt7601uDhcpPingFrames.DHCP_MSG_ACK, Mt7601uDhcpPingFrames.DHCP_MSG_NAK -> {
                SessionRxEvent.DhcpReply(
                    SessionDhcpReply(
                        msgType = msgType!!,
                        xid = rxXid,
                        leasedIp = yiaddr,
                        serverId = serverId,
                        subnetMask = subnetMask,
                        routers = routers,
                        dnsServers = dnsList,
                        leaseTimeSec = leaseTimeSec,
                        t1RenewalSec = t1RenewalSec,
                        nakMessage = nakMessage,
                    ),
                )
            }
            else -> null
        }
    }

    private fun parseDnsResponseAt(
        buffer: ByteArray,
        dnsOff: Int,
        dnsLen: Int,
        dstPort: Int,
    ): SessionRxEvent.DnsResponse? {
        if (dnsLen < DNS_HDR_LEN || dnsOff + dnsLen > buffer.size) return null
        val txId = decodeBe16(buffer, dnsOff + 0)
        val dnsFlags = decodeBe16(buffer, dnsOff + 2)
        if ((dnsFlags and 0x8000) == 0) return null // QR=1 required for response
        val rcode = dnsFlags and 0x0F
        val qdCount = decodeBe16(buffer, dnsOff + 4)
        val anCount = decodeBe16(buffer, dnsOff + 6)

        var pos = dnsOff + DNS_HDR_LEN
        val dnsEnd = dnsOff + dnsLen

        fun skipDnsName(startPos: Int): Int? {
            var p = startPos
            var steps = 0
            while (p < dnsEnd && steps < 64) {
                val len = buffer[p].toInt() and 0xFF
                if (len == 0) return p + 1
                if ((len and 0xC0) == 0xC0) {
                    return if (p + 2 <= dnsEnd) p + 2 else null
                }
                p += 1 + len
                steps++
            }
            return null
        }

        for (q in 0 until qdCount.coerceAtMost(8)) {
            pos = skipDnsName(pos) ?: return SessionRxEvent.DnsResponse(DnsReplyMatch(txId, dstPort, rcode, emptyList()))
            if (pos + 4 > dnsEnd) return SessionRxEvent.DnsResponse(DnsReplyMatch(txId, dstPort, rcode, emptyList()))
            pos += 4
        }

        val answers = mutableListOf<String>()
        for (a in 0 until anCount.coerceAtMost(16)) {
            pos = skipDnsName(pos) ?: break
            if (pos + 10 > dnsEnd) break
            val rType = decodeBe16(buffer, pos + 0)
            val rClass = decodeBe16(buffer, pos + 2)
            val rdLen = decodeBe16(buffer, pos + 8)
            pos += 10
            if (pos + rdLen > dnsEnd) break
            if (rType == DNS_TYPE_A && rClass == DNS_CLASS_IN && rdLen == 4) {
                answers += Mt7601uWpa2CompleteFrames.formatIpv4(buffer, pos)
            }
            pos += rdLen
        }

        return SessionRxEvent.DnsResponse(
            DnsReplyMatch(
                txId = txId,
                dstPort = dstPort,
                rcode = rcode,
                answersIpv4 = answers,
            ),
        )
    }

    private fun isAllZeroSlice(buf: ByteArray, start: Int, endExclusive: Int): Boolean {
        for (i in start until endExclusive) {
            if (buf[i] != 0.toByte()) return false
        }
        return true
    }

    private fun isZeroIpv4At(buf: ByteArray, offset: Int): Boolean =
        offset + 4 <= buf.size &&
            buf[offset] == 0.toByte() &&
            buf[offset + 1] == 0.toByte() &&
            buf[offset + 2] == 0.toByte() &&
            buf[offset + 3] == 0.toByte()

    private fun bytesEqual(buffer: ByteArray, offset: Int, target: ByteArray): Boolean {
        if (offset < 0 || offset + target.size > buffer.size) return false
        for (i in target.indices) {
            if (buffer[offset + i] != target[i]) return false
        }
        return true
    }

    private fun decodeBe16(buf: ByteArray, offset: Int): Int =
        ((buf[offset].toInt() and 0xFF) shl 8) or (buf[offset + 1].toInt() and 0xFF)

    private fun decodeBe32Int(buf: ByteArray, offset: Int): Int =
        ((buf[offset].toInt() and 0xFF) shl 24) or
            ((buf[offset + 1].toInt() and 0xFF) shl 16) or
            ((buf[offset + 2].toInt() and 0xFF) shl 8) or
            (buf[offset + 3].toInt() and 0xFF)

    private fun decodeBe32Unsigned(buf: ByteArray, offset: Int): Long =
        decodeBe32Int(buf, offset).toLong() and 0xFFFFFFFFL

    private fun writeBe16(dest: ByteArray, offset: Int, value: Int) {
        dest[offset] = ((value ushr 8) and 0xFF).toByte()
        dest[offset + 1] = (value and 0xFF).toByte()
    }

    private fun writeBe32(dest: ByteArray, offset: Int, value: Int) {
        dest[offset] = ((value ushr 24) and 0xFF).toByte()
        dest[offset + 1] = ((value ushr 16) and 0xFF).toByte()
        dest[offset + 2] = ((value ushr 8) and 0xFF).toByte()
        dest[offset + 3] = (value and 0xFF).toByte()
    }

    private fun writeLe16(dest: ByteArray, offset: Int, value: Int) {
        dest[offset] = (value and 0xFF).toByte()
        dest[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    }

    data class ChecksumVerifyResult(
        val ipOk: Boolean,
        val pktIpCsum: Int,
        val calcIpCsum: Int,
        val l4Checked: Boolean,
        val l4Ok: Boolean,
        val pktL4Csum: Int,
        val calcL4Csum: Int,
        val note: String,
    )

    fun verifyIpv4PacketChecksums(
        buffer: ByteArray,
        ipOff: Int,
        ipTotalLen: Int,
        ihlBytes: Int,
        flagsFrag: Int,
        proto: Int,
    ): ChecksumVerifyResult {
        val pktIpCsum = decodeBe16(buffer, ipOff + 10)
        var ipSum = 0
        var i = ipOff
        val ipHdrEnd = ipOff + ihlBytes
        while (i + 1 < ipHdrEnd) {
            if (i != ipOff + 10) {
                ipSum += decodeBe16(buffer, i)
            }
            i += 2
        }
        while ((ipSum ushr 16) != 0) ipSum = (ipSum and 0xFFFF) + (ipSum ushr 16)
        val calcIpCsum = ipSum.inv() and 0xFFFF
        val ipOk = pktIpCsum == calcIpCsum

        val fragOffset = flagsFrag and 0x1FFF
        val moreFrags = (flagsFrag and 0x2000) != 0
        if (fragOffset != 0 || moreFrags) {
            return ChecksumVerifyResult(
                ipOk = ipOk,
                pktIpCsum = pktIpCsum,
                calcIpCsum = calcIpCsum,
                l4Checked = false,
                l4Ok = true,
                pktL4Csum = 0,
                calcL4Csum = 0,
                note = "frag",
            )
        }

        val l4Off = ipOff + ihlBytes
        val l4Len = ipTotalLen - ihlBytes

        return when (proto) {
            Mt7601uDhcpFrames.IP_PROTO_UDP -> {
                if (l4Len < 8) {
                    ChecksumVerifyResult(ipOk, pktIpCsum, calcIpCsum, true, false, 0, 0, "udp-short")
                } else {
                    val udpLen = decodeBe16(buffer, l4Off + 4)
                    val pktL4 = decodeBe16(buffer, l4Off + 6)
                    if (udpLen < 8 || udpLen > l4Len) {
                        ChecksumVerifyResult(ipOk, pktIpCsum, calcIpCsum, true, false, pktL4, 0, "udp-len")
                    } else if (pktL4 == 0) {
                        ChecksumVerifyResult(ipOk, pktIpCsum, calcIpCsum, false, true, 0, 0, "udp-csum0")
                    } else {
                        val calc = computeIpv4PseudoHeaderChecksum(
                            buffer = buffer,
                            ipOff = ipOff,
                            proto = proto,
                            l4Off = l4Off,
                            l4Len = udpLen,
                            csumFieldRelOffset = 6,
                        ).let { if (it == 0) 0xFFFF else it }
                        ChecksumVerifyResult(ipOk, pktIpCsum, calcIpCsum, true, pktL4 == calc, pktL4, calc, "udp")
                    }
                }
            }
            6 /* TCP */ -> {
                if (l4Len < 20) {
                    ChecksumVerifyResult(ipOk, pktIpCsum, calcIpCsum, true, false, 0, 0, "tcp-short")
                } else {
                    val tcpDataOff = ((buffer[l4Off + 12].toInt() ushr 4) and 0x0F) * 4
                    val pktL4 = decodeBe16(buffer, l4Off + 16)
                    if (tcpDataOff < 20 || tcpDataOff > l4Len) {
                        ChecksumVerifyResult(ipOk, pktIpCsum, calcIpCsum, true, false, pktL4, 0, "tcp-doff")
                    } else {
                        val calc = computeIpv4PseudoHeaderChecksum(
                            buffer = buffer,
                            ipOff = ipOff,
                            proto = proto,
                            l4Off = l4Off,
                            l4Len = l4Len,
                            csumFieldRelOffset = 16,
                        )
                        ChecksumVerifyResult(ipOk, pktIpCsum, calcIpCsum, true, pktL4 == calc, pktL4, calc, "tcp")
                    }
                }
            }
            Mt7601uDhcpPingFrames.IP_PROTO_ICMP -> {
                if (l4Len < 8) {
                    ChecksumVerifyResult(ipOk, pktIpCsum, calcIpCsum, true, false, 0, 0, "icmp-short")
                } else {
                    val pktL4 = decodeBe16(buffer, l4Off + 2)
                    var sum = 0
                    var p = l4Off
                    val end = l4Off + l4Len
                    while (p + 1 < end) {
                        if (p != l4Off + 2) {
                            sum += decodeBe16(buffer, p)
                        }
                        p += 2
                    }
                    if (p < end) {
                        sum += (buffer[p].toInt() and 0xFF) shl 8
                    }
                    while ((sum ushr 16) != 0) sum = (sum and 0xFFFF) + (sum ushr 16)
                    val calc = sum.inv() and 0xFFFF
                    ChecksumVerifyResult(ipOk, pktIpCsum, calcIpCsum, true, pktL4 == calc, pktL4, calc, "icmp")
                }
            }
            else -> ChecksumVerifyResult(ipOk, pktIpCsum, calcIpCsum, false, true, 0, 0, "proto-$proto")
        }
    }

    private fun computeIpv4PseudoHeaderChecksum(
        buffer: ByteArray,
        ipOff: Int,
        proto: Int,
        l4Off: Int,
        l4Len: Int,
        csumFieldRelOffset: Int,
    ): Int {
        var sum = 0
        sum += decodeBe16(buffer, ipOff + 12)
        sum += decodeBe16(buffer, ipOff + 14)
        sum += decodeBe16(buffer, ipOff + 16)
        sum += decodeBe16(buffer, ipOff + 18)
        sum += proto and 0xFF
        sum += l4Len and 0xFFFF
        var p = l4Off
        val end = l4Off + l4Len
        val skipOff = l4Off + csumFieldRelOffset
        while (p + 1 < end) {
            if (p != skipOff) {
                sum += decodeBe16(buffer, p)
            }
            p += 2
        }
        if (p < end) {
            sum += (buffer[p].toInt() and 0xFF) shl 8
        }
        while ((sum ushr 16) != 0) sum = (sum and 0xFFFF) + (sum ushr 16)
        return sum.inv() and 0xFFFF
    }

    private fun formatRedactedCsumSample(
        buffer: ByteArray,
        ipOff: Int,
        ipTotalLen: Int,
        ihlBytes: Int,
        proto: Int,
        rxInfo: Int,
        fceInfo: Int,
        verify: ChecksumVerifyResult,
        isCorrupt: Boolean,
    ): String {
        val tag = if (isCorrupt) "[SW_CORRUPT]" else "[HW_FALSE_POS]"
        val protoLabel = when (proto) {
            6 -> "TCP"
            Mt7601uDhcpFrames.IP_PROTO_UDP -> "UDP"
            Mt7601uDhcpPingFrames.IP_PROTO_ICMP -> "ICMP"
            else -> "P$proto"
        }
        // Mask bytes 12..19 (src/dst IPv4 addresses) to protect user privacy
        val ipHdrHex = StringBuilder()
        val hdrCount = minOf(ihlBytes, 24)
        for (idx in 0 until hdrCount) {
            if (idx in 12..19) {
                if (idx == 12) ipHdrHex.append("******** ")
                if (idx == 16) ipHdrHex.append("******** ")
            } else {
                ipHdrHex.append("%02x".format(buffer[ipOff + idx].toInt() and 0xFF))
                if (idx % 2 == 1) ipHdrHex.append(' ')
            }
        }
        val l4Off = ipOff + ihlBytes
        val l4Avail = (ipTotalLen - ihlBytes).coerceAtLeast(0)
        val l4Cap = minOf(l4Avail, 20)
        val l4Hex = StringBuilder()
        for (idx in 0 until l4Cap) {
            l4Hex.append("%02x".format(buffer[l4Off + idx].toInt() and 0xFF))
            if (idx % 2 == 1) l4Hex.append(' ')
        }
        val l4Summary = if (verify.l4Checked) {
            "l4=0x%04x/0x%04x".format(verify.pktL4Csum, verify.calcL4Csum)
        } else {
            "l4=skip(${verify.note})"
        }
        return "$tag $protoLabel len=$ipTotalLen ip=0x%04x/0x%04x $l4Summary rx=0x%08x fce=0x%08x | ipHdr=[${ipHdrHex.toString().trim()}] l4Hdr=[${l4Hex.toString().trim()}]"
            .format(verify.pktIpCsum, verify.calcIpCsum, rxInfo, fceInfo)
    }

    /**
     * Builds an IEEE 802.11 Block Ack ADDBA Request Management Action MPDU (33 bytes).
     */
    fun buildAddbaRequestMpdu(
        apBssid: ByteArray,
        chipMac: ByteArray,
        dialogToken: Int = 1,
        tid: Int = 0,
        bufSize: Int = 16,
        amsduSupported: Boolean = true,
        startSeqNum: Int = 0,
    ): ByteArray {
        require(apBssid.size == 6 && chipMac.size == 6) { "MAC must be 6 bytes" }
        val mpdu = ByteArray(24 + 9)
        writeLe16(mpdu, 0, 0x00D0) // Mgmt Action
        writeLe16(mpdu, 2, 0x0000)
        apBssid.copyInto(mpdu, 4)
        chipMac.copyInto(mpdu, 10)
        apBssid.copyInto(mpdu, 16)
        writeLe16(mpdu, 22, 0x0000)
        mpdu[24] = WLAN_CATEGORY_BACK.toByte()
        mpdu[25] = WLAN_ACTION_ADDBA_REQ.toByte()
        mpdu[26] = (dialogToken and 0xFF).toByte()
        val paramSet = (if (amsduSupported) 1 else 0) or
            (1 shl 1) or // Immediate BA policy
            ((tid and 0x0F) shl 2) or
            ((bufSize.coerceIn(1, 64) and 0x3FF) shl 6)
        writeLe16(mpdu, 27, paramSet)
        writeLe16(mpdu, 29, 0x0000) // timeout = 0
        writeLe16(mpdu, 31, (startSeqNum and 0x0FFF) shl 4)
        return mpdu
    }

    /**
     * Builds an IEEE 802.11 Block Ack ADDBA Response Management Action MPDU (33 bytes).
     */
    fun buildAddbaResponseMpdu(
        apBssid: ByteArray,
        chipMac: ByteArray,
        dialogToken: Int,
        statusCode: Int,
        tid: Int,
        bufSize: Int,
        amsduSupported: Boolean = true,
    ): ByteArray {
        require(apBssid.size == 6 && chipMac.size == 6) { "MAC must be 6 bytes" }
        val mpdu = ByteArray(24 + 9)
        writeLe16(mpdu, 0, 0x00D0) // Mgmt Action
        writeLe16(mpdu, 2, 0x0000)
        apBssid.copyInto(mpdu, 4)
        chipMac.copyInto(mpdu, 10)
        apBssid.copyInto(mpdu, 16)
        writeLe16(mpdu, 22, 0x0000)
        mpdu[24] = WLAN_CATEGORY_BACK.toByte()
        mpdu[25] = WLAN_ACTION_ADDBA_RESP.toByte()
        mpdu[26] = (dialogToken and 0xFF).toByte()
        writeLe16(mpdu, 27, statusCode and 0xFFFF)
        val paramSet = (if (amsduSupported) 1 else 0) or
            (1 shl 1) or // Immediate BA policy
            ((tid and 0x0F) shl 2) or
            ((bufSize.coerceIn(0, 64) and 0x3FF) shl 6)
        writeLe16(mpdu, 29, paramSet)
        writeLe16(mpdu, 31, 0x0000) // timeout = 0
        return mpdu
    }

    /**
     * Builds an IEEE 802.11 Block Ack DELBA Management Action MPDU (30 bytes).
     */
    fun buildDelbaMpdu(
        apBssid: ByteArray,
        chipMac: ByteArray,
        isInitiator: Boolean = true,
        tid: Int = 0,
        reasonCode: Int = 37,
    ): ByteArray {
        require(apBssid.size == 6 && chipMac.size == 6) { "MAC must be 6 bytes" }
        val mpdu = ByteArray(24 + 6)
        writeLe16(mpdu, 0, 0x00D0) // Mgmt Action
        writeLe16(mpdu, 2, 0x0000)
        apBssid.copyInto(mpdu, 4)
        chipMac.copyInto(mpdu, 10)
        apBssid.copyInto(mpdu, 16)
        writeLe16(mpdu, 22, 0x0000)
        mpdu[24] = WLAN_CATEGORY_BACK.toByte()
        mpdu[25] = WLAN_ACTION_DELBA.toByte()
        val delbaParam = ((if (isInitiator) 1 else 0) shl 11) or ((tid and 0x0F) shl 12)
        writeLe16(mpdu, 26, delbaParam)
        writeLe16(mpdu, 28, reasonCode and 0xFFFF)
        return mpdu
    }

    fun parseBlockAckActionBody(buffer: ByteArray, bodyOffset: Int, bodyLen: Int): SessionRxEvent? {
        if (bodyLen < 6 || bodyOffset < 0 || bodyOffset + bodyLen > buffer.size) return null
        val category = buffer[bodyOffset].toInt() and 0xFF
        if (category != WLAN_CATEGORY_BACK) return null
        val action = buffer[bodyOffset + 1].toInt() and 0xFF
        return when (action) {
            WLAN_ACTION_ADDBA_REQ -> {
                if (bodyLen < 9) return null
                val dialogToken = buffer[bodyOffset + 2].toInt() and 0xFF
                val capab = Mt7601uProtocol.decodeLe16(buffer, bodyOffset + 3)
                val timeout = Mt7601uProtocol.decodeLe16(buffer, bodyOffset + 5)
                val ssnRaw = Mt7601uProtocol.decodeLe16(buffer, bodyOffset + 7)
                SessionRxEvent.AddbaRequest(
                    AddbaRequestInfo(
                        dialogToken = dialogToken,
                        tid = (capab ushr 2) and 0x0F,
                        amsduSupported = (capab and 0x01) != 0,
                        immediatePolicy = (capab and 0x02) != 0,
                        bufSize = (capab ushr 6) and 0x03FF,
                        timeout = timeout,
                        startSeqNum = (ssnRaw ushr 4) and 0x0FFF,
                    ),
                )
            }
            WLAN_ACTION_ADDBA_RESP -> {
                if (bodyLen < 9) return null
                val dialogToken = buffer[bodyOffset + 2].toInt() and 0xFF
                val statusCode = Mt7601uProtocol.decodeLe16(buffer, bodyOffset + 3)
                val capab = Mt7601uProtocol.decodeLe16(buffer, bodyOffset + 5)
                val timeout = Mt7601uProtocol.decodeLe16(buffer, bodyOffset + 7)
                SessionRxEvent.AddbaResponse(
                    AddbaResponseInfo(
                        dialogToken = dialogToken,
                        statusCode = statusCode,
                        tid = (capab ushr 2) and 0x0F,
                        amsduSupported = (capab and 0x01) != 0,
                        immediatePolicy = (capab and 0x02) != 0,
                        bufSize = (capab ushr 6) and 0x03FF,
                        timeout = timeout,
                    ),
                )
            }
            WLAN_ACTION_DELBA -> {
                if (bodyLen < 6) return null
                val params = Mt7601uProtocol.decodeLe16(buffer, bodyOffset + 2)
                val reason = Mt7601uProtocol.decodeLe16(buffer, bodyOffset + 4)
                SessionRxEvent.Delba(
                    DelbaInfo(
                        isInitiator = (params and (1 shl 11)) != 0,
                        tid = (params ushr 12) and 0x0F,
                        reasonCode = reason,
                    ),
                )
            }
            else -> null
        }
    }
}
