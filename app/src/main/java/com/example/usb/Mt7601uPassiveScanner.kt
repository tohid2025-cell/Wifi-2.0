package com.example.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Step 12: MT7601U Passive Scan (Listen Only, NO Transmit).
 *
 * Strictly follows mainline Linux drivers/net/wireless/mediatek/mt7601u/:
 *   - regs.h, mt7601u.h, mcu.h, mcu.c, init.c, main.c, phy.c, dma.h, dma.c, mac.h, mac.c.
 *   - Sequence: usb_dma config -> chip on -> RX filter -> wait DMA idle -> set channel ->
 *     MT_MAC_SYS_CTRL = 0x00000008 (ENABLE_RX ONLY) -> read EP 0x84 with timeout -> finally stop & restore.
 *   - Dwell channels 1, 6, 11 (~300 ms each, total step < 5 s).
 *   - NEVER writes to TX bulk endpoints (0x04-0x07) and NEVER sets MT_MAC_SYS_CTRL_ENABLE_TX (BIT(2)).
 *   - DELIBERATE DEVIATION (approved for Step 12 RX-only): MT_TX_ALC_CFG_0 (0x13B0) and MT_TX_PWR_CFG_0 (0x1314)
 *     writes inside __mt7601u_phy_set_channel are omitted because Step 12 is strictly receive-only.
 */
object Mt7601uPassiveScanner {

    // Endpoints (usb.h, mcu.c, dma.c)
    const val MT_EP_IN_PKT_RX = 0x84
    const val MT_EP_OUT_INBAND_CMD = Mt7601uMcuTester.MT_EP_OUT_INBAND_CMD_ADDR // 0x08
    const val MT_EP_IN_CMD_RESP = Mt7601uMcuTester.MT_EP_IN_CMD_RESP_ADDR       // 0x85

    // mt7601u.h: #define MT_RX_ORDER 3 -> PAGE_SIZE << MT_RX_ORDER = 4096 * 8 = 32768
    const val MT_RX_ORDER = 3
    const val MT_RX_URB_SIZE = 4096 shl MT_RX_ORDER // 32768
    const val MT_USB_AGGR_SIZE_LIMIT = 28            // * 1024B
    const val MT_USB_AGGR_TIMEOUT = 0x80             // * 33ns

    // regs.h
    const val MT_CMB_CTRL = 0x0020
    const val MT_CMB_CTRL_XTAL_RDY = 1 shl 22
    const val MT_CMB_CTRL_PLL_LD = 1 shl 23

    const val MT_WLAN_FUN_CTRL = 0x0080
    const val MT_WLAN_FUN_CTRL_WLAN_EN = 1 shl 0
    const val MT_WLAN_FUN_CTRL_WLAN_CLK_EN = 1 shl 1

    const val MT_WPDMA_GLO_CFG = 0x0208
    const val MT_WPDMA_GLO_CFG_TX_DMA_BUSY = 1 shl 1
    const val MT_WPDMA_GLO_CFG_RX_DMA_BUSY = 1 shl 3

    const val MT_USB_DMA_CFG = 0x0238
    const val MT_USB_DMA_CFG_RX_BULK_AGG_LMT_SHIFT = 8
    const val MT_USB_DMA_CFG_RX_BULK_AGG_EN = 1 shl 21
    const val MT_USB_DMA_CFG_RX_BULK_EN = 1 shl 22
    const val MT_USB_DMA_CFG_TX_BULK_EN = 1 shl 23
    const val MT_USB_DMA_CFG_UDMA_RX_WL_DROP = 1 shl 25
    const val MT_USB_DMA_CFG_RX_BUSY = 1 shl 30
    const val MT_USB_DMA_CFG_TX_BUSY = 1 shl 31

    const val MT_RXQ_STA = 0x0430
    const val MT_MAC_SYS_CTRL = 0x1004
    const val MT_MAC_SYS_CTRL_ENABLE_TX = 1 shl 2
    const val MT_MAC_SYS_CTRL_ENABLE_RX = 1 shl 3 // 0x00000008

    const val MT_BEACON_TIME_CFG = 0x1114
    const val MT_BEACON_TIME_CFG_TIMER_EN = 1 shl 16
    const val MT_BEACON_TIME_CFG_SYNC_MODE = 0x3 shl 17
    const val MT_BEACON_TIME_CFG_TBTT_EN = 1 shl 19
    const val MT_BEACON_TIME_CFG_BEACON_TX = 1 shl 20
    const val MT_BEACON_TIME_CFG_STOP_MASK =
        MT_BEACON_TIME_CFG_TIMER_EN or
            MT_BEACON_TIME_CFG_SYNC_MODE or
            MT_BEACON_TIME_CFG_TBTT_EN or
            MT_BEACON_TIME_CFG_BEACON_TX // 0x001F0000

    const val MT_MAC_STATUS = 0x1200 // Note: 0x101C is MT_BBP_CSR_CFG, NOT MT_MAC_STATUS!
    const val MT_MAC_STATUS_TX = 1 shl 0
    const val MT_MAC_STATUS_RX = 1 shl 1

    const val MT_RX_FILTR_CFG = 0x1400
    const val MT_RX_FILTR_CFG_CRC_ERR = 1 shl 0
    const val MT_RX_FILTR_CFG_PHY_ERR = 1 shl 1
    const val MT_RX_FILTR_CFG_PROMISC = 1 shl 2
    const val MT_RX_FILTR_CFG_OTHER_BSS = 1 shl 3
    const val MT_RX_FILTR_CFG_VER_ERR = 1 shl 4
    const val MT_RX_FILTR_CFG_DUP = 1 shl 7
    const val MT_RX_FILTR_CFG_CFACK = 1 shl 8
    const val MT_RX_FILTR_CFG_CFEND = 1 shl 9
    const val MT_RX_FILTR_CFG_ACK = 1 shl 10
    const val MT_RX_FILTR_CFG_CTS = 1 shl 11
    const val MT_RX_FILTR_CFG_RTS = 1 shl 12
    const val MT_RX_FILTR_CFG_PSPOLL = 1 shl 13
    const val MT_RX_FILTR_CFG_BA = 1 shl 14
    const val MT_RX_FILTR_CFG_CTRL_RSV = 1 shl 16

    // init.c:238-244 base rxfilter (0x00017F97), minus MT_RX_FILTR_CFG_PROMISC when FIF_OTHER_BSS is active (main.c:116)
    const val RX_FILTER_PASSIVE_SCAN =
        MT_RX_FILTR_CFG_CRC_ERR or
            MT_RX_FILTR_CFG_PHY_ERR or
            MT_RX_FILTR_CFG_VER_ERR or
            MT_RX_FILTR_CFG_DUP or
            MT_RX_FILTR_CFG_CFACK or
            MT_RX_FILTR_CFG_CFEND or
            MT_RX_FILTR_CFG_ACK or
            MT_RX_FILTR_CFG_CTS or
            MT_RX_FILTR_CFG_RTS or
            MT_RX_FILTR_CFG_PSPOLL or
            MT_RX_FILTR_CFG_BA or
            MT_RX_FILTR_CFG_CTRL_RSV // 0x00017F93 (clears OTHER_BSS & PROMISC to receive beacons from all BSSs)

    // mcu.h: memory map & commands
    const val MT_MCU_MEMMAP_BBP = 0x40000000
    const val MT_MCU_MEMMAP_RF = 0x80000000.toInt()
    const val CMD_RANDOM_WRITE = 12
    const val CMD_CALIBRATION_OP = 31
    const val MCU_CAL_BW = 6

    // dma.h / dma.c / mac.h: RX framing constants
    const val MT_DMA_HDR_LEN = 4
    const val MT_RX_INFO_LEN = 4
    const val MT_FCE_INFO_LEN = 4
    const val MT_DMA_HDRS = MT_DMA_HDR_LEN + MT_RX_INFO_LEN // 8
    const val MT_RXWI_SIZE = 28                             // sizeof(struct mt7601u_rxwi)
    const val MT_RX_MIN_SEG_LEN = MT_DMA_HDR_LEN + MT_RX_INFO_LEN + MT_RXWI_SIZE + MT_FCE_INFO_LEN // 40

    const val MT_RXD_INFO_TYPE_SHIFT = 30
    const val MT_RXD_INFO_TYPE_MASK = 0x03
    const val DMA_PACKET = 0

    const val MT_RXINFO_CRCERR = 1 shl 8
    const val MT_RXINFO_L2PAD = 1 shl 14
    const val MT_RXWI_CTL_MPDU_LEN_SHIFT = 16
    const val MT_RXWI_CTL_MPDU_LEN_MASK = 0xFFF // GENMASK(27, 16)
    const val MT_RXWI_RATE_BW = 1 shl 7
    const val MT_RXWI_GAIN_RSSI_VAL_MASK = 0x3F // GENMASK(5, 0)
    const val MT_RXWI_GAIN_RSSI_LNA_ID_SHIFT = 6
    const val MT_RXWI_GAIN_RSSI_LNA_ID_MASK = 0x03 // GENMASK(7, 6)
    const val MT_RXWI_ANT_AUX_LNA = 1 shl 7

    // Scan budget: channels 1..13 (>= 250 ms dwell each)
    val SCAN_CHANNELS = (1..13).toList()
    const val CHANNEL_DWELL_MS = 260L
    const val EP84_READ_TIMEOUT_MS = 80
    const val MAX_STEP12_BUDGET_MS = 22_000L
    const val MCU_DRAIN_TIMEOUT_MS = 10
    const val MAX_EP_DRAIN_READS = 16

    // Linux mcu.c: while (!seq) seq = ++dev->mcu.msg_seq & 0xf (wraps 1..15, never 0)
    private val mcuSeqCounter = AtomicInteger(0)

    fun nextMcuSeq(prev: Int): Int {
        val next = (prev + 1) and 0x0F
        return if (next == 0) 1 else next
    }

    private fun acquireNextMcuSeq(): Int {
        while (true) {
            val prev = mcuSeqCounter.get()
            val next = nextMcuSeq(prev)
            if (mcuSeqCounter.compareAndSet(prev, next)) {
                return next
            }
        }
    }

    // phy.c:346-361 exact frequency plan table for channels 1..14 (RF regs 17, 18, 19, 20)
    val FREQ_PLAN: List<IntArray> = listOf(
        intArrayOf(0x99, 0x99, 0x09, 0x50), // Ch 1
        intArrayOf(0x46, 0x44, 0x0A, 0x50), // Ch 2
        intArrayOf(0xEC, 0xEE, 0x0A, 0x50), // Ch 3
        intArrayOf(0x99, 0x99, 0x0B, 0x50), // Ch 4
        intArrayOf(0x46, 0x44, 0x08, 0x51), // Ch 5
        intArrayOf(0xEC, 0xEE, 0x08, 0x51), // Ch 6
        intArrayOf(0x99, 0x99, 0x09, 0x51), // Ch 7
        intArrayOf(0x46, 0x44, 0x0A, 0x51), // Ch 8
        intArrayOf(0xEC, 0xEE, 0x0A, 0x51), // Ch 9
        intArrayOf(0x99, 0x99, 0x0B, 0x51), // Ch 10
        intArrayOf(0x46, 0x44, 0x08, 0x52), // Ch 11
        intArrayOf(0xEC, 0xEE, 0x08, 0x52), // Ch 12
        intArrayOf(0x99, 0x99, 0x09, 0x52), // Ch 13
        intArrayOf(0x33, 0x33, 0x0B, 0x52), // Ch 14
    )

    // phy.c:236-245 LNA gain lookup table [aux_lna][bw][lna_id]
    private val LNA_GAIN_TABLE = arrayOf(
        arrayOf(
            intArrayOf(-2, 15, 33), // main LNA, bw20
            intArrayOf(0, 16, 34),  // main LNA, bw40
        ),
        arrayOf(
            intArrayOf(-2, 15, 33), // aux LNA, bw20
            intArrayOf(-2, 16, 34), // aux LNA, bw40
        ),
    )

    const val REPLUG_AND_RELOAD_MESSAGE =
        "Unplug and replug the dongle, then run Steps 1..11 again."

    fun buildUsbDmaConfigValue(
        inMaxPacket: Int,
        rxAggregationEnabled: Boolean = true,
    ): Int {
        var cfg = (MT_USB_AGGR_TIMEOUT and 0xFF) or
            ((MT_USB_AGGR_SIZE_LIMIT and 0xFF) shl MT_USB_DMA_CFG_RX_BULK_AGG_LMT_SHIFT) or
            MT_USB_DMA_CFG_RX_BULK_EN or
            MT_USB_DMA_CFG_TX_BULK_EN
        if (inMaxPacket == 512 && rxAggregationEnabled) {
            cfg = cfg or MT_USB_DMA_CFG_RX_BULK_AGG_EN
        }
        return cfg
    }

    /**
     * Exact payload for CMD_RANDOM_WRITE (12) on MT_MCU_MEMMAP_RF (0x80000000):
     *   [{__le32 (MT_MCU_MEMMAP_RF + reg), __le32 value}, ...]
     */
    fun buildRandomWriteRfPayload(entries: List<Pair<Int, Int>>): ByteArray {
        val payload = ByteArray(entries.size * 8)
        entries.forEachIndexed { idx, (reg, value) ->
            Mt7601uProtocol.writeLe32(payload, idx * 8, MT_MCU_MEMMAP_RF + reg)
            Mt7601uProtocol.writeLe32(payload, idx * 8 + 4, value)
        }
        return payload
    }

    fun buildFreqPlanRfPairs(channel: Int): List<Pair<Int, Int>> {
        require(channel in 1..14) { "Unsupported channel $channel (expected 1..14)" }
        val fp = FREQ_PLAN[channel - 1]
        return listOf(
            17 to fp[0],
            18 to fp[1],
            19 to fp[2],
            20 to fp[3],
        )
    }

    fun buildChannelBbpGainPairs(lnaGain: Int): List<Pair<Int, Int>> {
        val v = (0x37 - lnaGain) and 0xFF
        return listOf(62 to v, 63 to v, 64 to v)
    }

    fun computeAgcDefault(lnaGain: Int): Int =
        ((lnaGain - 8) * 2 + 0x34) and 0xFF

    /**
     * Exact port of Linux phy.c mt7601u_phy_get_rssi().
     */
    fun calculateRssi(
        rate: Int,
        antByte: Int,
        gainByte: Int,
        lnaGain: Int,
        rssiOffset0: Int,
    ): Int {
        val bw = if ((rate and MT_RXWI_RATE_BW) != 0) 1 else 0
        val auxLna = if ((antByte and MT_RXWI_ANT_AUX_LNA) != 0) 1 else 0
        var lnaId = (gainByte ushr MT_RXWI_GAIN_RSSI_LNA_ID_SHIFT) and MT_RXWI_GAIN_RSSI_LNA_ID_MASK
        if (lnaId > 0) {
            lnaId--
        }
        val gainVal = gainByte and MT_RXWI_GAIN_RSSI_VAL_MASK
        var rssi = 8
        rssi -= LNA_GAIN_TABLE[auxLna][bw][lnaId]
        rssi -= gainVal
        rssi -= lnaGain
        rssi -= rssiOffset0
        return rssi
    }

    fun formatHex64(bytes: ByteArray, offset: Int = 0, len: Int = bytes.size - offset): String {
        val count = minOf(64, len.coerceAtLeast(0), (bytes.size - offset).coerceAtLeast(0))
        if (count == 0) return ""
        return (0 until count).joinToString(" ") { idx ->
            "%02X".format(bytes[offset + idx].toInt() and 0xFF)
        }
    }

    data class ParsedSegmentOutcome(
        val framesInUrb: Int,
        val beacons: List<Mt7601uPassiveScanNetwork>,
        val firstFrameSample64: String?,
    )

    /**
     * Parses a bulk-IN RX buffer from EP 0x84 matching Linux dma.c + mac.c:
     *   - Segments of size (8 + dma_len) where dma_len >= 40, multiple of 4, <= remaining - 8.
     *   - Layout inside segment:
     *       [0..3] DMA_HDR, [4..31] mt7601u_rxwi (28B), [32..segLen-5] MPDU, [segLen-4..segLen-1] FCE_INFO.
     *   - Handles MT_RXINFO_L2PAD (BIT(14)): 2 pad bytes after 802.11 header before body.
     *   - Extracts 802.11 Beacon frames (type=0, subtype=8): SSID, BSSID, DS channel, RSSI.
     */
    fun parseRxBuffer(
        buffer: ByteArray,
        length: Int,
        tunedChannel: Int,
        lnaGain: Int,
        rssiOffset0: Int,
    ): ParsedSegmentOutcome {
        val totalLen = length.coerceIn(0, buffer.size)
        if (totalLen == 0) return ParsedSegmentOutcome(0, emptyList(), null)

        var offset = 0
        var remaining = totalLen
        var frames = 0
        val beacons = mutableListOf<Mt7601uPassiveScanNetwork>()
        var firstHex64: String? = null

        while (remaining >= MT_RX_MIN_SEG_LEN) {
            val dmaLen = Mt7601uProtocol.decodeLe16(buffer, offset)
            if (dmaLen == 0 ||
                (dmaLen and 0x03) != 0 ||
                dmaLen < MT_RX_MIN_SEG_LEN ||
                dmaLen + MT_DMA_HDRS > remaining
            ) {
                break
            }

            val segLen = MT_DMA_HDRS + dmaLen
            val fceInfo = Mt7601uProtocol.decodeLe32(buffer, offset + segLen - MT_FCE_INFO_LEN)
            val pktType = (fceInfo ushr MT_RXD_INFO_TYPE_SHIFT) and MT_RXD_INFO_TYPE_MASK

            if (pktType == DMA_PACKET) {
                frames++
                if (firstHex64 == null) {
                    firstHex64 = formatHex64(buffer, offset, segLen)
                }

                val rxwiOffset = offset + MT_DMA_HDR_LEN
                val rxinfo = Mt7601uProtocol.decodeLe32(buffer, rxwiOffset + 0)
                val ctl = Mt7601uProtocol.decodeLe32(buffer, rxwiOffset + 4)
                val rate = Mt7601uProtocol.decodeLe16(buffer, rxwiOffset + 10)
                val ant = buffer[rxwiOffset + 17].toInt() and 0xFF
                val gain = buffer[rxwiOffset + 18].toInt() and 0xFF

                val trueLen = (ctl ushr MT_RXWI_CTL_MPDU_LEN_SHIFT) and MT_RXWI_CTL_MPDU_LEN_MASK
                val mpduOffset = rxwiOffset + MT_RXWI_SIZE
                val mpduAvail = segLen - MT_DMA_HDR_LEN - MT_RXWI_SIZE - MT_FCE_INFO_LEN

                if ((rxinfo and MT_RXINFO_CRCERR) == 0 && trueLen in 24..mpduAvail) {
                    val hasL2Pad = (rxinfo and MT_RXINFO_L2PAD) != 0
                    val rssi = calculateRssi(
                        rate = rate,
                        antByte = ant,
                        gainByte = gain,
                        lnaGain = lnaGain,
                        rssiOffset0 = rssiOffset0,
                    )
                    parseBeaconFrame(
                        buffer = buffer,
                        mpduOffset = mpduOffset,
                        mpduAvail = mpduAvail,
                        trueLen = trueLen,
                        hasL2Pad = hasL2Pad,
                        tunedChannel = tunedChannel,
                        rssiDbm = rssi,
                    )?.let { beacons += it }
                }
            }

            offset += segLen
            remaining -= segLen
        }

        if (frames == 0 && firstHex64 == null && totalLen > 0) {
            firstHex64 = formatHex64(buffer, 0, totalLen)
        }

        return ParsedSegmentOutcome(
            framesInUrb = frames,
            beacons = beacons,
            firstFrameSample64 = firstHex64,
        )
    }

    /**
     * Parses an IEEE 802.11 Beacon frame starting at [mpduOffset].
     * Returns null for non-Beacon or malformed frames.
     */
    fun parseBeaconFrame(
        buffer: ByteArray,
        mpduOffset: Int,
        mpduAvail: Int,
        trueLen: Int,
        hasL2Pad: Boolean,
        tunedChannel: Int,
        rssiDbm: Int,
    ): Mt7601uPassiveScanNetwork? {
        if (trueLen < 24 || mpduOffset + 24 > buffer.size) return null
        val fc = Mt7601uProtocol.decodeLe16(buffer, mpduOffset)
        val frameType = (fc ushr 2) and 0x03
        val frameSubtype = (fc ushr 4) and 0x0F
        if (frameType != 0 || frameSubtype != 8) { // Management (0), Beacon (8)
            return null
        }

        val hdrLen = 24 + if ((fc and 0x8000) != 0) 4 else 0
        val bodyOffset = mpduOffset + hdrLen + if (hasL2Pad) 2 else 0
        val bodyLen = trueLen - hdrLen
        val padBytes = if (hasL2Pad) 2 else 0
        if (bodyLen < 12 || hdrLen + padBytes + bodyLen > mpduAvail || bodyOffset + bodyLen > buffer.size) {
            return null
        }

        // Address 3 (bytes 16..21 of 802.11 MAC header) is BSSID for Beacon frames
        val bssid = (0 until 6).joinToString(":") { i ->
            "%02X".format(buffer[mpduOffset + 16 + i].toInt() and 0xFF)
        }

        // Fixed beacon header = 12 bytes (8B Timestamp, 2B Beacon Interval, 2B Capability)
        val capInfo = Mt7601uProtocol.decodeLe16(buffer, bodyOffset + 10)
        var hasSecurity = (capInfo and Mt7601uMgmtFrames.WLAN_CAPABILITY_PRIVACY) != 0
        var hasWps = false
        var iePos = bodyOffset + 12
        val ieEnd = bodyOffset + bodyLen
        var ssid: String? = null
        var dsChannel: Int? = null
        var htPrimaryChannel: Int? = null

        while (iePos + 2 <= ieEnd) {
            val tag = buffer[iePos].toInt() and 0xFF
            val ieLen = buffer[iePos + 1].toInt() and 0xFF
            iePos += 2
            if (iePos + ieLen > ieEnd) break

            when (tag) {
                0 -> { // SSID IE
                    if (ssid == null) {
                        ssid = if (ieLen == 0) {
                            "<hidden>"
                        } else {
                            val rawBytes = buffer.copyOfRange(iePos, iePos + ieLen)
                            if (rawBytes.all { it == 0.toByte() }) {
                                "<hidden>"
                            } else {
                                val decoded = rawBytes.toString(Charsets.UTF_8).trimEnd('\u0000')
                                decoded.ifEmpty { "<hidden>" }
                            }
                        }
                    }
                }
                3 -> { // DS Parameter Set (current channel)
                    if (ieLen == 1) {
                        val ch = buffer[iePos].toInt() and 0xFF
                        if (ch in 1..14) {
                            dsChannel = ch
                        }
                    }
                }
                48 -> { // RSN IE (WPA2)
                    hasSecurity = true
                }
                61 -> { // HT Operation IE (byte 0 = primary channel)
                    if (ieLen >= 1) {
                        val ch = buffer[iePos].toInt() and 0xFF
                        if (ch in 1..14) {
                            htPrimaryChannel = ch
                        }
                    }
                }
                221 -> { // Vendor Specific (WPA OUI 00:50:F2:01; WFA WPS OUI 00:50:F2:04)
                    if (ieLen >= 4 &&
                        (buffer[iePos].toInt() and 0xFF) == 0x00 &&
                        (buffer[iePos + 1].toInt() and 0xFF) == 0x50 &&
                        (buffer[iePos + 2].toInt() and 0xFF) == 0xF2
                    ) {
                        when (buffer[iePos + 3].toInt() and 0xFF) {
                            0x01 -> hasSecurity = true
                            0x04 -> hasWps = true
                        }
                    }
                }
            }
            iePos += ieLen
        }

        return Mt7601uPassiveScanNetwork(
            ssid = ssid ?: "<hidden>",
            bssid = bssid,
            channel = dsChannel ?: htPrimaryChannel ?: tunedChannel,
            rssiDbm = rssiDbm,
            beaconCount = 1,
            isSecured = hasSecurity,
            wpsEnabled = hasWps,
        )
    }

    fun deduplicateNetworks(observed: List<Mt7601uPassiveScanNetwork>): List<Mt7601uPassiveScanNetwork> {
        val byBssid = LinkedHashMap<String, Mt7601uPassiveScanNetwork>()
        for (item in observed) {
            val existing = byBssid[item.bssid]
            if (existing == null) {
                byBssid[item.bssid] = item
            } else {
                val bestRssi = maxOf(existing.rssiDbm, item.rssiDbm)
                val preferredSsid = when {
                    existing.ssid != "<hidden>" -> existing.ssid
                    item.ssid != "<hidden>" -> item.ssid
                    else -> "<hidden>"
                }
                val preferredChannel = if (item.rssiDbm >= existing.rssiDbm) item.channel else existing.channel
                byBssid[item.bssid] = Mt7601uPassiveScanNetwork(
                    ssid = preferredSsid,
                    bssid = existing.bssid,
                    channel = preferredChannel,
                    rssiDbm = bestRssi,
                    beaconCount = existing.beaconCount + item.beaconCount,
                    isSecured = existing.isSecured || item.isSecured,
                    wpsEnabled = existing.wpsEnabled || item.wpsEnabled,
                )
            }
        }
        return byBssid.values.sortedByDescending { it.rssiDbm }
    }

    private class Step12FailFastException(
        val stage: String,
        val detail: String,
        val errorCode: String = stage,
        val restoreFailed: Boolean = false,
    ) : Exception("$stage: $detail")

    sealed interface PassiveScanOutcome {
        data class Completed(val result: Mt7601uPassiveScanResult) : PassiveScanOutcome
        data class FirmwareNotRunning(val comReg0Value: Int?) : PassiveScanOutcome
        data class FailFastError(
            val stage: String,
            val detail: String,
            val restoreFailed: Boolean = false,
            val macSysCtrlFinal: Int? = null,
            val partialResult: Mt7601uPassiveScanResult? = null,
            val message: String = REPLUG_AND_RELOAD_MESSAGE,
        ) : PassiveScanOutcome
    }

    suspend fun runPassiveScan(
        manager: UsbManager,
        device: UsbDevice,
        eepromBytes: ByteArray?,
        log: (LogLevel, String, String?) -> Unit,
        fullLog: (LogLevel, String, String?) -> Unit = log,
        onMacRestoreCriticalError: ((String) -> Unit)? = null,
    ): PassiveScanOutcome = withContext(Dispatchers.IO) {
        val tStepStartNs = System.nanoTime()
        var connection: UsbDeviceConnection? = null
        var claimedInterface: UsbInterface? = null

        var initialRxFilter: Int? = null
        var agcSave: Int? = null
        var chipPoweredOn = false
        var bbpR0 = 0
        var macSysCtrlFinal = -1
        var macRestoreFailed = false
        var macDetachWarning: String? = null
        var currentStage = "init"

        var totalFrames = 0
        var totalBeacons = 0
        var firstFrameHex64: String? = null
        val allBeacons = mutableListOf<Mt7601uPassiveScanNetwork>()
        val channelStats = mutableListOf<Mt7601uChannelFrameCount>()

        val emitBoth: (LogLevel, String, String?) -> Unit = { level, title, detail ->
            log(level, title, detail)
            if (fullLog !== log) fullLog(level, title, detail)
        }

        fun elapsedSinceStartMs(): Long =
            ((System.nanoTime() - tStepStartNs) / 1_000_000L).coerceAtLeast(0L)

        fun emitStep12Summary(
            passed: Boolean,
            keyLine2: String,
            keyLine3: String,
            statusLine4: String,
            errorCode: String,
        ) {
            val (sTitle, sDetail) = StepLogFormatter.formatFiveLineStepSummary(
                step = 12,
                passed = passed,
                keyLine2 = keyLine2,
                keyLine3 = keyLine3,
                statusLine4 = statusLine4,
                errorCode = errorCode,
            )
            emitBoth(if (passed) LogLevel.SUCCESS else LogLevel.ERROR, sTitle, sDetail)
        }

        try {
            if (device.interfaceCount == 0) {
                val err = "148F:7601 reports 0 USB interfaces"
                emitStep12Summary(
                    passed = false,
                    keyLine2 = "Channels=${SCAN_CHANNELS.joinToString(",")} | Frames=0 | Beacons=0",
                    keyLine3 = "Networks=0 | $err",
                    statusLine4 = "MAC_SYS_CTRL=N/A | RX_FILTR=N/A | BBP_R0=N/A",
                    errorCode = "NO_USB_INTERFACE",
                )
                return@withContext PassiveScanOutcome.FailFastError("USB_INTERFACE", err)
            }

            val intf0 = device.getInterface(0)
            val epRx = findPktRxInEndpoint(intf0)
            val epCmdOut = findInbandCmdOutEndpoint(intf0)
            val epCmdIn = findCmdRespInEndpoint(intf0)
            if (epRx == null || epCmdOut == null || epCmdIn == null) {
                val err = "Missing endpoints on interface 0 (RX=$epRx, CMD_OUT=$epCmdOut, CMD_IN=$epCmdIn)"
                emitStep12Summary(
                    passed = false,
                    keyLine2 = "Channels=${SCAN_CHANNELS.joinToString(",")} | Frames=0 | Beacons=0",
                    keyLine3 = "Networks=0 | $err",
                    statusLine4 = "MAC_SYS_CTRL=N/A | RX_FILTR=N/A | BBP_R0=N/A",
                    errorCode = "MISSING_ENDPOINTS",
                )
                return@withContext PassiveScanOutcome.FailFastError("ENDPOINTS", err)
            }

            emitBoth(
                LogLevel.STEP,
                "Step 12.1: Open 148F:7601 & verify FW / DMA / BBP R0 (RX-only passive scan, NO TX)",
                "EP_RX=0x%02X (%dB) | CMD_OUT=0x%02X | CMD_IN=0x%02X | Ch=${SCAN_CHANNELS.first()}..${SCAN_CHANNELS.last()} (~${CHANNEL_DWELL_MS}ms each)".format(
                    epRx.address,
                    epRx.maxPacketSize,
                    epCmdOut.address,
                    epCmdIn.address,
                ),
            )

            connection = manager.openDevice(device)
            if (connection == null) {
                emitStep12Summary(
                    passed = false,
                    keyLine2 = "Channels=${SCAN_CHANNELS.joinToString(",")} | Frames=0 | Beacons=0",
                    keyLine3 = "Networks=0 | openDevice() returned null",
                    statusLine4 = "MAC_SYS_CTRL=N/A | RX_FILTR=N/A | BBP_R0=N/A",
                    errorCode = "OPEN_DEVICE_NULL",
                )
                return@withContext PassiveScanOutcome.FailFastError("OPEN_DEVICE", "openDevice() returned null")
            }

            val claimed = connection.claimInterface(intf0, true)
            fullLog(LogLevel.INFO, "claimInterface(0, force=true) -> $claimed", null)
            if (!claimed) {
                emitStep12Summary(
                    passed = false,
                    keyLine2 = "Channels=${SCAN_CHANNELS.joinToString(",")} | Frames=0 | Beacons=0",
                    keyLine3 = "Networks=0 | claimInterface(0, force=true) returned false",
                    statusLine4 = "MAC_SYS_CTRL=N/A | RX_FILTR=N/A | BBP_R0=N/A",
                    errorCode = "CLAIM_INTERFACE_FALSE",
                )
                return@withContext PassiveScanOutcome.FailFastError("CLAIM_INTERFACE", "claimInterface(0, force=true) returned false")
            }
            claimedInterface = intf0

            // Verify COM_REG0 == 1 before touching radio/MAC
            val (comReg0, comReg0Raw) = readRegisterWithRaw(
                connection = connection,
                registerName = "MT_MCU_COM_REG0",
                offset = Mt7601uProtocol.MT_MCU_COM_REG0,
                fullLog = fullLog,
            )
            if (comReg0 != 1) {
                val regHex = Mt7601uProtocol.formatU32Hex(comReg0)
                emitBoth(LogLevel.WARN, "MT_MCU_COM_REG0 => $regHex (!= 1)", comReg0Raw)
                emitStep12Summary(
                    passed = false,
                    keyLine2 = "Channels=${SCAN_CHANNELS.joinToString(",")} | Frames=0 | Beacons=0",
                    keyLine3 = "Networks=0 | Firmware not running",
                    statusLine4 = "MAC_SYS_CTRL=N/A | RX_FILTR=N/A | BBP_R0=N/A",
                    errorCode = "COM_REG0=$regHex",
                )
                return@withContext PassiveScanOutcome.FirmwareNotRunning(comReg0)
            }

            bbpR0 = readBbpSerialFailFast(connection, 0, "Step 12 pre-check BBP R0", fullLog).first
            if (!Mt7601uBbpInitializer.isBbpVersionReady(bbpR0)) {
                val r0Hex = "0x%02X".format(bbpR0)
                throw Step12FailFastException("BBP_R0", "BBP R0=$r0Hex not ready (run Steps 7-8 first)", "BBP_R0_NOT_READY")
            }

            val urbReadLen = if (Build.VERSION.SDK_INT >= 28) MT_RX_URB_SIZE else 16384
            val rxBuffer = ByteArray(urbReadLen)

            val initD85 = drainEp85(connection, epCmdIn, fullLog)
            val initD84 = drainEp84(connection, epRx, rxBuffer, fullLog)
            if (initD85 > 0 || initD84 > 0) {
                emitBoth(LogLevel.INFO, "Step 12 pre-init drain: EP85=${initD85}B, EP84=${initD84}B", null)
            }

            // Parse EEPROM calibration fields (LNA gain + RSSI offset)
            val resolvedEeprom = if (eepromBytes != null && eepromBytes.size >= Mt7601uEepromReader.MT7601U_EEPROM_SIZE) {
                eepromBytes
            } else {
                readFull256EepromFromEfuse(connection, fullLog)
            }
            val eeParams = Mt7601uCalibrator.parseCalibrationEeprom(resolvedEeprom)

            // Save original registers that scan modifies so finally always restores them
            initialRxFilter = readRegisterWithRaw(connection, "MT_RX_FILTR_CFG (save)", MT_RX_FILTR_CFG, fullLog).first
            agcSave = readBbpSerialFailFast(connection, 66, "mt7601u_agc_save (BBP R66)", fullLog).first

            val stepConn = connection
            try {
                // Step 12.2: mt7601u_init_usb_dma() (init.c:99-116)
                currentStage = "usb_dma_config"
                val dmaCfgVal = buildUsbDmaConfigValue(epRx.maxPacketSize)
                writeReg32FailFast(stepConn, "MT_USB_DMA_CFG (config)", MT_USB_DMA_CFG, dmaCfgVal, fullLog)
                writeReg32FailFast(stepConn, "MT_USB_DMA_CFG (UDMA_RX_WL_DROP=1)", MT_USB_DMA_CFG, dmaCfgVal or MT_USB_DMA_CFG_UDMA_RX_WL_DROP, fullLog)
                writeReg32FailFast(stepConn, "MT_USB_DMA_CFG (UDMA_RX_WL_DROP=0)", MT_USB_DMA_CFG, dmaCfgVal and MT_USB_DMA_CFG_UDMA_RX_WL_DROP.inv(), fullLog)
                emitBoth(
                    LogLevel.TX,
                    "Step 12.2: usb_dma configured (MT_USB_DMA_CFG=${Mt7601uProtocol.formatU32Hex(dmaCfgVal)}, EP_RX_MAX=${epRx.maxPacketSize}B)",
                    null,
                )

                // Step 12.3: mt7601u_chip_onoff(true, false) (init.c:15-88) — NO CMD_POWER_SAVING_OP
                currentStage = "chip_on"
                chipOnOff(stepConn, enable = true, fullLog = fullLog)
                chipPoweredOn = true
                emitBoth(LogLevel.INFO, "Step 12.3: chip_onoff(true, false) OK (WLAN_EN|WLAN_CLK_EN & XTAL|PLL ready)", null)

                // Step 12.4: RX filter + wait DMA idle
                currentStage = "rx_filter_and_dma_idle"
                writeReg32FailFast(stepConn, "MT_RX_FILTR_CFG (passive scan)", MT_RX_FILTR_CFG, RX_FILTER_PASSIVE_SCAN, fullLog)
                waitWpdmaIdle(stepConn, "pre-rx", 200, fullLog)
                emitBoth(
                    LogLevel.TX,
                    "Step 12.4: MT_RX_FILTR_CFG=${Mt7601uProtocol.formatU32Hex(RX_FILTER_PASSIVE_SCAN)} & WPDMA idle OK",
                    null,
                )

                // Step 12.5: For each channel (1, 6, 11): pause MAC_SYS_CTRL=0 -> drain EP85 & EP84 -> set channel -> ENABLE_RX=8 -> dwell
                val stepDeadlineMs = System.currentTimeMillis() + MAX_STEP12_BUDGET_MS
                for ((idx, channel) in SCAN_CHANNELS.withIndex()) {
                    currentCoroutineContext().ensureActive()
                    if (idx > 0 && System.currentTimeMillis() >= stepDeadlineMs) {
                        emitBoth(LogLevel.WARN, "Step 12 time budget reached before channel $channel — stopping scan early", null)
                        break
                    }

                    // 1. Pause RX (MAC_SYS_CTRL = 0x00000000) and drain EP 0x85 & EP 0x84 before channel change
                    currentStage = "pre_switch_drain_ch_$channel"
                    writeReg32FailFast(
                        stepConn,
                        "MT_MAC_SYS_CTRL (pause before ch$channel)",
                        MT_MAC_SYS_CTRL,
                        0x00000000,
                        fullLog,
                    )
                    waitWpdmaIdle(stepConn, "pre-ch$channel", 20, fullLog)
                    val drained85 = drainEp85(stepConn, epCmdIn, fullLog)
                    val drained84 = drainEp84(stepConn, epRx, rxBuffer, fullLog)
                    if (drained85 > 0 || drained84 > 0) {
                        emitBoth(
                            LogLevel.INFO,
                            "Pre-ch$channel drain: EP85=${drained85}B, EP84=${drained84}B",
                            null,
                        )
                    }

                    // 2. Tune channel (RX-only)
                    currentStage = "set_channel_$channel"
                    val seqTrace = setChannelRxOnly(
                        connection = stepConn,
                        epOut = epCmdOut,
                        epIn = epCmdIn,
                        channel = channel,
                        lnaGain = eeParams.lnaGain,
                        emitBoth = emitBoth,
                        fullLog = fullLog,
                    )

                    // 3. Re-enable RX ONLY (MT_MAC_SYS_CTRL = 0x00000008; NEVER ENABLE_TX)
                    currentStage = "enable_rx_ch_$channel"
                    writeReg32FailFast(
                        stepConn,
                        "MT_MAC_SYS_CTRL (ENABLE_RX ch$channel)",
                        MT_MAC_SYS_CTRL,
                        MT_MAC_SYS_CTRL_ENABLE_RX,
                        fullLog,
                    )
                    waitWpdmaIdle(stepConn, "post-enable-rx-ch$channel", 50, fullLog)
                    emitBoth(
                        LogLevel.TX,
                        "ch$channel tuned (MAC_SYS_CTRL=0->set->8) | MCU seqs: $seqTrace",
                        null,
                    )

                    // 4. Dwell >=250ms reading EP 0x84 with timeout
                    currentStage = "rx_dwell_ch_$channel"
                    val chStartMs = System.currentTimeMillis()
                    val chDeadlineMs = minOf(chStartMs + CHANNEL_DWELL_MS, stepDeadlineMs)
                    var chFrames = 0
                    var chBeacons = 0
                    val chBssids = HashSet<String>()

                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val nowMs = System.currentTimeMillis()
                        val remainingMs = chDeadlineMs - nowMs
                        if (remainingMs <= 0L) break

                        val timeoutMs = minOf(EP84_READ_TIMEOUT_MS.toLong(), remainingMs).toInt().coerceAtLeast(10)
                        val ret = stepConn.bulkTransfer(epRx, rxBuffer, rxBuffer.size, timeoutMs)
                        if (ret > 0) {
                            val parsed = parseRxBuffer(
                                buffer = rxBuffer,
                                length = ret,
                                tunedChannel = channel,
                                lnaGain = eeParams.lnaGain,
                                rssiOffset0 = eeParams.rssiOffset0,
                            )
                            chFrames += parsed.framesInUrb
                            chBeacons += parsed.beacons.size
                            totalFrames += parsed.framesInUrb
                            totalBeacons += parsed.beacons.size
                            if (firstFrameHex64 == null && parsed.firstFrameSample64 != null) {
                                firstFrameHex64 = parsed.firstFrameSample64
                            }
                            if (parsed.beacons.isNotEmpty()) {
                                allBeacons.addAll(parsed.beacons)
                                parsed.beacons.forEach { chBssids += it.bssid }
                            }
                            fullLog(
                                LogLevel.RX,
                                "EP 0x%02X ch$channel: $ret B -> ${parsed.framesInUrb} seg(s), ${parsed.beacons.size} beacon(s)".format(epRx.address),
                                parsed.firstFrameSample64,
                            )
                        } else if (ret < 0 && System.currentTimeMillis() < chDeadlineMs - 10L) {
                            // Normal USB bulk timeout returns -1 when idle; small sleep prevents tight spin if controller returns early
                            delay(2L)
                        }
                    }

                    val actualDwell = (System.currentTimeMillis() - chStartMs).coerceAtLeast(0L)
                    channelStats += Mt7601uChannelFrameCount(
                        channel = channel,
                        frames = chFrames,
                        beacons = chBeacons,
                        dwellMs = actualDwell,
                    )
                    emitBoth(
                        LogLevel.INFO,
                        "Channel $channel (${actualDwell}ms): frames=$chFrames, beacons=$chBeacons, aps=${chBssids.size}",
                        null,
                    )
                }
            } finally {
                // MANDATORY CLEANUP BLOCK (runs on success, failure, timeout, exception, OR coroutine cancel)
                val cleanupErrors = mutableListOf<String>()

                runCatching {
                    // 1. mt7601u_mac_stop_hw (init.c:257-303)
                    val bcnCfg = readRegisterWithRaw(stepConn, "MT_BEACON_TIME_CFG (stop)", MT_BEACON_TIME_CFG, fullLog).first
                    writeReg32FailFast(
                        stepConn,
                        "MT_BEACON_TIME_CFG (clear tx/timer bits)",
                        MT_BEACON_TIME_CFG,
                        bcnCfg and MT_BEACON_TIME_CFG_STOP_MASK.inv(),
                        fullLog,
                    )
                }.onFailure { cleanupErrors += "bcn_cfg: ${it.message}" }

                runCatching {
                    pollRegClear(stepConn, "MT_USB_DMA_CFG TX_BUSY", MT_USB_DMA_CFG, MT_USB_DMA_CFG_TX_BUSY, 50, 2L, fullLog)
                    var qPoll = 0
                    while (qPoll < 40) {
                        val r438 = readRegisterSafe(stepConn, 0x0438) ?: break
                        val rA30 = (readRegisterSafe(stepConn, 0x0A30) ?: break) and 0xFF
                        val rA34 = (readRegisterSafe(stepConn, 0x0A34) ?: break) and 0x00FF00FF
                        if (r438 == 0 && rA30 == 0 && rA34 == 0) break
                        qPoll++
                        Thread.sleep(2L)
                    }
                    pollRegClear(stepConn, "MT_MAC_STATUS TX", MT_MAC_STATUS, MT_MAC_STATUS_TX, 50, 2L, fullLog)
                }.onFailure { cleanupErrors += "tx_stop_wait: ${it.message}" }

                runCatching {
                    // Write MT_MAC_SYS_CTRL = 0x00000000 (stop RX cleanly)
                    writeReg32FailFast(stepConn, "MT_MAC_SYS_CTRL (finally=0)", MT_MAC_SYS_CTRL, 0x00000000, fullLog)
                }.onFailure { cleanupErrors += "mac_sys_ctrl_0: ${it.message}" }

                runCatching {
                    var okCount = 0
                    for (i in 0 until 30) {
                        val rxq = readRegisterSafe(stepConn, MT_RXQ_STA) ?: break
                        val rA30 = readRegisterSafe(stepConn, 0x0A30) ?: break
                        val rA34 = readRegisterSafe(stepConn, 0x0A34) ?: break
                        if ((rxq and 0x00FF0000) == 0 && rA30 == 0 && rA34 == 0) {
                            okCount++
                            if (okCount > 5) break
                        } else {
                            okCount = 0
                            Thread.sleep(1L)
                        }
                    }
                    pollRegClear(stepConn, "MT_MAC_STATUS RX", MT_MAC_STATUS, MT_MAC_STATUS_RX, 50, 2L, fullLog)
                    pollRegClear(stepConn, "MT_USB_DMA_CFG RX_BUSY", MT_USB_DMA_CFG, MT_USB_DMA_CFG_RX_BUSY, 50, 2L, fullLog)
                }.onFailure { cleanupErrors += "rx_stop_wait: ${it.message}" }

                // Restore MT_RX_FILTR_CFG and agc_save (BBP R66)
                initialRxFilter?.let { origFilter ->
                    runCatching {
                        writeReg32FailFast(stepConn, "MT_RX_FILTR_CFG (restore)", MT_RX_FILTR_CFG, origFilter, fullLog)
                    }.onFailure { cleanupErrors += "rx_filter_restore: ${it.message}" }
                }

                agcSave?.let { origAgc ->
                    runCatching {
                        writeBbpSerialFailFast(stepConn, 66, origAgc, "mt7601u_agc_restore (BBP R66)", fullLog)
                    }.onFailure { cleanupErrors += "agc_restore: ${it.message}" }
                }

                // chip_onoff(false, false): clears WLAN_EN, keeps WLAN_CLK_EN
                if (chipPoweredOn) {
                    runCatching {
                        chipOnOff(stepConn, enable = false, fullLog = fullLog)
                    }.onFailure { cleanupErrors += "chip_off: ${it.message}" }
                }

                // Mandatory read-back verification of MT_MAC_SYS_CTRL == 0x00000000
                try {
                    var (readBack, raw) = readRegisterWithRaw(stepConn, "MT_MAC_SYS_CTRL (finally verify)", MT_MAC_SYS_CTRL, fullLog)
                    if (readBack != 0x00000000) {
                        writeReg32FailFast(stepConn, "MT_MAC_SYS_CTRL (retry restore=0)", MT_MAC_SYS_CTRL, 0x00000000, fullLog)
                        val recheck = readRegisterWithRaw(stepConn, "MT_MAC_SYS_CTRL (re-verify)", MT_MAC_SYS_CTRL, fullLog)
                        readBack = recheck.first
                        raw = recheck.second
                    }
                    macSysCtrlFinal = readBack
                    if (readBack != 0x00000000) {
                        val hex = Mt7601uProtocol.formatU32Hex(readBack)
                        val stillAttached = isDeviceStillAttached(manager, device)
                        if (isMacVerifyFailureDueToDetach(stillAttached, raw)) {
                            val warnMsg = "USB DETACHED during final MT_MAC_SYS_CTRL verify (read=$hex); scan preserved with warning."
                            macDetachWarning = warnMsg
                            emitBoth(LogLevel.WARN, warnMsg, raw)
                        } else {
                            macRestoreFailed = true
                            val msg = "CRITICAL: MT_MAC_SYS_CTRL restore failed after Step 12! Read=$hex (expected 0x00000000)"
                            emitBoth(LogLevel.ERROR, msg, raw)
                            onMacRestoreCriticalError?.invoke(msg)
                        }
                    } else {
                        fullLog(LogLevel.INFO, "Step 12 finally verified: MT_MAC_SYS_CTRL == 0x00000000", raw)
                    }
                } catch (e: Exception) {
                    val detail = e.message ?: e::class.java.simpleName
                    val stillAttached = isDeviceStillAttached(manager, device)
                    if (isMacVerifyFailureDueToDetach(stillAttached, detail)) {
                        val warnMsg = "USB DETACHED during final MT_MAC_SYS_CTRL verify ($detail); scan preserved with warning."
                        macDetachWarning = warnMsg
                        emitBoth(LogLevel.WARN, warnMsg, null)
                    } else {
                        macRestoreFailed = true
                        val msg = "CRITICAL: Failed to verify MT_MAC_SYS_CTRL=0x00000000 in Step 12 finally: $detail"
                        emitBoth(LogLevel.ERROR, msg, null)
                        onMacRestoreCriticalError?.invoke(msg)
                    }
                }

                // Drain any residual RX/MCU packets after stopping MAC cleanly so reruns without replug stay healthy
                runCatching {
                    drainEp84(stepConn, epRx, rxBuffer, fullLog)
                    drainEp85(stepConn, epCmdIn, fullLog)
                }

                if (cleanupErrors.isNotEmpty()) {
                    fullLog(LogLevel.WARN, "Step 12 cleanup non-fatal notes: ${cleanupErrors.joinToString("; ")}", null)
                }
            }

            fun logPartialFindingsOnFailure() {
                val partialNets = deduplicateNetworks(allBeacons)
                if (partialNets.isNotEmpty()) {
                    val netLines = partialNets.joinToString("\n") { "  • ${it.formattedLine()} (${it.beaconCount} bcn)" }
                    emitBoth(
                        LogLevel.INFO,
                        "Step 12 partial networks found before failure (${partialNets.size} unique from $totalBeacons beacon(s)):",
                        netLines,
                    )
                } else if (totalFrames > 0) {
                    emitBoth(
                        LogLevel.INFO,
                        "Step 12 partial frames before failure: $totalFrames frame(s), 0 beacons",
                        "First 64B:\n${firstFrameHex64 ?: "<empty>"}",
                    )
                }
            }

            fun buildPartialScanResult(stage: String, reason: String): Mt7601uPassiveScanResult {
                val partialNets = deduplicateNetworks(allBeacons)
                return Mt7601uPassiveScanResult(
                    channelsScanned = channelStats.map { it.channel },
                    channelStats = channelStats.toList(),
                    totalFrames = totalFrames,
                    totalBeacons = totalBeacons,
                    networks = partialNets,
                    firstFrameHex64 = firstFrameHex64,
                    elapsedMs = elapsedSinceStartMs(),
                    macSysCtrlFinal = macSysCtrlFinal,
                    rxFilterValue = RX_FILTER_PASSIVE_SCAN,
                    bbpVersionByte = bbpR0,
                    summaryHeadline = "Passive Scan FAIL ($stage): ${partialNets.size} network(s), $totalFrames frame(s) found before failure",
                    failed = true,
                    failureReason = reason,
                )
            }

            if (macRestoreFailed) {
                val macHex = if (macSysCtrlFinal == -1) "N/A" else Mt7601uProtocol.formatU32Hex(macSysCtrlFinal)
                val err = "MT_MAC_SYS_CTRL restore verification failed ($macHex != 0x00000000)"
                logPartialFindingsOnFailure()
                val partial = buildPartialScanResult("MAC_SYS_CTRL_RESTORE", err)
                emitStep12Summary(
                    passed = false,
                    keyLine2 = "Channels=${SCAN_CHANNELS.joinToString(",")} | Frames=$totalFrames | Beacons=$totalBeacons",
                    keyLine3 = "Networks=${partial.networks.size} | $err",
                    statusLine4 = "MAC_SYS_CTRL=$macHex | RX_FILTR=0x%08X | BBP_R0=0x%02X".format(RX_FILTER_PASSIVE_SCAN, bbpR0),
                    errorCode = "MAC_SYS_CTRL_RESTORE_FAILED",
                )
                return@withContext PassiveScanOutcome.FailFastError(
                    stage = "MAC_SYS_CTRL_RESTORE",
                    detail = err,
                    restoreFailed = true,
                    macSysCtrlFinal = if (macSysCtrlFinal == -1) null else macSysCtrlFinal,
                    partialResult = partial,
                )
            }

            val networks = deduplicateNetworks(allBeacons)
            val totalElapsedMs = elapsedSinceStartMs()
            val chSummary = channelStats.joinToString(",") { "ch${it.channel}:${it.frames}/${it.beacons}" }
            val macHex = Mt7601uProtocol.formatU32Hex(macSysCtrlFinal)

            if (networks.isNotEmpty()) {
                val netLines = networks.joinToString("\n") { "  • ${it.formattedLine()} (${it.beaconCount} bcn)" }
                emitBoth(
                    LogLevel.SUCCESS,
                    "Step 12 networks found (${networks.size} unique from $totalBeacons beacon(s)):",
                    netLines,
                )
            } else if (totalFrames > 0) {
                emitBoth(
                    LogLevel.WARN,
                    "Step 12: Received $totalFrames frame(s) on EP 0x84 with 0 parsed beacons",
                    "First 64B of frame #1:\n${firstFrameHex64 ?: "<empty>"}",
                )
            } else {
                emitBoth(
                    LogLevel.INFO,
                    "Step 12: 0 frames / 0 beacons received on EP 0x84 across ch ${SCAN_CHANNELS.first()}..${SCAN_CHANNELS.last()} (${totalElapsedMs}ms)",
                    null,
                )
            }

            val headline = if (macDetachWarning != null) {
                "Passive Scan OK (warning: USB detached on cleanup): ${networks.size} network(s), $totalFrames frame(s) (${totalElapsedMs}ms)"
            } else {
                "Passive Scan OK: ${networks.size} network(s), $totalFrames frame(s) (${totalElapsedMs}ms)"
            }
            emitStep12Summary(
                passed = true,
                keyLine2 = "Channels=${SCAN_CHANNELS.joinToString(",")} | Frames=$totalFrames | Beacons=$totalBeacons",
                keyLine3 = "Networks=${networks.size} | Elapsed=${totalElapsedMs}ms | $chSummary",
                statusLine4 = "MAC_SYS_CTRL=$macHex | RX_FILTR=0x%08X | BBP_R0=0x%02X".format(RX_FILTER_PASSIVE_SCAN, bbpR0),
                errorCode = if (macDetachWarning != null) "USB_DETACHED_IN_FINALLY" else "NONE",
            )

            PassiveScanOutcome.Completed(
                Mt7601uPassiveScanResult(
                    channelsScanned = SCAN_CHANNELS,
                    channelStats = channelStats.toList(),
                    totalFrames = totalFrames,
                    totalBeacons = totalBeacons,
                    networks = networks,
                    firstFrameHex64 = firstFrameHex64,
                    elapsedMs = totalElapsedMs,
                    macSysCtrlFinal = macSysCtrlFinal,
                    rxFilterValue = RX_FILTER_PASSIVE_SCAN,
                    bbpVersionByte = bbpR0,
                    summaryHeadline = headline,
                    detachWarning = macDetachWarning,
                ),
            )
        } catch (ce: CancellationException) {
            val macHex = if (macSysCtrlFinal == -1) "N/A" else Mt7601uProtocol.formatU32Hex(macSysCtrlFinal)
            val r0Str = if (bbpR0 == 0) "N/A" else "0x%02X".format(bbpR0)
            emitBoth(
                LogLevel.ERROR,
                "Step 12 cancelled at $currentStage (MAC_SYS_CTRL=$macHex)",
                REPLUG_AND_RELOAD_MESSAGE,
            )
            emitStep12Summary(
                passed = false,
                keyLine2 = "Channels=${SCAN_CHANNELS.joinToString(",")} | Frames=$totalFrames | Beacons=$totalBeacons",
                keyLine3 = "Networks=${deduplicateNetworks(allBeacons).size} | Cancelled at $currentStage",
                statusLine4 = "MAC_SYS_CTRL=$macHex | RX_FILTR=0x%08X | BBP_R0=$r0Str".format(RX_FILTER_PASSIVE_SCAN),
                errorCode = if (macRestoreFailed) "CANCELLED_AND_MAC_RESTORE_FAILED" else "CANCELLED",
            )
            throw ce
        } catch (e: Step12FailFastException) {
            val macHex = if (macSysCtrlFinal == -1) "N/A" else Mt7601uProtocol.formatU32Hex(macSysCtrlFinal)
            val r0Str = if (bbpR0 == 0) "N/A" else "0x%02X".format(bbpR0)
            val anyRestoreFail = macRestoreFailed || e.restoreFailed
            val partialNets = deduplicateNetworks(allBeacons)
            if (partialNets.isNotEmpty()) {
                val netLines = partialNets.joinToString("\n") { "  • ${it.formattedLine()} (${it.beaconCount} bcn)" }
                emitBoth(
                    LogLevel.INFO,
                    "Step 12 partial networks found before failure (${partialNets.size} unique from $totalBeacons beacon(s)):",
                    netLines,
                )
            } else if (totalFrames > 0 && !firstFrameHex64.isNullOrBlank()) {
                emitBoth(
                    LogLevel.INFO,
                    "Step 12 partial frames before failure: $totalFrames frame(s), 0 beacons",
                    "First 64B:\n$firstFrameHex64",
                )
            }
            val partial = Mt7601uPassiveScanResult(
                channelsScanned = channelStats.map { it.channel },
                channelStats = channelStats.toList(),
                totalFrames = totalFrames,
                totalBeacons = totalBeacons,
                networks = partialNets,
                firstFrameHex64 = firstFrameHex64,
                elapsedMs = elapsedSinceStartMs(),
                macSysCtrlFinal = macSysCtrlFinal,
                rxFilterValue = RX_FILTER_PASSIVE_SCAN,
                bbpVersionByte = bbpR0,
                summaryHeadline = "Passive Scan FAIL (${e.stage}): ${partialNets.size} network(s), $totalFrames frame(s) found before failure",
                failed = true,
                failureReason = "${e.stage}: ${e.detail}",
            )
            emitBoth(LogLevel.ERROR, "Step 12 FAIL at ${e.stage}: ${e.detail}", REPLUG_AND_RELOAD_MESSAGE)
            emitStep12Summary(
                passed = false,
                keyLine2 = "Channels=${SCAN_CHANNELS.joinToString(",")} | Frames=$totalFrames | Beacons=$totalBeacons",
                keyLine3 = "Networks=${partialNets.size} | ${e.detail.take(80)}",
                statusLine4 = "MAC_SYS_CTRL=$macHex | RX_FILTR=0x%08X | BBP_R0=$r0Str".format(RX_FILTER_PASSIVE_SCAN),
                errorCode = e.errorCode,
            )
            PassiveScanOutcome.FailFastError(
                stage = e.stage,
                detail = e.detail,
                restoreFailed = anyRestoreFail,
                macSysCtrlFinal = if (macSysCtrlFinal == -1) null else macSysCtrlFinal,
                partialResult = partial,
            )
        } catch (e: Exception) {
            val detail = e.message ?: e::class.java.simpleName
            val macHex = if (macSysCtrlFinal == -1) "N/A" else Mt7601uProtocol.formatU32Hex(macSysCtrlFinal)
            val r0Str = if (bbpR0 == 0) "N/A" else "0x%02X".format(bbpR0)
            val partialNets = deduplicateNetworks(allBeacons)
            if (partialNets.isNotEmpty()) {
                val netLines = partialNets.joinToString("\n") { "  • ${it.formattedLine()} (${it.beaconCount} bcn)" }
                emitBoth(
                    LogLevel.INFO,
                    "Step 12 partial networks found before exception (${partialNets.size} unique from $totalBeacons beacon(s)):",
                    netLines,
                )
            }
            val partial = Mt7601uPassiveScanResult(
                channelsScanned = channelStats.map { it.channel },
                channelStats = channelStats.toList(),
                totalFrames = totalFrames,
                totalBeacons = totalBeacons,
                networks = partialNets,
                firstFrameHex64 = firstFrameHex64,
                elapsedMs = elapsedSinceStartMs(),
                macSysCtrlFinal = macSysCtrlFinal,
                rxFilterValue = RX_FILTER_PASSIVE_SCAN,
                bbpVersionByte = bbpR0,
                summaryHeadline = "Passive Scan FAIL ($currentStage): ${partialNets.size} network(s), $totalFrames frame(s) found before failure",
                failed = true,
                failureReason = "$currentStage: $detail",
            )
            emitBoth(LogLevel.ERROR, "Step 12 exception at $currentStage: $detail", REPLUG_AND_RELOAD_MESSAGE)
            emitStep12Summary(
                passed = false,
                keyLine2 = "Channels=${SCAN_CHANNELS.joinToString(",")} | Frames=$totalFrames | Beacons=$totalBeacons",
                keyLine3 = "Networks=${partialNets.size} | ${detail.take(80)}",
                statusLine4 = "MAC_SYS_CTRL=$macHex | RX_FILTR=0x%08X | BBP_R0=$r0Str".format(RX_FILTER_PASSIVE_SCAN),
                errorCode = if (macRestoreFailed) "MAC_RESTORE_FAILED" else "EXCEPTION",
            )
            PassiveScanOutcome.FailFastError(
                stage = currentStage,
                detail = detail,
                restoreFailed = macRestoreFailed,
                macSysCtrlFinal = if (macSysCtrlFinal == -1) null else macSysCtrlFinal,
                partialResult = partial,
            )
        } finally {
            if (connection != null && claimedInterface != null) {
                val released = runCatching { connection.releaseInterface(claimedInterface) }.getOrNull()
                fullLog(LogLevel.INFO, "releaseInterface(0) -> $released", null)
            }
            if (connection != null) {
                runCatching { connection.close() }
                fullLog(LogLevel.INFO, "UsbDeviceConnection closed", null)
            }
        }
    }

    /**
     * Exact mainline Linux phy.c __mt7601u_phy_set_channel() for 20 MHz channels 1..14, RX-only:
     *   1. Write RF freq_plan (regs 17..20) via CMD_RANDOM_WRITE on MT_MCU_MEMMAP_RF (0x80000000).
     *   2. [DELIBERATE DEVIATION] Omit MT_TX_ALC_CFG_0 (0x13B0) write (Step 12 is RX-only, no TX).
     *   3. Write BBP gain settings (R62..R64) via CMD_RANDOM_WRITE on MT_MCU_MEMMAP_BBP (0x40000000).
     *   4. mt7601u_vco_cal() (RF B0 R4=0x0A, R5=0x20, R4|=0x80, msleep(2)).
     *   5. mt7601u_bbp_set_bw(MT_BW_20) (BBP R4 bits 4..3 = 0).
     *   6. mt7601u_set_bw_filter(false) (MCU_CAL_BW TX=0x00010001, RX=0x00010000).
     *   7. mt7601u_apply_ch14_fixup(ch) (BBP R4 bit5=0, R178=0xFF for ch 1..13).
     *   8. [DELIBERATE DEVIATION] Omit MT_TX_PWR_CFG_0 (0x1314) write (Step 12 is RX-only, no TX).
     *   9. mt7601u_agc_reset() (BBP R66 = (lna_gain - 8) * 2 + 0x34).
     */
    private suspend fun setChannelRxOnly(
        connection: UsbDeviceConnection,
        epOut: UsbEndpoint,
        epIn: UsbEndpoint,
        channel: Int,
        lnaGain: Int,
        emitBoth: (LogLevel, String, String?) -> Unit,
        fullLog: (LogLevel, String, String?) -> Unit,
    ): String {
        val rfPairs = buildFreqPlanRfPairs(channel)
        val rfSeq = sendMcuCmdAndWait(
            connection = connection,
            epOut = epOut,
            epIn = epIn,
            cmd = CMD_RANDOM_WRITE,
            payload = buildRandomWriteRfPayload(rfPairs),
            label = "ch$channel RF freq_plan (MEMMAP_RF 17..20)",
            failTag = "RF_FREQ_PLAN(ch$channel)",
            emitBoth = emitBoth,
            fullLog = fullLog,
        )

        // DELIBERATE DEVIATION (Step 12 RX-only): Omit MT_TX_ALC_CFG_0 (0x13B0) TX power limit write.

        val bbpPairs = buildChannelBbpGainPairs(lnaGain)
        val bbpSeq = sendMcuCmdAndWait(
            connection = connection,
            epOut = epOut,
            epIn = epIn,
            cmd = CMD_RANDOM_WRITE,
            payload = Mt7601uCalibrator.buildRandomWriteBbpPayload(bbpPairs),
            label = "ch$channel BBP gain (R62..R64)",
            failTag = "BBP_GAIN(ch$channel)",
            emitBoth = emitBoth,
            fullLog = fullLog,
        )

        // mt7601u_vco_cal() (phy.c:263-269)
        writeRfCsrFailFast(connection, 0, 4, 0x0A, "ch$channel vco_cal B0 R4=0x0A", fullLog)
        writeRfCsrFailFast(connection, 0, 5, 0x20, "ch$channel vco_cal B0 R5=0x20", fullLog)
        val b0r4 = readRfCsrFailFast(connection, 0, 4, "ch$channel vco_cal read B0 R4", fullLog)
        writeRfCsrFailFast(connection, 0, 4, (b0r4 and 0xFF) or 0x80, "ch$channel vco_cal B0 R4|=0x80", fullLog)
        delay(2L)

        // mt7601u_bbp_set_bw(MT_BW_20) (phy.c:186,423)
        bbpRmc(connection, 4, 0x18, 0x00, "ch$channel bbp_set_bw(20MHz)", fullLog)

        // mt7601u_set_bw_filter(false) (phy.c:271-287) -> filter = 0x10000
        val bwTxSeq = sendMcuCmdAndWait(
            connection = connection,
            epOut = epOut,
            epIn = epIn,
            cmd = CMD_CALIBRATION_OP,
            payload = Mt7601uCalibrator.buildCalibrationPayload(MCU_CAL_BW, 0x00010001),
            label = "ch$channel CAL_BW TX (0x00010001)",
            failTag = "CAL_BW_TX(ch$channel)",
            emitBoth = emitBoth,
            fullLog = fullLog,
        )
        val bwRxSeq = sendMcuCmdAndWait(
            connection = connection,
            epOut = epOut,
            epIn = epIn,
            cmd = CMD_CALIBRATION_OP,
            payload = Mt7601uCalibrator.buildCalibrationPayload(MCU_CAL_BW, 0x00010000),
            label = "ch$channel CAL_BW RX (0x00010000)",
            failTag = "CAL_BW_RX(ch$channel)",
            emitBoth = emitBoth,
            fullLog = fullLog,
        )

        // mt7601u_apply_ch14_fixup(ch) (phy.c:322-340) for ch 1, 6, 11 (!= 14)
        if (channel != 14) {
            bbpRmw(connection, 4, 0x20, 0x00, "ch$channel fixup BBP R4&=~0x20", fullLog)
            writeBbpSerialFailFast(connection, 178, 0xFF, "ch$channel fixup BBP R178=0xFF", fullLog)
        } else {
            writeBbpSerialFailFast(connection, 4, 0x60, "ch14 fixup BBP R4=0x60", fullLog)
            writeBbpSerialFailFast(connection, 178, 0x00, "ch14 fixup BBP R178=0x00", fullLog)
        }

        // DELIBERATE DEVIATION (Step 12 RX-only): Omit MT_TX_PWR_CFG_0 (0x1314) per-rate TX power write.

        // mt7601u_agc_reset() (phy.c:434-435,953-958)
        val agcVal = computeAgcDefault(lnaGain)
        writeBbpSerialFailFast(connection, 66, agcVal, "ch$channel agc_reset BBP R66<=0x%02X".format(agcVal), fullLog)

        return "RF=$rfSeq, BBP=$bbpSeq, BW_TX=$bwTxSeq, BW_RX=$bwRxSeq"
    }

    /**
     * Exact Linux init.c mt7601u_chip_onoff(dev, enable, reset=false):
     *   - enable=true: writes MT_WLAN_FUN_CTRL, udelay, sets WLAN_EN | WLAN_CLK_EN, polls MT_CMB_CTRL XTAL_RDY|PLL_LD.
     *   - enable=false: reads MT_WLAN_FUN_CTRL, writes val & ~WLAN_EN (keeps WLAN_CLK_EN per init.c:20-30).
     */
    private fun chipOnOff(
        connection: UsbDeviceConnection,
        enable: Boolean,
        fullLog: (LogLevel, String, String?) -> Unit,
    ) {
        val current = readRegisterWithRaw(connection, "MT_WLAN_FUN_CTRL", MT_WLAN_FUN_CTRL, fullLog).first
        writeReg32FailFast(connection, "MT_WLAN_FUN_CTRL (sync)", MT_WLAN_FUN_CTRL, current, fullLog)
        Thread.sleep(1L)

        val next = if (enable) {
            current or MT_WLAN_FUN_CTRL_WLAN_EN or MT_WLAN_FUN_CTRL_WLAN_CLK_EN
        } else {
            current and MT_WLAN_FUN_CTRL_WLAN_EN.inv()
        }
        writeReg32FailFast(
            connection,
            if (enable) "MT_WLAN_FUN_CTRL (WLAN_EN|CLK_EN)" else "MT_WLAN_FUN_CTRL (clear WLAN_EN)",
            MT_WLAN_FUN_CTRL,
            next,
            fullLog,
        )
        Thread.sleep(1L)

        if (enable) {
            for (poll in 1..200) {
                val cmb = readRegisterWithRaw(connection, "MT_CMB_CTRL", MT_CMB_CTRL, fullLog).first
                if ((cmb and MT_CMB_CTRL_XTAL_RDY) != 0 && (cmb and MT_CMB_CTRL_PLL_LD) != 0) {
                    return
                }
                Thread.sleep(1L)
            }
            fullLog(LogLevel.WARN, "MT_CMB_CTRL XTAL_RDY & PLL_LD poll did not settle in 200 tries", null)
        }
    }

    private fun waitWpdmaIdle(
        connection: UsbDeviceConnection,
        stage: String,
        maxPolls: Int,
        fullLog: (LogLevel, String, String?) -> Unit,
    ) {
        val mask = MT_WPDMA_GLO_CFG_TX_DMA_BUSY or MT_WPDMA_GLO_CFG_RX_DMA_BUSY
        for (poll in 1..maxPolls) {
            val valCfg = readRegisterWithRaw(connection, "MT_WPDMA_GLO_CFG ($stage)", MT_WPDMA_GLO_CFG, fullLog).first
            if ((valCfg and mask) == 0) return
            Thread.sleep(1L)
        }
        throw Step12FailFastException("WPDMA_IDLE($stage)", "TX/RX DMA stayed busy after $maxPolls polls", "WPDMA_BUSY")
    }

    private fun pollRegClear(
        connection: UsbDeviceConnection,
        label: String,
        offset: Int,
        mask: Int,
        maxPolls: Int,
        delayMs: Long,
        fullLog: (LogLevel, String, String?) -> Unit,
    ): Boolean {
        for (poll in 1..maxPolls) {
            val v = readRegisterWithRaw(connection, label, offset, fullLog).first
            if ((v and mask) == 0) return true
            if (poll < maxPolls) Thread.sleep(delayMs)
        }
        fullLog(LogLevel.WARN, "$label (0x%04X & 0x%08X) did not clear in $maxPolls polls".format(offset, mask), null)
        return false
    }

    private suspend fun sendMcuCmdAndWait(
        connection: UsbDeviceConnection,
        epOut: UsbEndpoint,
        epIn: UsbEndpoint,
        cmd: Int,
        payload: ByteArray,
        label: String,
        failTag: String,
        emitBoth: (LogLevel, String, String?) -> Unit,
        fullLog: (LogLevel, String, String?) -> Unit,
    ): String {
        val rxBuffer = ByteArray(maxOf(Mt7601uMcuTester.MCU_RESP_URB_SIZE, epIn.maxPacketSize))
        var firstSeq = 0

        for (retryAttempt in 0..1) {
            val seq = acquireNextMcuSeq()
            if (retryAttempt == 0) {
                firstSeq = seq
            }
            val txPacket = Mt7601uMcuTester.buildMcuCommandPacket(payload = payload, seq = seq, cmd = cmd)
            val outRet = connection.bulkTransfer(
                epOut,
                txPacket,
                txPacket.size,
                Mt7601uCalibrator.MCU_CMD_SEND_TIMEOUT_MS,
            )
            fullLog(
                if (outRet == txPacket.size) LogLevel.TX else LogLevel.ERROR,
                "MCU OUT $label seq=$seq (attempt ${retryAttempt + 1}/2) -> $outRet/${txPacket.size}B",
                "TX Raw: ${ScsiBotProtocol.formatHex(txPacket)}",
            )
            if (outRet != txPacket.size) {
                throw Step12FailFastException(
                    failTag,
                    "bulkTransfer OUT ep 0x%02X returned $outRet (expected ${txPacket.size}, seq=$seq)".format(epOut.address),
                    "MCU_OUT_ERR",
                )
            }

            for (attempt in 1..Mt7601uCalibrator.MCU_CAL_WAIT_ATTEMPTS) {
                currentCoroutineContext().ensureActive()
                val inRet = connection.bulkTransfer(
                    epIn,
                    rxBuffer,
                    rxBuffer.size,
                    Mt7601uCalibrator.MCU_CAL_WAIT_TIMEOUT_MS,
                )
                if (inRet > 0) {
                    val slice = rxBuffer.copyOfRange(0, inRet.coerceAtMost(rxBuffer.size))
                    val hdr = Mt7601uMcuTester.parseResponseHeader(slice)
                    fullLog(
                        LogLevel.RX,
                        "MCU IN attempt $attempt $failTag -> $inRet B (evt=${hdr?.evtType}, rx_seq=${hdr?.seq}, tx_seq=$seq)",
                        "RX Raw: ${ScsiBotProtocol.formatHex(slice)}",
                    )
                    if (hdr != null && hdr.isCmdDone && hdr.seq == seq) {
                        return if (retryAttempt == 0) {
                            "$seq->${hdr.seq}"
                        } else {
                            "$firstSeq(to),$seq->${hdr.seq}"
                        }
                    }
                    emitBoth(
                        LogLevel.WARN,
                        "MCU stale/mismatch $failTag: evt=${hdr?.evtType} rx_seq=${hdr?.seq} tx_seq=$seq (continuing)",
                        null,
                    )
                }
            }

            if (retryAttempt == 0) {
                val drained = drainEp85(connection, epIn, fullLog)
                emitBoth(
                    LogLevel.WARN,
                    "MCU timeout $failTag seq=$seq — drained EP 0x%02X (${drained}B), retrying ONCE...".format(epIn.address),
                    null,
                )
            } else {
                drainEp85(connection, epIn, fullLog)
                throw Step12FailFastException(
                    failTag,
                    "Timed out waiting for CMD_DONE after 1 retry (seq=$firstSeq, retry_seq=$seq)",
                    "MCU_TIMEOUT($failTag)",
                )
            }
        }
        throw Step12FailFastException(failTag, "Timed out waiting for CMD_DONE seq=$firstSeq", "MCU_TIMEOUT($failTag)")
    }

    private fun drainEp85(
        connection: UsbDeviceConnection,
        epIn: UsbEndpoint,
        fullLog: (LogLevel, String, String?) -> Unit,
    ): Int {
        val buf = ByteArray(maxOf(Mt7601uMcuTester.MCU_RESP_URB_SIZE, epIn.maxPacketSize))
        var totalDrained = 0
        for (i in 0 until MAX_EP_DRAIN_READS) {
            val ret = connection.bulkTransfer(epIn, buf, buf.size, MCU_DRAIN_TIMEOUT_MS)
            if (ret <= 0) break
            totalDrained += ret
            fullLog(LogLevel.INFO, "Drained $ret B from EP 0x%02X".format(epIn.address), null)
        }
        return totalDrained
    }

    private fun drainEp84(
        connection: UsbDeviceConnection,
        epRx: UsbEndpoint,
        rxBuffer: ByteArray,
        fullLog: (LogLevel, String, String?) -> Unit,
    ): Int {
        var totalDrained = 0
        for (i in 0 until MAX_EP_DRAIN_READS) {
            val ret = connection.bulkTransfer(epRx, rxBuffer, rxBuffer.size, MCU_DRAIN_TIMEOUT_MS)
            if (ret <= 0) break
            totalDrained += ret
            fullLog(LogLevel.INFO, "Drained $ret B from EP 0x%02X".format(epRx.address), null)
        }
        return totalDrained
    }

    private fun readFull256EepromFromEfuse(
        connection: UsbDeviceConnection,
        fullLog: (LogLevel, String, String?) -> Unit,
    ): ByteArray {
        val eeprom = ByteArray(Mt7601uEepromReader.MT7601U_EEPROM_SIZE)
        for (addr in 0 until Mt7601uEepromReader.MT7601U_EEPROM_SIZE step 16) {
            val (ctrl0, _) = readRegisterWithRaw(connection, "MT_EFUSE_CTRL", Mt7601uEepromReader.MT_EFUSE_CTRL, fullLog)
            val kick = Mt7601uEepromReader.buildEfuseCtrlKickValue(ctrl0, addr, Mt7601uEepromReader.MT_EE_READ)
            writeReg32FailFast(connection, "MT_EFUSE_CTRL (0x%02X)".format(addr), Mt7601uEepromReader.MT_EFUSE_CTRL, kick, fullLog)
            var kickDone = false
            var ctrlAfter = 0
            for (poll in 1..100) {
                ctrlAfter = readRegisterWithRaw(connection, "MT_EFUSE_CTRL poll", Mt7601uEepromReader.MT_EFUSE_CTRL, fullLog).first
                if ((ctrlAfter and Mt7601uEepromReader.MT_EFUSE_CTRL_KICK) == 0) {
                    kickDone = true
                    break
                }
                Thread.sleep(1L)
            }
            if (!kickDone) throw Step12FailFastException("EFUSE_READ(0x%02X)".format(addr), "KICK timed out", "EFUSE_TIMEOUT")
            if ((ctrlAfter and Mt7601uEepromReader.MT_EFUSE_CTRL_AOUT_MASK) == Mt7601uEepromReader.MT_EFUSE_CTRL_AOUT_MASK) {
                for (b in 0 until 16) eeprom[addr + b] = 0xFF.toByte()
            } else {
                for (w in 0 until 4) {
                    val word = readRegisterWithRaw(
                        connection,
                        "MT_EFUSE_DATA$w",
                        Mt7601uEepromReader.MT_EFUSE_DATA_BASE + (w shl 2),
                        fullLog,
                    ).first
                    Mt7601uProtocol.writeLe32(eeprom, addr + w * 4, word)
                }
            }
        }
        return eeprom
    }

    private fun bbpRmw(
        connection: UsbDeviceConnection,
        reg: Int,
        mask: Int,
        value: Int,
        label: String,
        fullLog: (LogLevel, String, String?) -> Unit,
    ): Int {
        val oldVal = readBbpSerialFailFast(connection, reg, "$label read", fullLog).first
        val newVal = (oldVal and (mask and 0xFF).inv()) or (value and 0xFF)
        writeBbpSerialFailFast(connection, reg, newVal, "$label write", fullLog)
        return newVal
    }

    private fun bbpRmc(
        connection: UsbDeviceConnection,
        reg: Int,
        mask: Int,
        value: Int,
        label: String,
        fullLog: (LogLevel, String, String?) -> Unit,
    ): Int {
        val oldVal = readBbpSerialFailFast(connection, reg, "$label read", fullLog).first
        val newVal = (oldVal and (mask and 0xFF).inv()) or (value and 0xFF)
        if (newVal != oldVal) {
            writeBbpSerialFailFast(connection, reg, newVal, "$label write", fullLog)
        }
        return newVal
    }

    private fun writeBbpSerialFailFast(
        connection: UsbDeviceConnection,
        bbpReg: Int,
        value: Int,
        label: String,
        fullLog: (LogLevel, String, String?) -> Unit,
    ) {
        waitBbpCsrNotBusy(connection, "pre-write $label", fullLog)
        val cmd = Mt7601uBbpInitializer.buildBbpSerialWriteCommand(bbpReg, value)
        writeReg32FailFast(connection, "MT_BBP_CSR_CFG ($label)", Mt7601uBbpInitializer.MT_BBP_CSR_CFG, cmd, fullLog)
        waitBbpCsrNotBusy(connection, "post-write $label", fullLog)
    }

    private fun readBbpSerialFailFast(
        connection: UsbDeviceConnection,
        bbpReg: Int,
        label: String,
        fullLog: (LogLevel, String, String?) -> Unit,
    ): Pair<Int, String> {
        waitBbpCsrNotBusy(connection, "pre-read $label", fullLog)
        val cmd = Mt7601uBbpInitializer.buildBbpSerialReadCommand(bbpReg)
        writeReg32FailFast(connection, "MT_BBP_CSR_CFG ($label)", Mt7601uBbpInitializer.MT_BBP_CSR_CFG, cmd, fullLog)
        val (csrVal, raw) = waitBbpCsrNotBusy(connection, "post-read $label", fullLog)
        val regInCsr = (csrVal ushr Mt7601uBbpInitializer.MT_BBP_CSR_CFG_REG_NUM_SHIFT) and 0xFF
        if (regInCsr != (bbpReg and 0xFF)) {
            throw Step12FailFastException("BBP R$bbpReg ($label)", "REG_NUM mismatch: $regInCsr", "BBP_REG_MISMATCH")
        }
        return Mt7601uBbpInitializer.extractBbpValue(csrVal) to raw
    }

    private fun waitBbpCsrNotBusy(
        connection: UsbDeviceConnection,
        label: String,
        fullLog: (LogLevel, String, String?) -> Unit,
    ): Pair<Int, String> {
        for (attempt in 1..Mt7601uBbpInitializer.BBP_CSR_BUSY_POLL_ATTEMPTS) {
            val (csrVal, raw) = readRegisterWithRaw(connection, "MT_BBP_CSR_CFG ($label)", Mt7601uBbpInitializer.MT_BBP_CSR_CFG, fullLog)
            if (!Mt7601uBbpInitializer.isBbpBusy(csrVal)) return csrVal to raw
            if (attempt < Mt7601uBbpInitializer.BBP_CSR_BUSY_POLL_ATTEMPTS) {
                Thread.sleep(Mt7601uBbpInitializer.BBP_CSR_BUSY_POLL_DELAY_MS)
            }
        }
        throw Step12FailFastException("BBP CSR ($label)", "BUSY bit stayed set", "BBP_CSR_TIMEOUT")
    }

    private fun writeRfCsrFailFast(
        connection: UsbDeviceConnection,
        bank: Int,
        offset: Int,
        value: Int,
        label: String,
        fullLog: (LogLevel, String, String?) -> Unit,
    ) {
        waitRfCsrKickClear(connection, "pre-write $label", fullLog)
        val cmd = Mt7601uRfInitializer.buildRfCsrWriteCommand(bank, offset, value)
        writeReg32FailFast(connection, "MT_RF_CSR_CFG ($label)", Mt7601uRfInitializer.MT_RF_CSR_CFG, cmd, fullLog)
    }

    private fun readRfCsrFailFast(
        connection: UsbDeviceConnection,
        bank: Int,
        offset: Int,
        label: String,
        fullLog: (LogLevel, String, String?) -> Unit,
    ): Int {
        waitRfCsrKickClear(connection, "pre-read $label", fullLog)
        val cmd = Mt7601uRfInitializer.buildRfCsrReadCommand(bank, offset)
        writeReg32FailFast(connection, "MT_RF_CSR_CFG ($label)", Mt7601uRfInitializer.MT_RF_CSR_CFG, cmd, fullLog)
        val (csrVal, _) = waitRfCsrKickClear(connection, "post-read $label", fullLog)
        val rxBank = Mt7601uRfInitializer.extractRfBank(csrVal)
        val rxReg = Mt7601uRfInitializer.extractRfRegId(csrVal)
        if (rxBank != bank || rxReg != offset) {
            throw Step12FailFastException("RF B$bank R$offset ($label)", "CSR returned B$rxBank R$rxReg", "RF_CSR_ID_MISMATCH")
        }
        return Mt7601uRfInitializer.extractRfData(csrVal)
    }

    private fun waitRfCsrKickClear(
        connection: UsbDeviceConnection,
        label: String,
        fullLog: (LogLevel, String, String?) -> Unit,
    ): Pair<Int, String> {
        for (attempt in 1..Mt7601uRfInitializer.RF_CSR_KICK_POLL_ATTEMPTS) {
            val (csrVal, raw) = readRegisterWithRaw(connection, "MT_RF_CSR_CFG ($label)", Mt7601uRfInitializer.MT_RF_CSR_CFG, fullLog)
            if (!Mt7601uRfInitializer.isRfKickBusy(csrVal)) return csrVal to raw
            if (attempt < Mt7601uRfInitializer.RF_CSR_KICK_POLL_ATTEMPTS) {
                Thread.sleep(Mt7601uRfInitializer.RF_CSR_KICK_POLL_DELAY_MS)
            }
        }
        throw Step12FailFastException("RF CSR ($label)", "KICK bit stayed set", "RF_CSR_TIMEOUT")
    }

    private fun findPktRxInEndpoint(intf: UsbInterface): UsbEndpoint? {
        var firstIn: UsbEndpoint? = null
        for (i in 0 until intf.endpointCount) {
            val ep = intf.getEndpoint(i)
            if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK &&
                ep.direction == UsbConstants.USB_DIR_IN
            ) {
                if (ep.address == MT_EP_IN_PKT_RX) return ep
                if (firstIn == null) firstIn = ep
            }
        }
        return firstIn
    }

    private fun findInbandCmdOutEndpoint(intf: UsbInterface): UsbEndpoint? {
        var firstOut: UsbEndpoint? = null
        for (i in 0 until intf.endpointCount) {
            val ep = intf.getEndpoint(i)
            if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK &&
                ep.direction == UsbConstants.USB_DIR_OUT
            ) {
                if (ep.address == MT_EP_OUT_INBAND_CMD) return ep
                if (firstOut == null) firstOut = ep
            }
        }
        return firstOut
    }

    private fun findCmdRespInEndpoint(intf: UsbInterface): UsbEndpoint? {
        val bulkIns = mutableListOf<UsbEndpoint>()
        for (i in 0 until intf.endpointCount) {
            val ep = intf.getEndpoint(i)
            if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK &&
                ep.direction == UsbConstants.USB_DIR_IN
            ) {
                if (ep.address == MT_EP_IN_CMD_RESP) return ep
                bulkIns += ep
            }
        }
        return bulkIns.getOrNull(1) ?: bulkIns.firstOrNull()
    }

    private fun readRegisterSafe(connection: UsbDeviceConnection, offset: Int): Int? {
        val buf = ByteArray(Mt7601uProtocol.MT_VEND_BUF_SIZE)
        val ret = connection.controlTransfer(
            Mt7601uProtocol.BM_REQUEST_TYPE_VENDOR_IN,
            Mt7601uProtocol.MT_VEND_MULTI_READ,
            0x0000,
            offset,
            buf,
            Mt7601uProtocol.MT_VEND_BUF_SIZE,
            Mt7601uProtocol.MT_VEND_REQ_TOUT_MS,
        )
        return if (ret == Mt7601uProtocol.MT_VEND_BUF_SIZE) Mt7601uProtocol.decodeLe32(buf) else null
    }

    private fun readRegisterWithRaw(
        connection: UsbDeviceConnection,
        registerName: String,
        offset: Int,
        fullLog: (LogLevel, String, String?) -> Unit,
    ): Pair<Int, String> {
        val buf = ByteArray(Mt7601uProtocol.MT_VEND_BUF_SIZE)
        var lastRet = -1
        for (attempt in 1..Mt7601uProtocol.MT_VEND_REQ_MAX_RETRY) {
            val ret = connection.controlTransfer(
                Mt7601uProtocol.BM_REQUEST_TYPE_VENDOR_IN,
                Mt7601uProtocol.MT_VEND_MULTI_READ,
                0x0000,
                offset,
                buf,
                Mt7601uProtocol.MT_VEND_BUF_SIZE,
                Mt7601uProtocol.MT_VEND_REQ_TOUT_MS,
            )
            lastRet = ret
            if (ret == Mt7601uProtocol.MT_VEND_BUF_SIZE) {
                val rawSlice = buf.copyOfRange(0, Mt7601uProtocol.MT_VEND_BUF_SIZE)
                val value = Mt7601uProtocol.decodeLe32(rawSlice)
                val rawStr = "0x%04X => %s | LE: %s".format(
                    offset,
                    Mt7601uProtocol.formatU32Hex(value),
                    ScsiBotProtocol.formatHex(rawSlice),
                )
                return value to rawStr
            }
            fullLog(
                LogLevel.WARN,
                "controlTransfer IN: $registerName (0x%04X) attempt $attempt/${Mt7601uProtocol.MT_VEND_REQ_MAX_RETRY} -> ret=$ret".format(offset),
                null,
            )
            if (attempt < Mt7601uProtocol.MT_VEND_REQ_MAX_RETRY) {
                Thread.sleep(Mt7601uProtocol.MT_VEND_RETRY_DELAY_MS)
            }
        }
        throw Step12FailFastException("$registerName (0x%04X)".format(offset), "controlTransfer IN failed (last ret=$lastRet)", "USB_CTRL_IN_ERR")
    }

    private fun writeReg32FailFast(
        connection: UsbDeviceConnection,
        registerName: String,
        offset: Int,
        value: Int,
        fullLog: (LogLevel, String, String?) -> Unit,
    ) {
        val lo = value and 0xFFFF
        val hi = (value ushr 16) and 0xFFFF
        writeVendorSingleFailFast(connection, "$registerName[lo]", lo, offset, fullLog)
        writeVendorSingleFailFast(connection, "$registerName[hi]", hi, offset + 2, fullLog)
    }

    private fun writeVendorSingleFailFast(
        connection: UsbDeviceConnection,
        label: String,
        wValue: Int,
        wIndex: Int,
        fullLog: (LogLevel, String, String?) -> Unit,
    ) {
        var lastRet = -1
        for (attempt in 1..Mt7601uProtocol.MT_VEND_REQ_MAX_RETRY) {
            val ret = connection.controlTransfer(
                Mt7601uProtocol.BM_REQUEST_TYPE_VENDOR_OUT,
                Mt7601uProtocol.MT_VEND_WRITE,
                wValue,
                wIndex,
                null,
                0,
                Mt7601uProtocol.MT_VEND_REQ_TOUT_MS,
            )
            lastRet = ret
            if (ret >= 0) return
            fullLog(
                LogLevel.WARN,
                "WRITE $label (addr=0x%04X) attempt #$attempt/${Mt7601uProtocol.MT_VEND_REQ_MAX_RETRY} -> ret=$ret".format(wIndex),
                null,
            )
            if (attempt < Mt7601uProtocol.MT_VEND_REQ_MAX_RETRY) {
                Thread.sleep(Mt7601uProtocol.MT_VEND_RETRY_DELAY_MS)
            }
        }
        throw Step12FailFastException("$label (0x%04X)".format(wIndex), "controlTransfer OUT failed (last ret=$lastRet)", "USB_CTRL_OUT_ERR")
    }

    internal fun isDeviceStillAttached(manager: UsbManager, device: UsbDevice): Boolean =
        runCatching {
            manager.deviceList.values.any {
                it.vendorId == device.vendorId &&
                    it.productId == device.productId &&
                    it.deviceName == device.deviceName
            }
        }.getOrDefault(false)

    internal fun isMacVerifyFailureDueToDetach(deviceStillAttached: Boolean, errorDetail: String?): Boolean {
        if (!deviceStillAttached) return true
        val lower = errorDetail?.lowercase(java.util.Locale.US).orEmpty()
        return lower.contains("enodev") || lower.contains("detached") || lower.contains("no such device")
    }
}
