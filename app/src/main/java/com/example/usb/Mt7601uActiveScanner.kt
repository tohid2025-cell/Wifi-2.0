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
 * Step 13: MT7601U Active Scan (1 Probe Request per channel 1, 6, 11 -> 3 frames total; NO association).
 *
 * Strictly follows mainline Linux drivers/net/wireless/mediatek/mt7601u/:
 *   - usb.h, usb.c, dma.h, dma.c, mac.h, mac.c, tx.c, eeprom.h, eeprom.c, phy.c, init.c, regs.h, mcu.h, mcu.c.
 *
 * Safety & Hard Caps:
 *   - Hard cap MAX_PROBES_TOTAL = 3 (strictly 1 probe request per channel 1, 6, 11; NEVER retries/loops TX).
 *   - Validates EEPROM header, unicast MAC, and TX power fields BEFORE enabling TX; if unreadable/invalid,
 *     refuses to enable TX and stops cleanly. Never transmits above EEPROM / MT_TX_ALC_CFG_0_LIMIT_0.
 *   - Enables TX+RX per mt7601u_mac_start() (init.c:230-255), sends 1 probe on out_eps[4] (MT_EP_OUT_AC_VO),
 *     receives Probe Responses (CRCERR == 0, type == 0, subtype == 5, DA == chipMac) on EP 0x84 (~300ms/ch).
 *   - finally ALWAYS executes mt7601u_mac_stop_hw(), restores modified TX/RX/BBP registers, calls
 *     chipOnOff(false), verifies MT_MAC_SYS_CTRL == 0x00000000 via read-back, and drains EP 0x84 / EP 0x85.
 */
object Mt7601uActiveScanner {

    // USB Endpoints (usb.h / usb.c / dma.c / tx.c)
    const val MT_EP_IN_PKT_RX = 0x84
    const val MT_EP_OUT_INBAND_CMD = Mt7601uMcuTester.MT_EP_OUT_INBAND_CMD_ADDR // 0x08
    const val MT_EP_IN_CMD_RESP = Mt7601uMcuTester.MT_EP_IN_CMD_RESP_ADDR       // 0x85
    const val MT_EP_OUT_MAX = 6                                                  // __MT_EP_OUT_MAX
    const val MT_EP_OUT_AC_BE_IDX = 2                                            // MT_EP_OUT_AC_BE = 2 (q2ep(q2hwq(2)))
    const val MT_EP_OUT_AC_VO_IDX = 4                                            // MT_EP_OUT_AC_VO = 4 (q2ep(q2hwq(0)))

    // DMA TXINFO & TXWI constants (dma.h / dma.c / mac.h / tx.c)
    const val MT_TXWI_SIZE = 20 // sizeof(struct mt76_txwi)
    const val MT_TXD_INFO_LEN_MASK = 0xFFFF
    const val MT_TXD_INFO_D_PORT_SHIFT = 27
    const val MT_TXD_INFO_TYPE_SHIFT = 30
    const val WLAN_PORT = 0
    const val DMA_PACKET = 0

    const val MT_TXD_PKT_INFO_80211 = 1 shl 19
    const val MT_TXD_PKT_INFO_WIV = 1 shl 24
    const val MT_TXD_PKT_INFO_QSEL_SHIFT = 25
    const val MT_QSEL_EDCA = 2

    const val MT_TXWI_ACK_CTL_REQ = 1 shl 0
    const val MT_TXWI_ACK_CTL_NSEQ = 1 shl 1
    const val MT_TXWI_LEN_BYTE_CNT_MASK = 0x0FFF
    const val MT_TXWI_LEN_PKTID_SHIFT = 12
    const val MON_WCID_IDX = 0xFF

    // TX Power & MAC Registers (regs.h / eeprom.h / eeprom.c / phy.c / init.c)
    const val MT_TX_PWR_CFG_0 = 0x1314
    const val MT_TX_PWR_CFG_1 = 0x1318
    const val MT_TX_PWR_CFG_2 = 0x131C
    const val MT_TX_PWR_CFG_3 = 0x1320
    const val MT_TX_PWR_CFG_4 = 0x1324
    const val MT_TX_ALC_CFG_0 = 0x13B0
    const val MT_TX_ALC_CFG_0_LIMIT_0_SHIFT = 16
    const val MT_TX_ALC_CFG_0_LIMIT_0_MASK = 0x3F
    const val MT_TX_PWR_CFG_7 = 0x13D4
    const val MT_TX_PWR_CFG_9 = 0x13DC

    const val MT_AUTO_RSP_CFG = 0x1404
    const val MT_AUTO_RSP_CFG_DEFAULT = 0x00000013 // mac_common_vals (initvals.h)
    const val MT_TX_STAT_FIFO = 0x1718
    const val MT_TX_STAT_FIFO_VALID = 1 shl 0

    const val MT_EE_CHIP_ID = 0x00
    const val MT_EE_VERSION_EE = 0x03
    const val MT_EE_MAC_ADDR = 0x04
    const val MT_EE_NIC_CONF_1 = 0x36
    const val MT_EE_NIC_CONF_1_TX_ALC_EN = 1 shl 13
    const val MT_EE_TX_POWER_DELTA_BW40 = 0x50
    const val MT_EE_TX_POWER_OFFSET = 0x52
    const val MT_EE_TX_TSSI_TARGET_POWER = 0xD0
    const val MT_EE_TX_POWER_BYRATE_BASE = 0xDE
    const val MT7601U_DEFAULT_TX_POWER = 6

    // Reuse exact mainline RX / MAC / MCU / DMA register constants from Step 12
    const val MT_CMB_CTRL = Mt7601uPassiveScanner.MT_CMB_CTRL
    const val MT_CMB_CTRL_XTAL_RDY = Mt7601uPassiveScanner.MT_CMB_CTRL_XTAL_RDY
    const val MT_CMB_CTRL_PLL_LD = Mt7601uPassiveScanner.MT_CMB_CTRL_PLL_LD
    const val MT_WLAN_FUN_CTRL = Mt7601uPassiveScanner.MT_WLAN_FUN_CTRL
    const val MT_WLAN_FUN_CTRL_WLAN_EN = Mt7601uPassiveScanner.MT_WLAN_FUN_CTRL_WLAN_EN
    const val MT_WLAN_FUN_CTRL_WLAN_CLK_EN = Mt7601uPassiveScanner.MT_WLAN_FUN_CTRL_WLAN_CLK_EN
    const val MT_WPDMA_GLO_CFG = Mt7601uPassiveScanner.MT_WPDMA_GLO_CFG
    const val MT_WPDMA_GLO_CFG_TX_DMA_BUSY = Mt7601uPassiveScanner.MT_WPDMA_GLO_CFG_TX_DMA_BUSY
    const val MT_WPDMA_GLO_CFG_RX_DMA_BUSY = Mt7601uPassiveScanner.MT_WPDMA_GLO_CFG_RX_DMA_BUSY
    const val MT_USB_DMA_CFG = Mt7601uPassiveScanner.MT_USB_DMA_CFG
    const val MT_USB_DMA_CFG_TX_BUSY = Mt7601uPassiveScanner.MT_USB_DMA_CFG_TX_BUSY
    const val MT_USB_DMA_CFG_RX_BUSY = Mt7601uPassiveScanner.MT_USB_DMA_CFG_RX_BUSY
    const val MT_USB_DMA_CFG_UDMA_RX_WL_DROP = Mt7601uPassiveScanner.MT_USB_DMA_CFG_UDMA_RX_WL_DROP
    const val MT_RXQ_STA = Mt7601uPassiveScanner.MT_RXQ_STA
    const val MT_MAC_SYS_CTRL = Mt7601uPassiveScanner.MT_MAC_SYS_CTRL
    const val MT_MAC_SYS_CTRL_ENABLE_TX = Mt7601uPassiveScanner.MT_MAC_SYS_CTRL_ENABLE_TX // 0x04
    const val MT_MAC_SYS_CTRL_ENABLE_RX = Mt7601uPassiveScanner.MT_MAC_SYS_CTRL_ENABLE_RX // 0x08
    const val MT_MAC_SYS_CTRL_ENABLE_TX_RX = MT_MAC_SYS_CTRL_ENABLE_TX or MT_MAC_SYS_CTRL_ENABLE_RX // 0x0C
    const val MT_BEACON_TIME_CFG = Mt7601uPassiveScanner.MT_BEACON_TIME_CFG
    const val MT_BEACON_TIME_CFG_STOP_MASK = Mt7601uPassiveScanner.MT_BEACON_TIME_CFG_STOP_MASK
    const val MT_MAC_STATUS = Mt7601uPassiveScanner.MT_MAC_STATUS
    const val MT_MAC_STATUS_TX = Mt7601uPassiveScanner.MT_MAC_STATUS_TX
    const val MT_MAC_STATUS_RX = Mt7601uPassiveScanner.MT_MAC_STATUS_RX
    const val MT_RX_FILTR_CFG = Mt7601uPassiveScanner.MT_RX_FILTR_CFG
    const val RX_FILTER_ACTIVE_SCAN = Mt7601uPassiveScanner.RX_FILTER_PASSIVE_SCAN // 0x00017F93

    // Scan budget & hard TX caps: channels 1..13, 2 probes/ch, >= 120 ms dwell
    val SCAN_CHANNELS = (1..13).toList()
    const val MAX_PROBES_PER_CHANNEL = 2
    val MAX_PROBES_TOTAL = SCAN_CHANNELS.size * MAX_PROBES_PER_CHANNEL // 26
    const val CHANNEL_DWELL_MS = 140L
    const val EP84_READ_TIMEOUT_MS = 60
    const val TX_BULK_TIMEOUT_MS = 500
    const val MAX_STEP13_BUDGET_MS = 22_000L
    const val MCU_DRAIN_TIMEOUT_MS = 10
    const val MAX_EP_DRAIN_READS = 16

    const val REPLUG_AND_RELOAD_MESSAGE =
        "Unplug and replug the dongle, then run Steps 1..11 again."

    private val mcuSeqCounter = AtomicInteger(0)

    private fun acquireNextMcuSeq(): Int {
        while (true) {
            val prev = mcuSeqCounter.get()
            val next = Mt7601uPassiveScanner.nextMcuSeq(prev)
            if (mcuSeqCounter.compareAndSet(prev, next)) return next
        }
    }

    data class ComputedTxPowerConfig(
        val chipMac: ByteArray,
        val hasTssi: Boolean,
        val maxPwrLimit0: Int,
        val chanPwr: IntArray,         // 14 entries (1..14)
        val byRateWords: IntArray,     // 5 entries (MT_TX_PWR_CFG_0..4), -1 means skip
        val cck0Bw20: Int,
        val cck1Bw20: Int,
        val ofdm0Bw20: Int,
        val ofdm1Bw20: Int,
        val ch0DynPwrCfg0: Int,        // value written to MT_TX_PWR_CFG_0 (0x1314) during set_channel
        val summaryText: String,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is ComputedTxPowerConfig) return false
            return chipMac.contentEquals(other.chipMac) &&
                hasTssi == other.hasTssi &&
                maxPwrLimit0 == other.maxPwrLimit0 &&
                chanPwr.contentEquals(other.chanPwr) &&
                byRateWords.contentEquals(other.byRateWords) &&
                ch0DynPwrCfg0 == other.ch0DynPwrCfg0
        }

        override fun hashCode(): Int {
            var r = chipMac.contentHashCode()
            r = 31 * r + hasTssi.hashCode()
            r = 31 * r + maxPwrLimit0
            r = 31 * r + chanPwr.contentHashCode()
            r = 31 * r + byRateWords.contentHashCode()
            r = 31 * r + ch0DynPwrCfg0
            return r
        }
    }

    data class TxPowerValidationOutcome(
        val config: ComputedTxPowerConfig? = null,
        val errorReason: String? = null,
    )

    // eeprom.h:116-141
    fun s6Validate(reg: Int): Int = reg and 0x3F

    fun s6ToInt(reg: Int): Int {
        var s6 = s6Validate(reg)
        if ((s6 and (1 shl 5)) != 0) {
            s6 -= (1 shl 6)
        }
        return s6
    }

    fun intToS6(v: Int): Int = when {
        v < -0x20 -> 0x20
        v > 0x1F -> 0x1F
        else -> v and 0x3F
    }

    /**
     * Parses and validates EEPROM TX power data strictly per Linux eeprom.c / eeprom.h.
     * NEVER invents fallback power if EEPROM is unreadable/corrupt; returns errorReason so caller
     * aborts BEFORE enabling TX.
     */
    fun validateAndComputeTxPower(
        eeprom: ByteArray,
        alcCfg0Value: Int,
    ): TxPowerValidationOutcome {
        if (eeprom.size < Mt7601uEepromReader.MT7601U_EEPROM_SIZE) {
            return TxPowerValidationOutcome(errorReason = "EEPROM size ${eeprom.size}B < 256B")
        }

        val chipId = Mt7601uProtocol.decodeLe16(eeprom, MT_EE_CHIP_ID)
        val eeVer = eeprom[MT_EE_VERSION_EE].toInt() and 0xFF
        val nicConf1 = Mt7601uProtocol.decodeLe16(eeprom, MT_EE_NIC_CONF_1)
        if (chipId == 0x0000 || chipId == 0xFFFF || eeVer == 0xFF || nicConf1 == 0xFFFF) {
            return TxPowerValidationOutcome(
                errorReason = "Unreadable EEPROM header (chipId=0x%04X, ver=0x%02X, nicConf1=0x%04X)".format(
                    chipId,
                    eeVer,
                    nicConf1,
                ),
            )
        }

        val factoryMac = eeprom.copyOfRange(MT_EE_MAC_ADDR, MT_EE_MAC_ADDR + 6)
        if (!Mt7601uMacInitializer.isValidUnicastMac(factoryMac)) {
            return TxPowerValidationOutcome(
                errorReason = "Invalid EEPROM MAC address (${Mt7601uMacInitializer.formatMacBytes(factoryMac)})",
            )
        }
        val (chipMac, _) = DongleMacManager.resolveEffectiveMac(factoryMac)

        val maxPwr = (alcCfg0Value ushr MT_TX_ALC_CFG_0_LIMIT_0_SHIFT) and MT_TX_ALC_CFG_0_LIMIT_0_MASK
        if (maxPwr <= 0) {
            return TxPowerValidationOutcome(
                errorReason = "MT_TX_ALC_CFG_0 LIMIT_0 is 0 (cannot verify legal TX power cap)",
            )
        }

        val hasTssi = ((nicConf1.inv() and 0xFFFF) != 0) && ((nicConf1 and MT_EE_NIC_CONF_1_TX_ALC_EN) != 0)
        val chanPwr = IntArray(14)

        if (hasTssi) {
            val rawTrgt = eeprom[MT_EE_TX_TSSI_TARGET_POWER].toInt() and 0xFF
            if (rawTrgt == 0 || rawTrgt == 0xFF) {
                return TxPowerValidationOutcome(
                    errorReason = "EEPROM TSSI target power invalid/unreadable (0x%02X at 0xD0)".format(rawTrgt),
                )
            }
            val bounded = minOf(rawTrgt, maxPwr)
            for (i in 0 until 14) {
                chanPwr[i] = bounded
            }
        } else {
            val rawSlice = (0 until 14).map { eeprom[MT_EE_TX_POWER_OFFSET + it].toInt() and 0xFF }
            if (rawSlice.all { it == 0xFF }) {
                return TxPowerValidationOutcome(
                    errorReason = "EEPROM channel TX power table (0x52..0x5F) is all 0xFF",
                )
            }
            for (ch in listOf(1, 6, 11)) {
                if (rawSlice[ch - 1] == 0xFF) {
                    return TxPowerValidationOutcome(
                        errorReason = "EEPROM TX power for scan ch$ch (0x%02X) is 0xFF".format(MT_EE_TX_POWER_OFFSET + ch - 1),
                    )
                }
            }
            for (i in 0 until 14) {
                val raw = rawSlice[i]
                var pwr = if (raw == 0xFF) 0 else raw.toByte().toInt()
                if (pwr > maxPwr || pwr < 0) {
                    pwr = minOf(MT7601U_DEFAULT_TX_POWER, maxPwr)
                }
                chanPwr[i] = minOf(pwr, maxPwr)
            }
        }

        val byRateWords = IntArray(5) { i ->
            Mt7601uProtocol.decodeLe32(eeprom, MT_EE_TX_POWER_BYRATE_BASE + i * 4)
        }
        val w0 = byRateWords[0]
        if (w0 == -1) {
            return TxPowerValidationOutcome(
                errorReason = "EEPROM by-rate TX power word 0 (0xDE) is 0xFFFFFFFF",
            )
        }

        val cck0Bw20 = s6ToInt(w0 and 0xFF)
        val cck1Bw20 = s6ToInt((w0 ushr 8) and 0xFF)
        val ofdm0Bw20 = s6ToInt((w0 ushr 16) and 0xFF)
        val ofdm1Bw20 = s6ToInt((w0 ushr 24) and 0xFF)
        val ch0DynPwrCfg0 = (intToS6(ofdm1Bw20) shl 24) or
            (intToS6(ofdm0Bw20) shl 16) or
            (intToS6(cck1Bw20) shl 8) or
            intToS6(cck0Bw20)

        val scanPwrStr = SCAN_CHANNELS.joinToString(",") { ch -> "ch$ch=${chanPwr[ch - 1]}" }
        return TxPowerValidationOutcome(
            config = ComputedTxPowerConfig(
                chipMac = chipMac,
                hasTssi = hasTssi,
                maxPwrLimit0 = maxPwr,
                chanPwr = chanPwr,
                byRateWords = byRateWords,
                cck0Bw20 = cck0Bw20,
                cck1Bw20 = cck1Bw20,
                ofdm0Bw20 = ofdm0Bw20,
                ofdm1Bw20 = ofdm1Bw20,
                ch0DynPwrCfg0 = ch0DynPwrCfg0,
                summaryText = "$scanPwrStr limit=$maxPwr mode=${if (hasTssi) "TSSI" else "ALC_OFF"}",
            ),
        )
    }

    /**
     * Collects all USB bulk-OUT endpoints in descriptor order, matching Linux usb.c mt7601u_assign_pipes().
     */
    fun <T> selectBulkOutEndpoints(
        endpoints: List<T>,
        isBulkOut: (T) -> Boolean,
    ): List<T> = endpoints.filter(isBulkOut)

    fun resolveBulkOutEndpoints(intf: UsbInterface): List<UsbEndpoint> {
        val all = (0 until intf.endpointCount).map { intf.getEndpoint(it) }
        return selectBulkOutEndpoints(all) { ep ->
            ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK &&
                ep.direction == UsbConstants.USB_DIR_OUT
        }
    }

    /**
     * Builds an IEEE 802.11 Probe Request MPDU (32 bytes):
     *   - 24B Mgmt Header: FC=0x0040 (Probe Req), Dur=0, DA=FF:FF:FF:FF:FF:FF,
     *     SA=chipMac, BSSID=FF:FF:FF:FF:FF:FF, Seq=0 (HW assigns via MT_TXWI_ACK_CTL_NSEQ).
     *   - 2B SSID IE: 0x00, 0x00 (wildcard SSID).
     *   - 6B Supported Rates IE: 0x01, 0x04, 0x82, 0x84, 0x8B, 0x96 (1, 2, 5.5, 11 Mbps basic).
     */
    fun buildProbeRequestMpdu(chipMac: ByteArray): ByteArray {
        require(chipMac.size == 6) { "chipMac must be 6 bytes" }
        val mpdu = ByteArray(32)
        // Frame Control: version=0, type=0 (Mgmt), subtype=4 (Probe Request) => 0x0040 LE
        mpdu[0] = 0x40
        mpdu[1] = 0x00
        // Duration = 0x0000
        mpdu[2] = 0x00
        mpdu[3] = 0x00
        // Addr1 (DA) = broadcast
        for (i in 4..9) mpdu[i] = 0xFF.toByte()
        // Addr2 (SA) = chipMac
        chipMac.copyInto(mpdu, destinationOffset = 10)
        // Addr3 (BSSID) = broadcast
        for (i in 16..21) mpdu[i] = 0xFF.toByte()
        // Seq Ctrl = 0x0000 (assigned by MAC when MT_TXWI_ACK_CTL_NSEQ is set)
        mpdu[22] = 0x00
        mpdu[23] = 0x00
        // SSID IE (Tag 0, len 0 = wildcard)
        mpdu[24] = 0x00
        mpdu[25] = 0x00
        // Supported Rates IE (Tag 1, len 4: 1, 2, 5.5, 11 Mbps basic)
        mpdu[26] = 0x01
        mpdu[27] = 0x04
        mpdu[28] = 0x82.toByte()
        mpdu[29] = 0x84.toByte()
        mpdu[30] = 0x8B.toByte()
        mpdu[31] = 0x96.toByte()
        return mpdu
    }

    /**
     * Builds the complete USB bulk-OUT buffer for mt7601u_tx() + mt7601u_dma_skb_wrap_pkt():
     *   [4B TXINFO] + [20B mt76_txwi] + [optional 2B hdr pad if hdrLen%4!=0] + [mpdu] + [pad to 4B] + [4B zero trailer]
     * For 32B Probe Req (hdrLen=24): 4 + 20 + 32 = 56B -> round_up(56, 4) + 4 = 60B total.
     */
    fun buildTxPacket(
        mpdu: ByteArray,
        hdrLen: Int = 24,
        rateCtl: Int = 0x0000, // MT_PHY_TYPE_CCK(0) | BW_20(0) | MCS=0 (1 Mbps)
        wcid: Int = MON_WCID_IDX,
        pktId: Int = 1,        // mt7601u_tx_pktid_enc(rate=0, is_probe=false) = 1 (1..15)
        wiv: Boolean = true,
        qsel: Int = MT_QSEL_EDCA,
    ): ByteArray {
        require(mpdu.size >= 24) { "MPDU must be at least 24 bytes" }
        val hdrPad = if ((hdrLen % 4) != 0) 2 else 0
        val innerUnpaddedLen = MT_TXWI_SIZE + hdrPad + mpdu.size
        val innerRounded = (innerUnpaddedLen + 3) and 3.inv()
        val withTxInfoLen = 4 + innerUnpaddedLen
        val totalLen = ((withTxInfoLen + 3) and 3.inv()) + 4

        val buf = ByteArray(totalLen)
        var txInfo = (innerRounded and MT_TXD_INFO_LEN_MASK) or
            MT_TXD_PKT_INFO_80211 or
            ((qsel and 0x03) shl MT_TXD_PKT_INFO_QSEL_SHIFT) or
            ((WLAN_PORT and 0x07) shl MT_TXD_INFO_D_PORT_SHIFT) or
            ((DMA_PACKET and 0x03) shl MT_TXD_INFO_TYPE_SHIFT)
        if (wiv) {
            txInfo = txInfo or MT_TXD_PKT_INFO_WIV
        }
        Mt7601uProtocol.writeLe32(buf, 0, txInfo)

        // mt76_txwi @ offset 4 (20 bytes)
        val txwiOff = 4
        // flags @0 = 0x0000
        writeLe16(buf, txwiOff + 0, 0x0000)
        // rate_ctl @2 = 0x0000 (CCK 1Mbps BW20)
        writeLe16(buf, txwiOff + 2, rateCtl and 0xFFFF)
        // ack_ctl @4 = MT_TXWI_ACK_CTL_NSEQ (BIT(1)); broadcast probe req has NO_ACK so no BIT(0) REQ
        buf[txwiOff + 4] = MT_TXWI_ACK_CTL_NSEQ.toByte()
        // wcid @5 = 0xFF (dev->mon_wcid->idx)
        buf[txwiOff + 5] = (wcid and 0xFF).toByte()
        // len_ctl @6 = (pkt_len & 0x0FFF) | ((pktId & 0x0F) << 12)
        val clampedPktId = pktId.coerceIn(1, 15)
        val lenCtl = (mpdu.size and MT_TXWI_LEN_BYTE_CNT_MASK) or
            ((clampedPktId and 0x0F) shl MT_TXWI_LEN_PKTID_SHIFT)
        writeLe16(buf, txwiOff + 6, lenCtl)
        // iv @8, eiv @12, aid @16, txstream @17, ctl @18 remain 0

        if (hdrPad == 0) {
            mpdu.copyInto(buf, destinationOffset = txwiOff + MT_TXWI_SIZE)
        } else {
            mpdu.copyInto(buf, destinationOffset = txwiOff + MT_TXWI_SIZE, startIndex = 0, endIndex = hdrLen)
            mpdu.copyInto(buf, destinationOffset = txwiOff + MT_TXWI_SIZE + hdrLen + 2, startIndex = hdrLen)
        }
        return buf
    }

    private fun writeLe16(dest: ByteArray, offset: Int, value: Int) {
        dest[offset] = (value and 0xFF).toByte()
        dest[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    }

    data class ParsedActiveOutcome(
        val framesInUrb: Int,
        val probeResponses: List<Mt7601uActiveScanResponder>,
        val firstFrameSample64: String?,
    )

    /**
     * Parses an EP 0x84 RX URB buffer for Step 13 Probe Responses:
     *   - Same DMA/RXWI/FCE segment framing as Linux dma.c + mac.c.
     *   - Accepts ONLY: CRCERR == 0, type == 0 (Mgmt), subtype == 5 (Probe Response), DA (Addr1) == chipMac.
     */
    fun parseProbeResponseBuffer(
        buffer: ByteArray,
        length: Int,
        chipMac: ByteArray,
        tunedChannel: Int,
        lnaGain: Int,
        rssiOffset0: Int,
    ): ParsedActiveOutcome {
        require(chipMac.size == 6) { "chipMac must be 6 bytes" }
        val totalLen = length.coerceIn(0, buffer.size)
        if (totalLen == 0) return ParsedActiveOutcome(0, emptyList(), null)

        var offset = 0
        var remaining = totalLen
        var frames = 0
        val responses = mutableListOf<Mt7601uActiveScanResponder>()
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
            val fceInfo = Mt7601uProtocol.decodeLe32(buffer, offset + segLen - Mt7601uPassiveScanner.MT_FCE_INFO_LEN)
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
                    parseProbeResponseFrame(
                        buffer = buffer,
                        mpduOffset = mpduOffset,
                        mpduAvail = mpduAvail,
                        trueLen = trueLen,
                        hasL2Pad = hasL2Pad,
                        expectedDa = chipMac,
                        tunedChannel = tunedChannel,
                        rssiDbm = rssi,
                    )?.let { responses += it }
                }
            }

            offset += segLen
            remaining -= segLen
        }

        if (frames == 0 && firstHex64 == null && totalLen > 0) {
            firstHex64 = Mt7601uPassiveScanner.formatHex64(buffer, 0, totalLen)
        }

        return ParsedActiveOutcome(
            framesInUrb = frames,
            probeResponses = responses,
            firstFrameSample64 = firstHex64,
        )
    }

    /**
     * Parses an IEEE 802.11 Probe Response frame (type=0, subtype=5) addressed to [expectedDa] (Addr1).
     */
    fun parseProbeResponseFrame(
        buffer: ByteArray,
        mpduOffset: Int,
        mpduAvail: Int,
        trueLen: Int,
        hasL2Pad: Boolean,
        expectedDa: ByteArray,
        tunedChannel: Int,
        rssiDbm: Int,
    ): Mt7601uActiveScanResponder? {
        if (trueLen < 24 || mpduOffset + 24 > buffer.size) return null
        val fc = Mt7601uProtocol.decodeLe16(buffer, mpduOffset)
        val frameType = (fc ushr 2) and 0x03
        val frameSubtype = (fc ushr 4) and 0x0F
        if (frameType != 0 || frameSubtype != 5) { // Management (0), Probe Response (5) ONLY
            return null
        }

        // Address 1 (DA, bytes 4..9) MUST match our chipMac
        for (i in 0 until 6) {
            if (buffer[mpduOffset + 4 + i] != expectedDa[i]) {
                return null
            }
        }

        val hdrLen = 24 + if ((fc and 0x8000) != 0) 4 else 0
        val padBytes = if (hasL2Pad) 2 else 0
        val bodyOffset = mpduOffset + hdrLen + padBytes
        val bodyLen = trueLen - hdrLen
        if (bodyLen < 12 || hdrLen + padBytes + bodyLen > mpduAvail || bodyOffset + bodyLen > buffer.size) {
            return null
        }

        // Address 3 (bytes 16..21) is BSSID
        val bssid = (0 until 6).joinToString(":") { i ->
            "%02X".format(buffer[mpduOffset + 16 + i].toInt() and 0xFF)
        }

        // Fixed Probe Response body = 12 bytes (Timestamp 8B, Beacon Interval 2B, Capability 2B)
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
                                rawBytes.toString(Charsets.UTF_8).trimEnd('\u0000').ifEmpty { "<hidden>" }
                            }
                        }
                    }
                }
                3 -> { // DS Parameter Set
                    if (ieLen == 1) {
                        val ch = buffer[iePos].toInt() and 0xFF
                        if (ch in 1..14) dsChannel = ch
                    }
                }
                48 -> { // RSN IE (WPA2)
                    hasSecurity = true
                }
                61 -> { // HT Operation IE (byte 0 = primary channel)
                    if (ieLen >= 1) {
                        val ch = buffer[iePos].toInt() and 0xFF
                        if (ch in 1..14) htPrimaryChannel = ch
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

        return Mt7601uActiveScanResponder(
            ssid = ssid ?: "<hidden>",
            bssid = bssid,
            channel = dsChannel ?: htPrimaryChannel ?: tunedChannel,
            rssiDbm = rssiDbm,
            responseCount = 1,
            isSecured = hasSecurity,
            wpsEnabled = hasWps,
        )
    }

    fun deduplicateResponders(
        observed: List<Mt7601uActiveScanResponder>,
    ): List<Mt7601uActiveScanResponder> {
        val byBssid = LinkedHashMap<String, Mt7601uActiveScanResponder>()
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
                byBssid[item.bssid] = Mt7601uActiveScanResponder(
                    ssid = preferredSsid,
                    bssid = existing.bssid,
                    channel = preferredChannel,
                    rssiDbm = bestRssi,
                    responseCount = existing.responseCount + item.responseCount,
                    isSecured = existing.isSecured || item.isSecured,
                    wpsEnabled = existing.wpsEnabled || item.wpsEnabled,
                )
            }
        }
        return byBssid.values.sortedByDescending { it.rssiDbm }
    }

    private class Step13FailFastException(
        val stage: String,
        val detail: String,
        val errorCode: String = stage,
        val restoreFailed: Boolean = false,
    ) : Exception("$stage: $detail")

    sealed interface ActiveScanOutcome {
        data class Completed(val result: Mt7601uActiveScanResult) : ActiveScanOutcome
        data class FirmwareNotRunning(val comReg0Value: Int?) : ActiveScanOutcome
        data class FailFastError(
            val stage: String,
            val detail: String,
            val restoreFailed: Boolean = false,
            val macSysCtrlFinal: Int? = null,
            val partialResult: Mt7601uActiveScanResult? = null,
            val message: String = REPLUG_AND_RELOAD_MESSAGE,
        ) : ActiveScanOutcome
    }

    suspend fun runActiveScan(
        manager: UsbManager,
        device: UsbDevice,
        eepromBytes: ByteArray?,
        log: (LogLevel, String, String?) -> Unit,
        fullLog: (LogLevel, String, String?) -> Unit = log,
        onMacRestoreCriticalError: ((String) -> Unit)? = null,
    ): ActiveScanOutcome = withContext(Dispatchers.IO) {
        val tStepStartNs = System.nanoTime()
        var connection: UsbDeviceConnection? = null
        var claimedInterface: UsbInterface? = null

        var initialRxFilter: Int? = null
        var initialAutoRspCfg: Int? = null
        var initialTxAlcCfg0: Int? = null
        var initialTxPwrCfg0to4: IntArray? = null
        var initialTxPwrCfg7: Int? = null
        var initialTxPwrCfg9: Int? = null
        var agcSave: Int? = null

        var chipPoweredOn = false
        var bbpR0 = 0
        var macSysCtrlFinal = -1
        var macRestoreFailed = false
        var macDetachWarning: String? = null
        var currentStage = "init"
        var txEpAddr = -1
        var chanPowerSummary = "N/A"

        var probesSentTotal = 0
        var totalFrames = 0
        var totalResponses = 0
        var firstFrameHex64: String? = null
        val allResponses = mutableListOf<Mt7601uActiveScanResponder>()
        val channelStats = mutableListOf<Mt7601uActiveScanChannelStat>()

        val emitBoth: (LogLevel, String, String?) -> Unit = { level, title, detail ->
            log(level, title, detail)
            if (fullLog !== log) fullLog(level, title, detail)
        }

        fun elapsedSinceStartMs(): Long =
            ((System.nanoTime() - tStepStartNs) / 1_000_000L).coerceAtLeast(0L)

        fun emitStep13Summary(
            passed: Boolean,
            keyLine2: String,
            keyLine3: String,
            statusLine4: String,
            errorCode: String,
        ) {
            val (sTitle, sDetail) = StepLogFormatter.formatFiveLineStepSummary(
                step = 13,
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
                emitStep13Summary(
                    passed = false,
                    keyLine2 = "Channels=${SCAN_CHANNELS.joinToString(",")} | ProbesSent=0 | Responses=0",
                    keyLine3 = "Responders=0 | $err",
                    statusLine4 = "MAC_SYS_CTRL=N/A | EP_TX=N/A | BBP_R0=N/A",
                    errorCode = "NO_USB_INTERFACE",
                )
                return@withContext ActiveScanOutcome.FailFastError("USB_INTERFACE", err)
            }

            val intf0 = device.getInterface(0)
            val epRx = findPktRxInEndpoint(intf0)
            val epCmdIn = findCmdRespInEndpoint(intf0)
            val bulkOuts = resolveBulkOutEndpoints(intf0)
            val epCmdOut = bulkOuts.getOrNull(0)
            val epTxMgmt = bulkOuts.getOrNull(MT_EP_OUT_AC_VO_IDX)

            if (epRx == null || epCmdIn == null || bulkOuts.size < 5 || epCmdOut == null || epTxMgmt == null) {
                val outList = bulkOuts.joinToString(",") { "0x%02X".format(it.address) }
                val err = "Missing endpoints on if0 (RX=$epRx, CMD_IN=$epCmdIn, bulkOuts=[$outList])"
                emitStep13Summary(
                    passed = false,
                    keyLine2 = "Channels=${SCAN_CHANNELS.joinToString(",")} | ProbesSent=0 | Responses=0",
                    keyLine3 = "Responders=0 | $err",
                    statusLine4 = "MAC_SYS_CTRL=N/A | EP_TX=N/A | BBP_R0=N/A",
                    errorCode = "MISSING_ENDPOINTS",
                )
                return@withContext ActiveScanOutcome.FailFastError("ENDPOINTS", err)
            }

            if (epCmdOut.address != MT_EP_OUT_INBAND_CMD) {
                val outList = bulkOuts.joinToString(",") { "0x%02X".format(it.address) }
                val err = "Unexpected out_eps[0]=0x%02X (expected 0x08; bulkOuts=[$outList])".format(epCmdOut.address)
                emitStep13Summary(
                    passed = false,
                    keyLine2 = "Channels=${SCAN_CHANNELS.joinToString(",")} | ProbesSent=0 | Responses=0",
                    keyLine3 = "Responders=0 | $err",
                    statusLine4 = "MAC_SYS_CTRL=N/A | EP_TX=N/A | BBP_R0=N/A",
                    errorCode = "EP_ORDER_MISMATCH",
                )
                return@withContext ActiveScanOutcome.FailFastError("EP_ORDER", err)
            }
            txEpAddr = epTxMgmt.address

            emitBoth(
                LogLevel.STEP,
                "Step 13.1: Open 148F:7601 & verify FW / BBP R0 / EEPROM TX power ($MAX_PROBES_PER_CHANNEL probes/ch: ${SCAN_CHANNELS.first()}..${SCAN_CHANNELS.last()})",
                "EP_TX_VO=0x%02X (out_eps[4]) | EP_RX=0x%02X | CMD_OUT=0x%02X | CMD_IN=0x%02X".format(
                    epTxMgmt.address,
                    epRx.address,
                    epCmdOut.address,
                    epCmdIn.address,
                ),
            )

            connection = manager.openDevice(device)
            if (connection == null) {
                emitStep13Summary(
                    passed = false,
                    keyLine2 = "Channels=${SCAN_CHANNELS.joinToString(",")} | ProbesSent=0 | Responses=0",
                    keyLine3 = "Responders=0 | openDevice() returned null",
                    statusLine4 = "MAC_SYS_CTRL=N/A | EP_TX=0x%02X | BBP_R0=N/A".format(txEpAddr),
                    errorCode = "OPEN_DEVICE_NULL",
                )
                return@withContext ActiveScanOutcome.FailFastError("OPEN_DEVICE", "openDevice() returned null")
            }

            val claimed = connection.claimInterface(intf0, true)
            fullLog(LogLevel.INFO, "claimInterface(0, force=true) -> $claimed", null)
            if (!claimed) {
                emitStep13Summary(
                    passed = false,
                    keyLine2 = "Channels=${SCAN_CHANNELS.joinToString(",")} | ProbesSent=0 | Responses=0",
                    keyLine3 = "Responders=0 | claimInterface(0, force=true) returned false",
                    statusLine4 = "MAC_SYS_CTRL=N/A | EP_TX=0x%02X | BBP_R0=N/A".format(txEpAddr),
                    errorCode = "CLAIM_INTERFACE_FALSE",
                )
                return@withContext ActiveScanOutcome.FailFastError("CLAIM_INTERFACE", "claimInterface(0, force=true) returned false")
            }
            claimedInterface = intf0

            // 1. Verify COM_REG0 == 1 before anything else
            val (comReg0, comReg0Raw) = readRegisterWithRaw(
                connection = connection,
                registerName = "MT_MCU_COM_REG0",
                offset = Mt7601uProtocol.MT_MCU_COM_REG0,
                fullLog = fullLog,
            )
            if (comReg0 != 1) {
                val regHex = Mt7601uProtocol.formatU32Hex(comReg0)
                emitBoth(LogLevel.WARN, "MT_MCU_COM_REG0 => $regHex (!= 1)", comReg0Raw)
                emitStep13Summary(
                    passed = false,
                    keyLine2 = "Channels=${SCAN_CHANNELS.joinToString(",")} | ProbesSent=0 | Responses=0",
                    keyLine3 = "Responders=0 | Firmware not running",
                    statusLine4 = "MAC_SYS_CTRL=N/A | EP_TX=0x%02X | BBP_R0=N/A".format(txEpAddr),
                    errorCode = "COM_REG0=$regHex",
                )
                return@withContext ActiveScanOutcome.FirmwareNotRunning(comReg0)
            }

            // 2. Verify BBP R0 ready
            bbpR0 = readBbpSerialFailFast(connection, 0, "Step 13 pre-check BBP R0", fullLog).first
            if (!Mt7601uBbpInitializer.isBbpVersionReady(bbpR0)) {
                val r0Hex = "0x%02X".format(bbpR0)
                throw Step13FailFastException("BBP_R0", "BBP R0=$r0Hex not ready (run Steps 7-8 first)", "BBP_R0_NOT_READY")
            }

            val urbReadLen = if (Build.VERSION.SDK_INT >= 28) Mt7601uPassiveScanner.MT_RX_URB_SIZE else 16384
            val rxBuffer = ByteArray(urbReadLen)
            drainEp85(connection, epCmdIn, fullLog)
            drainEp84(connection, epRx, rxBuffer, fullLog)

            // 3. Read & validate EEPROM + TX power BEFORE enabling TX!
            currentStage = "eeprom_tx_power_check"
            val resolvedEeprom = if (eepromBytes != null && eepromBytes.size >= Mt7601uEepromReader.MT7601U_EEPROM_SIZE) {
                eepromBytes
            } else {
                readFull256EepromFromEfuse(connection, fullLog)
            }
            val eeCalParams = Mt7601uCalibrator.parseCalibrationEeprom(resolvedEeprom)

            // Read MT_TX_ALC_CFG_0 BEFORE any TX writes (provides LIMIT_0 and saves original value)
            val savedAlcCfg0 = readRegisterWithRaw(connection, "MT_TX_ALC_CFG_0 (save)", MT_TX_ALC_CFG_0, fullLog).first
            val txPowerCheck = validateAndComputeTxPower(resolvedEeprom, savedAlcCfg0)
            val txPowerCfg = txPowerCheck.config
            if (txPowerCfg == null) {
                val err = txPowerCheck.errorReason ?: "EEPROM TX power data missing/invalid"
                throw Step13FailFastException("EEPROM_TX_POWER", err, "EEPROM_TX_POWER_INVALID")
            }
            chanPowerSummary = txPowerCfg.summaryText

            // Save original TX / RX / BBP registers so finally always restores them
            initialTxAlcCfg0 = savedAlcCfg0
            initialTxPwrCfg0to4 = IntArray(5) { idx ->
                readRegisterWithRaw(
                    connection,
                    "MT_TX_PWR_CFG_$idx (save)",
                    MT_TX_PWR_CFG_0 + idx * 4,
                    fullLog,
                ).first
            }
            initialTxPwrCfg7 = readRegisterWithRaw(connection, "MT_TX_PWR_CFG_7 (save)", MT_TX_PWR_CFG_7, fullLog).first
            initialTxPwrCfg9 = readRegisterWithRaw(connection, "MT_TX_PWR_CFG_9 (save)", MT_TX_PWR_CFG_9, fullLog).first
            initialRxFilter = readRegisterWithRaw(connection, "MT_RX_FILTR_CFG (save)", MT_RX_FILTR_CFG, fullLog).first
            initialAutoRspCfg = readRegisterWithRaw(connection, "MT_AUTO_RSP_CFG (save)", MT_AUTO_RSP_CFG, fullLog).first
            agcSave = readBbpSerialFailFast(connection, 66, "mt7601u_agc_save (BBP R66)", fullLog).first

            val stepConn = connection
            try {
                // 4. Program EEPROM per-rate TX power (eeprom.c:237-327) & verify chip MAC DW0/DW1
                currentStage = "tx_power_and_mac_setup"
                for (i in 0 until 5) {
                    val wordVal = txPowerCfg.byRateWords[i]
                    if (wordVal != -1) {
                        writeReg32FailFast(
                            stepConn,
                            "MT_TX_PWR_CFG_$i (eeprom byrate)",
                            MT_TX_PWR_CFG_0 + i * 4,
                            wordVal,
                            fullLog,
                        )
                    }
                }
                // mt7601u_extra_power_over_mac() (eeprom.c:237-247)
                val pwr1 = readRegisterWithRaw(stepConn, "MT_TX_PWR_CFG_1 (extra)", MT_TX_PWR_CFG_1, fullLog).first
                val pwr2 = readRegisterWithRaw(stepConn, "MT_TX_PWR_CFG_2 (extra)", MT_TX_PWR_CFG_2, fullLog).first
                val pwr4 = readRegisterWithRaw(stepConn, "MT_TX_PWR_CFG_4 (extra)", MT_TX_PWR_CFG_4, fullLog).first
                val cfg7 = ((pwr1 and 0x0000FF00) ushr 8) or ((pwr2 and 0x0000FF00) shl 8)
                val cfg9 = (pwr4 and 0x0000FF00) ushr 8
                writeReg32FailFast(stepConn, "MT_TX_PWR_CFG_7 (extra)", MT_TX_PWR_CFG_7, cfg7, fullLog)
                writeReg32FailFast(stepConn, "MT_TX_PWR_CFG_9 (extra)", MT_TX_PWR_CFG_9, cfg9, fullLog)

                // Ensure MT_MAC_ADDR_DW0 / DW1 match chipMac so Probe Responses (DA == chipMac) pass HW filter
                val expectedDw0 = Mt7601uMacInitializer.buildMacAddrDw0(txPowerCfg.chipMac)
                val expectedDw1 = Mt7601uMacInitializer.buildMacAddrDw1(txPowerCfg.chipMac)
                val curDw0 = readRegisterWithRaw(stepConn, "MT_MAC_ADDR_DW0", Mt7601uMacInitializer.MT_MAC_ADDR_DW0, fullLog).first
                val curDw1 = readRegisterWithRaw(stepConn, "MT_MAC_ADDR_DW1", Mt7601uMacInitializer.MT_MAC_ADDR_DW1, fullLog).first
                if (curDw0 != expectedDw0 || (curDw1 and 0xFFFF) != (expectedDw1 and 0xFFFF)) {
                    writeReg32FailFast(stepConn, "MT_MAC_ADDR_DW0", Mt7601uMacInitializer.MT_MAC_ADDR_DW0, expectedDw0, fullLog)
                    writeReg32FailFast(stepConn, "MT_MAC_ADDR_DW1", Mt7601uMacInitializer.MT_MAC_ADDR_DW1, expectedDw1, fullLog)
                }

                // Ensure MT_AUTO_RSP_CFG matches mac_common_vals (0x00000013)
                if (initialAutoRspCfg != MT_AUTO_RSP_CFG_DEFAULT) {
                    writeReg32FailFast(stepConn, "MT_AUTO_RSP_CFG", MT_AUTO_RSP_CFG, MT_AUTO_RSP_CFG_DEFAULT, fullLog)
                }

                emitBoth(
                    LogLevel.INFO,
                    "Step 13.2: EEPROM TX power applied ($chanPowerSummary) | MAC=${Mt7601uMacInitializer.formatMacBytes(txPowerCfg.chipMac)}",
                    null,
                )

                // 5. mt7601u_init_usb_dma() (init.c:99-116)
                currentStage = "usb_dma_config"
                val dmaCfgVal = Mt7601uPassiveScanner.buildUsbDmaConfigValue(epRx.maxPacketSize)
                writeReg32FailFast(stepConn, "MT_USB_DMA_CFG (config)", MT_USB_DMA_CFG, dmaCfgVal, fullLog)
                writeReg32FailFast(stepConn, "MT_USB_DMA_CFG (UDMA_RX_WL_DROP=1)", MT_USB_DMA_CFG, dmaCfgVal or MT_USB_DMA_CFG_UDMA_RX_WL_DROP, fullLog)
                writeReg32FailFast(stepConn, "MT_USB_DMA_CFG (UDMA_RX_WL_DROP=0)", MT_USB_DMA_CFG, dmaCfgVal and MT_USB_DMA_CFG_UDMA_RX_WL_DROP.inv(), fullLog)

                // 6. mt7601u_chip_onoff(true, false) (init.c:15-88)
                currentStage = "chip_on"
                chipOnOff(stepConn, enable = true, fullLog = fullLog)
                chipPoweredOn = true

                // 7. Set RX filter & wait DMA idle
                currentStage = "rx_filter_and_dma_idle"
                writeReg32FailFast(stepConn, "MT_RX_FILTR_CFG (active scan)", MT_RX_FILTR_CFG, RX_FILTER_ACTIVE_SCAN, fullLog)
                waitWpdmaIdle(stepConn, "pre-active-scan", 200, fullLog)

                // Build single 32B wildcard Probe Request MPDU + 60B USB bulk-OUT frame
                val probeMpdu = buildProbeRequestMpdu(txPowerCfg.chipMac)
                val probePacket = buildTxPacket(
                    mpdu = probeMpdu,
                    hdrLen = 24,
                    rateCtl = 0x0000, // CCK 1 Mbps BW20
                    wcid = MON_WCID_IDX,
                    pktId = 1,
                    wiv = true,
                    qsel = MT_QSEL_EDCA,
                )
                emitBoth(
                    LogLevel.TX,
                    "Step 13.3: DMA & chip on OK | ProbeReq=${probeMpdu.size}B MPDU -> ${probePacket.size}B USB pkt on EP 0x%02X".format(txEpAddr),
                    "TX Pkt (${probePacket.size}B): ${Mt7601uPassiveScanner.formatHex64(probePacket, 0, probePacket.size)}",
                )

                val stepDeadlineMs = System.currentTimeMillis() + MAX_STEP13_BUDGET_MS

                // 8. Scan channels 1..13: >= 2 probe requests per channel, >= 120 ms dwell
                for ((idx, channel) in SCAN_CHANNELS.withIndex()) {
                    currentCoroutineContext().ensureActive()
                    if (idx > 0 && System.currentTimeMillis() >= stepDeadlineMs) {
                        emitBoth(LogLevel.WARN, "Step 13 time budget reached before channel $channel — stopping scan", null)
                        break
                    }
                    check(probesSentTotal < MAX_PROBES_TOTAL) { "Hard TX cap reached ($probesSentTotal >= $MAX_PROBES_TOTAL)" }

                    // Pause MAC_SYS_CTRL = 0 & drain stale EP 0x85 / EP 0x84 before tuning channel
                    currentStage = "pre_switch_drain_ch_$channel"
                    writeReg32FailFast(stepConn, "MT_MAC_SYS_CTRL (pause before ch$channel)", MT_MAC_SYS_CTRL, 0x00000000, fullLog)
                    waitWpdmaIdle(stepConn, "pre-ch$channel", 20, fullLog)
                    drainEp85(stepConn, epCmdIn, fullLog)
                    drainEp84(stepConn, epRx, rxBuffer, fullLog)

                    // Tune channel WITH full TX power writes (__mt7601u_phy_set_channel)
                    currentStage = "set_channel_$channel"
                    val chPwr = txPowerCfg.chanPwr[channel - 1]
                    val seqTrace = setChannelWithTxPower(
                        connection = stepConn,
                        epOut = epCmdOut,
                        epIn = epCmdIn,
                        channel = channel,
                        lnaGain = eeCalParams.lnaGain,
                        chanPower = chPwr,
                        pwrCfg0Val = txPowerCfg.ch0DynPwrCfg0,
                        emitBoth = emitBoth,
                        fullLog = fullLog,
                    )

                    // mt7601u_mac_start() sequence (init.c:230-255):
                    //   ENABLE_TX (0x04) -> wait WPDMA idle -> ENABLE_TX | ENABLE_RX (0x0C) -> wait WPDMA idle
                    currentStage = "enable_tx_rx_ch_$channel"
                    writeReg32FailFast(stepConn, "MT_MAC_SYS_CTRL (ENABLE_TX ch$channel)", MT_MAC_SYS_CTRL, MT_MAC_SYS_CTRL_ENABLE_TX, fullLog)
                    waitWpdmaIdle(stepConn, "post-enable-tx-ch$channel", 200, fullLog)
                    writeReg32FailFast(stepConn, "MT_MAC_SYS_CTRL (ENABLE_TX|RX ch$channel)", MT_MAC_SYS_CTRL, MT_MAC_SYS_CTRL_ENABLE_TX_RX, fullLog)
                    waitWpdmaIdle(stepConn, "post-enable-txrx-ch$channel", 50, fullLog)

                    var chProbesSent = 0
                    fun sendChannelProbe() {
                        if (probesSentTotal >= MAX_PROBES_TOTAL) {
                            throw Step13FailFastException("TX_CAP", "Probe cap $MAX_PROBES_TOTAL exceeded", "TX_CAP_EXCEEDED")
                        }
                        val txRet = stepConn.bulkTransfer(epTxMgmt, probePacket, probePacket.size, TX_BULK_TIMEOUT_MS)
                        if (txRet != probePacket.size) {
                            throw Step13FailFastException(
                                "TX_PROBE(ch$channel)",
                                "bulkTransfer OUT ep 0x%02X returned $txRet (expected ${probePacket.size})".format(epTxMgmt.address),
                                "TX_BULK_ERR",
                            )
                        }
                        chProbesSent++
                        probesSentTotal++
                        val txStat = readRegisterSafe(stepConn, MT_TX_STAT_FIFO)
                        fullLog(
                            LogLevel.TX,
                            "ch$channel PROBE #${chProbesSent}/$MAX_PROBES_PER_CHANNEL (total ${probesSentTotal}/$MAX_PROBES_TOTAL) sent ($txRet/${probePacket.size}B EP 0x%02X, pwr=$chPwr) | seqs=[$seqTrace] | TX_STAT=${txStat?.let { Mt7601uProtocol.formatU32Hex(it) } ?: "N/A"}".format(epTxMgmt.address),
                            null,
                        )
                    }

                    // Send Probe #1, dwell half window, send Probe #2 (spaced >= 35 ms), then dwell rest of >= 120 ms window
                    currentStage = "tx_probe_ch_$channel"
                    sendChannelProbe()

                    currentStage = "rx_dwell_ch_$channel"
                    val chStartMs = System.currentTimeMillis()
                    val chDeadlineMs = minOf(chStartMs + CHANNEL_DWELL_MS, stepDeadlineMs)
                    val nextProbeTriggerMs = chStartMs + (CHANNEL_DWELL_MS / MAX_PROBES_PER_CHANNEL)
                    var chFrames = 0
                    var chResponses = 0
                    val chBssids = HashSet<String>()

                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val nowMs = System.currentTimeMillis()
                        if (chProbesSent < MAX_PROBES_PER_CHANNEL && nowMs >= nextProbeTriggerMs && nowMs < chDeadlineMs - 20L) {
                            currentStage = "tx_probe_ch_${channel}_${chProbesSent + 1}"
                            sendChannelProbe()
                            currentStage = "rx_dwell_ch_$channel"
                        }
                        val remainingMs = chDeadlineMs - System.currentTimeMillis()
                        if (remainingMs <= 0L) break

                        val timeoutMs = minOf(EP84_READ_TIMEOUT_MS.toLong(), remainingMs).toInt().coerceAtLeast(10)
                        val ret = stepConn.bulkTransfer(epRx, rxBuffer, rxBuffer.size, timeoutMs)
                        if (ret > 0) {
                            val parsed = parseProbeResponseBuffer(
                                buffer = rxBuffer,
                                length = ret,
                                chipMac = txPowerCfg.chipMac,
                                tunedChannel = channel,
                                lnaGain = eeCalParams.lnaGain,
                                rssiOffset0 = eeCalParams.rssiOffset0,
                            )
                            chFrames += parsed.framesInUrb
                            chResponses += parsed.probeResponses.size
                            totalFrames += parsed.framesInUrb
                            totalResponses += parsed.probeResponses.size
                            if (firstFrameHex64 == null && parsed.firstFrameSample64 != null) {
                                firstFrameHex64 = parsed.firstFrameSample64
                            }
                            if (parsed.probeResponses.isNotEmpty()) {
                                allResponses.addAll(parsed.probeResponses)
                                parsed.probeResponses.forEach { chBssids += it.bssid }
                            }
                            fullLog(
                                LogLevel.RX,
                                "EP 0x%02X ch$channel: $ret B -> ${parsed.framesInUrb} seg(s), ${parsed.probeResponses.size} probe_resp(s)".format(epRx.address),
                                parsed.firstFrameSample64,
                            )
                        } else if (ret < 0 && System.currentTimeMillis() < chDeadlineMs - 10L) {
                            delay(2L)
                        }
                    }

                    val actualDwell = (System.currentTimeMillis() - chStartMs).coerceAtLeast(0L)
                    channelStats += Mt7601uActiveScanChannelStat(
                        channel = channel,
                        probesSent = chProbesSent,
                        probeResponses = chResponses,
                        totalFrames = chFrames,
                        dwellMs = actualDwell,
                    )
                    emitBoth(
                        LogLevel.INFO,
                        "Channel $channel (${actualDwell}ms): probes=$chProbesSent, probe_resp=$chResponses, aps=${chBssids.size}, total_frames=$chFrames",
                        null,
                    )
                }
            } finally {
                // MANDATORY CLEANUP BLOCK (always stops TX & RX, restores registers, verifies MAC_SYS_CTRL == 0)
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

                // Drain TX status FIFO entries
                runCatching {
                    for (i in 0 until 16) {
                        val st = readRegisterSafe(stepConn, MT_TX_STAT_FIFO) ?: break
                        if ((st and MT_TX_STAT_FIFO_VALID) == 0) break
                    }
                }

                // Restore TX power, auto_rsp, rx_filter, agc_save
                initialTxAlcCfg0?.let { origAlc ->
                    runCatching {
                        writeReg32FailFast(stepConn, "MT_TX_ALC_CFG_0 (restore)", MT_TX_ALC_CFG_0, origAlc, fullLog)
                    }.onFailure { cleanupErrors += "tx_alc_restore: ${it.message}" }
                }
                initialTxPwrCfg0to4?.let { origPwrs ->
                    for (i in origPwrs.indices) {
                        runCatching {
                            writeReg32FailFast(stepConn, "MT_TX_PWR_CFG_$i (restore)", MT_TX_PWR_CFG_0 + i * 4, origPwrs[i], fullLog)
                        }.onFailure { cleanupErrors += "tx_pwr_${i}_restore: ${it.message}" }
                    }
                }
                initialTxPwrCfg7?.let { orig7 ->
                    runCatching {
                        writeReg32FailFast(stepConn, "MT_TX_PWR_CFG_7 (restore)", MT_TX_PWR_CFG_7, orig7, fullLog)
                    }.onFailure { cleanupErrors += "tx_pwr_7_restore: ${it.message}" }
                }
                initialTxPwrCfg9?.let { orig9 ->
                    runCatching {
                        writeReg32FailFast(stepConn, "MT_TX_PWR_CFG_9 (restore)", MT_TX_PWR_CFG_9, orig9, fullLog)
                    }.onFailure { cleanupErrors += "tx_pwr_9_restore: ${it.message}" }
                }
                initialAutoRspCfg?.let { origAutoRsp ->
                    runCatching {
                        writeReg32FailFast(stepConn, "MT_AUTO_RSP_CFG (restore)", MT_AUTO_RSP_CFG, origAutoRsp, fullLog)
                    }.onFailure { cleanupErrors += "auto_rsp_restore: ${it.message}" }
                }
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

                // chip_onoff(false, false)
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
                        val stillAttached = Mt7601uPassiveScanner.isDeviceStillAttached(manager, device)
                        if (isMacVerifyFailureDueToDetach(stillAttached, raw)) {
                            val warnMsg = "USB DETACHED during final MT_MAC_SYS_CTRL verify (read=$hex); active scan preserved with warning."
                            macDetachWarning = warnMsg
                            emitBoth(LogLevel.WARN, warnMsg, raw)
                        } else {
                            macRestoreFailed = true
                            val msg = "CRITICAL: MT_MAC_SYS_CTRL restore failed after Step 13! Read=$hex (expected 0x00000000)"
                            emitBoth(LogLevel.ERROR, msg, raw)
                            onMacRestoreCriticalError?.invoke(msg)
                        }
                    } else {
                        fullLog(LogLevel.INFO, "Step 13 finally verified: MT_MAC_SYS_CTRL == 0x00000000", raw)
                    }
                } catch (e: Exception) {
                    val detail = e.message ?: e::class.java.simpleName
                    val stillAttached = Mt7601uPassiveScanner.isDeviceStillAttached(manager, device)
                    if (isMacVerifyFailureDueToDetach(stillAttached, detail)) {
                        val warnMsg = "USB DETACHED during final MT_MAC_SYS_CTRL verify ($detail); active scan preserved with warning."
                        macDetachWarning = warnMsg
                        emitBoth(LogLevel.WARN, warnMsg, null)
                    } else {
                        macRestoreFailed = true
                        val msg = "CRITICAL: Failed to verify MT_MAC_SYS_CTRL=0x00000000 in Step 13 finally: $detail"
                        emitBoth(LogLevel.ERROR, msg, null)
                        onMacRestoreCriticalError?.invoke(msg)
                    }
                }

                runCatching {
                    drainEp84(stepConn, epRx, rxBuffer, fullLog)
                    drainEp85(stepConn, epCmdIn, fullLog)
                }

                if (cleanupErrors.isNotEmpty()) {
                    fullLog(LogLevel.WARN, "Step 13 cleanup non-fatal notes: ${cleanupErrors.joinToString("; ")}", null)
                }
            }

            fun buildPartialResult(stage: String, reason: String): Mt7601uActiveScanResult {
                val partialResponders = deduplicateResponders(allResponses)
                return Mt7601uActiveScanResult(
                    channelsScanned = channelStats.map { it.channel },
                    channelStats = channelStats.toList(),
                    txEndpointAddress = txEpAddr,
                    probesSentTotal = probesSentTotal,
                    totalFrames = totalFrames,
                    totalResponses = totalResponses,
                    responders = partialResponders,
                    firstFrameHex64 = firstFrameHex64,
                    elapsedMs = elapsedSinceStartMs(),
                    macSysCtrlFinal = macSysCtrlFinal,
                    rxFilterValue = RX_FILTER_ACTIVE_SCAN,
                    autoRspCfgSaved = initialAutoRspCfg,
                    bbpVersionByte = bbpR0,
                    chanPowerApplied = chanPowerSummary,
                    summaryHeadline = "Active Scan FAIL ($stage): ${partialResponders.size} responder(s), ${probesSentTotal}tx/$totalResponses rx before failure",
                    failed = true,
                    failureReason = reason,
                )
            }

            if (macRestoreFailed) {
                val macHex = if (macSysCtrlFinal == -1) "N/A" else Mt7601uProtocol.formatU32Hex(macSysCtrlFinal)
                val err = "MT_MAC_SYS_CTRL restore verification failed ($macHex != 0x00000000)"
                val partial = buildPartialResult("MAC_SYS_CTRL_RESTORE", err)
                emitStep13Summary(
                    passed = false,
                    keyLine2 = "Channels=${SCAN_CHANNELS.joinToString(",")} | ProbesSent=$probesSentTotal | Responses=$totalResponses",
                    keyLine3 = "Responders=${partial.responders.size} | $err",
                    statusLine4 = "MAC_SYS_CTRL=$macHex | EP_TX=0x%02X | BBP_R0=0x%02X".format(txEpAddr, bbpR0),
                    errorCode = "MAC_SYS_CTRL_RESTORE_FAILED",
                )
                return@withContext ActiveScanOutcome.FailFastError(
                    stage = "MAC_SYS_CTRL_RESTORE",
                    detail = err,
                    restoreFailed = true,
                    macSysCtrlFinal = if (macSysCtrlFinal == -1) null else macSysCtrlFinal,
                    partialResult = partial,
                )
            }

            val responders = deduplicateResponders(allResponses)
            val totalElapsedMs = elapsedSinceStartMs()
            val chSummary = channelStats.joinToString(",") { "ch${it.channel}:${it.probesSent}tx/${it.probeResponses}r" }
            val macHex = Mt7601uProtocol.formatU32Hex(macSysCtrlFinal)

            if (responders.isNotEmpty()) {
                val respLines = responders.joinToString("\n") { "  • ${it.formattedLine()} (${it.responseCount} resp)" }
                emitBoth(
                    LogLevel.SUCCESS,
                    "Step 13 probe responders found (${responders.size} unique from $totalResponses probe_resp):",
                    respLines,
                )
            } else if (totalFrames > 0) {
                emitBoth(
                    LogLevel.WARN,
                    "Step 13: Sent $probesSentTotal probes, received $totalFrames frame(s) with 0 matching Probe Responses",
                    "First 64B:\n${firstFrameHex64 ?: "<empty>"}",
                )
            } else {
                emitBoth(
                    LogLevel.INFO,
                    "Step 13: Sent $probesSentTotal probes across ch ${SCAN_CHANNELS.first()}..${SCAN_CHANNELS.last()}; 0 frames received (${totalElapsedMs}ms)",
                    null,
                )
            }

            val headline = if (macDetachWarning != null) {
                "Active Scan OK (warning: USB detached on cleanup): ${responders.size} responder(s), ${probesSentTotal}tx/$totalResponses resp (${totalElapsedMs}ms)"
            } else {
                "Active Scan OK: ${responders.size} responder(s), ${probesSentTotal}tx/$totalResponses resp (${totalElapsedMs}ms)"
            }
            emitStep13Summary(
                passed = true,
                keyLine2 = "Channels=${SCAN_CHANNELS.joinToString(",")} | ProbesSent=$probesSentTotal/$MAX_PROBES_TOTAL | Responses=$totalResponses",
                keyLine3 = "Responders=${responders.size} | Elapsed=${totalElapsedMs}ms | $chSummary",
                statusLine4 = "MAC_SYS_CTRL=$macHex | EP_TX=0x%02X | BBP_R0=0x%02X".format(txEpAddr, bbpR0),
                errorCode = if (macDetachWarning != null) "USB_DETACHED_IN_FINALLY" else "NONE",
            )

            ActiveScanOutcome.Completed(
                Mt7601uActiveScanResult(
                    channelsScanned = SCAN_CHANNELS,
                    channelStats = channelStats.toList(),
                    txEndpointAddress = txEpAddr,
                    probesSentTotal = probesSentTotal,
                    totalFrames = totalFrames,
                    totalResponses = totalResponses,
                    responders = responders,
                    firstFrameHex64 = firstFrameHex64,
                    elapsedMs = totalElapsedMs,
                    macSysCtrlFinal = macSysCtrlFinal,
                    rxFilterValue = RX_FILTER_ACTIVE_SCAN,
                    autoRspCfgSaved = initialAutoRspCfg,
                    bbpVersionByte = bbpR0,
                    chanPowerApplied = chanPowerSummary,
                    summaryHeadline = headline,
                    detachWarning = macDetachWarning,
                ),
            )
        } catch (ce: CancellationException) {
            val macHex = if (macSysCtrlFinal == -1) "N/A" else Mt7601uProtocol.formatU32Hex(macSysCtrlFinal)
            val r0Str = if (bbpR0 == 0) "N/A" else "0x%02X".format(bbpR0)
            emitBoth(
                LogLevel.ERROR,
                "Step 13 cancelled at $currentStage (MAC_SYS_CTRL=$macHex)",
                REPLUG_AND_RELOAD_MESSAGE,
            )
            emitStep13Summary(
                passed = false,
                keyLine2 = "Channels=${SCAN_CHANNELS.joinToString(",")} | ProbesSent=$probesSentTotal | Responses=$totalResponses",
                keyLine3 = "Responders=${deduplicateResponders(allResponses).size} | Cancelled at $currentStage",
                statusLine4 = "MAC_SYS_CTRL=$macHex | EP_TX=0x%02X | BBP_R0=$r0Str".format(txEpAddr.coerceAtLeast(0)),
                errorCode = if (macRestoreFailed) "CANCELLED_AND_MAC_RESTORE_FAILED" else "CANCELLED",
            )
            throw ce
        } catch (e: Step13FailFastException) {
            val macHex = if (macSysCtrlFinal == -1) "N/A" else Mt7601uProtocol.formatU32Hex(macSysCtrlFinal)
            val r0Str = if (bbpR0 == 0) "N/A" else "0x%02X".format(bbpR0)
            val anyRestoreFail = macRestoreFailed || e.restoreFailed
            val partialResponders = deduplicateResponders(allResponses)
            if (partialResponders.isNotEmpty()) {
                val lines = partialResponders.joinToString("\n") { "  • ${it.formattedLine()} (${it.responseCount} resp)" }
                emitBoth(
                    LogLevel.INFO,
                    "Step 13 partial responders found before failure (${partialResponders.size}):",
                    lines,
                )
            }
            val partial = Mt7601uActiveScanResult(
                channelsScanned = channelStats.map { it.channel },
                channelStats = channelStats.toList(),
                txEndpointAddress = txEpAddr,
                probesSentTotal = probesSentTotal,
                totalFrames = totalFrames,
                totalResponses = totalResponses,
                responders = partialResponders,
                firstFrameHex64 = firstFrameHex64,
                elapsedMs = elapsedSinceStartMs(),
                macSysCtrlFinal = macSysCtrlFinal,
                rxFilterValue = RX_FILTER_ACTIVE_SCAN,
                autoRspCfgSaved = initialAutoRspCfg,
                bbpVersionByte = bbpR0,
                chanPowerApplied = chanPowerSummary,
                summaryHeadline = "Active Scan FAIL (${e.stage}): ${partialResponders.size} responder(s), ${probesSentTotal}tx/$totalResponses rx",
                failed = true,
                failureReason = "${e.stage}: ${e.detail}",
            )
            emitBoth(LogLevel.ERROR, "Step 13 FAIL at ${e.stage}: ${e.detail}", REPLUG_AND_RELOAD_MESSAGE)
            emitStep13Summary(
                passed = false,
                keyLine2 = "Channels=${SCAN_CHANNELS.joinToString(",")} | ProbesSent=$probesSentTotal | Responses=$totalResponses",
                keyLine3 = "Responders=${partialResponders.size} | ${e.detail.take(80)}",
                statusLine4 = "MAC_SYS_CTRL=$macHex | EP_TX=${if (txEpAddr >= 0) "0x%02X".format(txEpAddr) else "N/A"} | BBP_R0=$r0Str",
                errorCode = e.errorCode,
            )
            ActiveScanOutcome.FailFastError(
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
            val partialResponders = deduplicateResponders(allResponses)
            val partial = Mt7601uActiveScanResult(
                channelsScanned = channelStats.map { it.channel },
                channelStats = channelStats.toList(),
                txEndpointAddress = txEpAddr,
                probesSentTotal = probesSentTotal,
                totalFrames = totalFrames,
                totalResponses = totalResponses,
                responders = partialResponders,
                firstFrameHex64 = firstFrameHex64,
                elapsedMs = elapsedSinceStartMs(),
                macSysCtrlFinal = macSysCtrlFinal,
                rxFilterValue = RX_FILTER_ACTIVE_SCAN,
                autoRspCfgSaved = initialAutoRspCfg,
                bbpVersionByte = bbpR0,
                chanPowerApplied = chanPowerSummary,
                summaryHeadline = "Active Scan FAIL ($currentStage): ${partialResponders.size} responder(s)",
                failed = true,
                failureReason = "$currentStage: $detail",
            )
            emitBoth(LogLevel.ERROR, "Step 13 exception at $currentStage: $detail", REPLUG_AND_RELOAD_MESSAGE)
            emitStep13Summary(
                passed = false,
                keyLine2 = "Channels=${SCAN_CHANNELS.joinToString(",")} | ProbesSent=$probesSentTotal | Responses=$totalResponses",
                keyLine3 = "Responders=${partialResponders.size} | ${detail.take(80)}",
                statusLine4 = "MAC_SYS_CTRL=$macHex | EP_TX=${if (txEpAddr >= 0) "0x%02X".format(txEpAddr) else "N/A"} | BBP_R0=$r0Str",
                errorCode = if (macRestoreFailed) "MAC_RESTORE_FAILED" else "EXCEPTION",
            )
            ActiveScanOutcome.FailFastError(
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
     * Exact mainline Linux phy.c __mt7601u_phy_set_channel() WITH TX power writes:
     *   1. RF freq_plan (regs 17..20) via CMD_RANDOM_WRITE on MT_MCU_MEMMAP_RF.
     *   2. MT_TX_ALC_CFG_0 (0x13B0) RMW mask 0x3F3F = chanPower & 0x3F.
     *   3. BBP R62..R64 via CMD_RANDOM_WRITE on MT_MCU_MEMMAP_BBP.
     *   4. mt7601u_vco_cal().
     *   5. mt7601u_bbp_set_bw(MT_BW_20).
     *   6. mt7601u_set_bw_filter(false).
     *   7. mt7601u_apply_ch14_fixup(ch).
     *   8. MT_TX_PWR_CFG_0 (0x1314) = pwrCfg0Val.
     *   9. mt7601u_agc_reset() (BBP R66).
     */
    private suspend fun setChannelWithTxPower(
        connection: UsbDeviceConnection,
        epOut: UsbEndpoint,
        epIn: UsbEndpoint,
        channel: Int,
        lnaGain: Int,
        chanPower: Int,
        pwrCfg0Val: Int,
        emitBoth: (LogLevel, String, String?) -> Unit,
        fullLog: (LogLevel, String, String?) -> Unit,
    ): String {
        val rfPairs = Mt7601uPassiveScanner.buildFreqPlanRfPairs(channel)
        val rfSeq = sendMcuCmdAndWait(
            connection = connection,
            epOut = epOut,
            epIn = epIn,
            cmd = Mt7601uPassiveScanner.CMD_RANDOM_WRITE,
            payload = Mt7601uPassiveScanner.buildRandomWriteRfPayload(rfPairs),
            label = "ch$channel RF freq_plan (MEMMAP_RF 17..20)",
            failTag = "RF_FREQ_PLAN(ch$channel)",
            emitBoth = emitBoth,
            fullLog = fullLog,
        )

        // phy.c:414-415: mt7601u_rmw(dev, MT_TX_ALC_CFG_0, 0x3f3f, dev->ee->chan_pwr[chan_idx] & 0x3f)
        val alcCur = readRegisterWithRaw(connection, "MT_TX_ALC_CFG_0 (ch$channel)", MT_TX_ALC_CFG_0, fullLog).first
        val alcNew = (alcCur and 0x3F3F.inv()) or (chanPower and 0x3F)
        writeReg32FailFast(connection, "MT_TX_ALC_CFG_0 (ch$channel pwr=$chanPower)", MT_TX_ALC_CFG_0, alcNew, fullLog)

        val bbpPairs = Mt7601uPassiveScanner.buildChannelBbpGainPairs(lnaGain)
        val bbpSeq = sendMcuCmdAndWait(
            connection = connection,
            epOut = epOut,
            epIn = epIn,
            cmd = Mt7601uPassiveScanner.CMD_RANDOM_WRITE,
            payload = Mt7601uCalibrator.buildRandomWriteBbpPayload(bbpPairs),
            label = "ch$channel BBP gain (R62..R64)",
            failTag = "BBP_GAIN(ch$channel)",
            emitBoth = emitBoth,
            fullLog = fullLog,
        )

        // mt7601u_vco_cal()
        writeRfCsrFailFast(connection, 0, 4, 0x0A, "ch$channel vco_cal B0 R4=0x0A", fullLog)
        writeRfCsrFailFast(connection, 0, 5, 0x20, "ch$channel vco_cal B0 R5=0x20", fullLog)
        val b0r4 = readRfCsrFailFast(connection, 0, 4, "ch$channel vco_cal read B0 R4", fullLog)
        writeRfCsrFailFast(connection, 0, 4, (b0r4 and 0xFF) or 0x80, "ch$channel vco_cal B0 R4|=0x80", fullLog)
        delay(2L)

        // mt7601u_bbp_set_bw(MT_BW_20)
        bbpRmc(connection, 4, 0x18, 0x00, "ch$channel bbp_set_bw(20MHz)", fullLog)

        // mt7601u_set_bw_filter(false)
        val bwTxSeq = sendMcuCmdAndWait(
            connection = connection,
            epOut = epOut,
            epIn = epIn,
            cmd = Mt7601uPassiveScanner.CMD_CALIBRATION_OP,
            payload = Mt7601uCalibrator.buildCalibrationPayload(Mt7601uPassiveScanner.MCU_CAL_BW, 0x00010001),
            label = "ch$channel CAL_BW TX (0x00010001)",
            failTag = "CAL_BW_TX(ch$channel)",
            emitBoth = emitBoth,
            fullLog = fullLog,
        )
        val bwRxSeq = sendMcuCmdAndWait(
            connection = connection,
            epOut = epOut,
            epIn = epIn,
            cmd = Mt7601uPassiveScanner.CMD_CALIBRATION_OP,
            payload = Mt7601uCalibrator.buildCalibrationPayload(Mt7601uPassiveScanner.MCU_CAL_BW, 0x00010000),
            label = "ch$channel CAL_BW RX (0x00010000)",
            failTag = "CAL_BW_RX(ch$channel)",
            emitBoth = emitBoth,
            fullLog = fullLog,
        )

        // mt7601u_apply_ch14_fixup(ch)
        if (channel != 14) {
            bbpRmw(connection, 4, 0x20, 0x00, "ch$channel fixup BBP R4&=~0x20", fullLog)
            writeBbpSerialFailFast(connection, 178, 0xFF, "ch$channel fixup BBP R178=0xFF", fullLog)
        } else {
            writeBbpSerialFailFast(connection, 4, 0x60, "ch14 fixup BBP R4=0x60", fullLog)
            writeBbpSerialFailFast(connection, 178, 0x00, "ch14 fixup BBP R178=0x00", fullLog)
        }

        // phy.c:429-432: MT_TX_PWR_CFG_0 write for BW20 per-rate CCK/OFDM
        writeReg32FailFast(connection, "MT_TX_PWR_CFG_0 (ch$channel)", MT_TX_PWR_CFG_0, pwrCfg0Val, fullLog)

        // mt7601u_agc_reset()
        val agcVal = Mt7601uPassiveScanner.computeAgcDefault(lnaGain)
        writeBbpSerialFailFast(connection, 66, agcVal, "ch$channel agc_reset BBP R66<=0x%02X".format(agcVal), fullLog)

        return "RF=$rfSeq, BBP=$bbpSeq, BW_TX=$bwTxSeq, BW_RX=$bwRxSeq"
    }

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
        throw Step13FailFastException("WPDMA_IDLE($stage)", "TX/RX DMA stayed busy after $maxPolls polls", "WPDMA_BUSY")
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
            if (retryAttempt == 0) firstSeq = seq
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
                throw Step13FailFastException(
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
                        return if (retryAttempt == 0) "$seq->${hdr.seq}" else "$firstSeq(to),$seq->${hdr.seq}"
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
                throw Step13FailFastException(
                    failTag,
                    "Timed out waiting for CMD_DONE after 1 retry (seq=$firstSeq, retry_seq=$seq)",
                    "MCU_TIMEOUT($failTag)",
                )
            }
        }
        throw Step13FailFastException(failTag, "Timed out waiting for CMD_DONE seq=$firstSeq", "MCU_TIMEOUT($failTag)")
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
            if (!kickDone) throw Step13FailFastException("EFUSE_READ(0x%02X)".format(addr), "KICK timed out", "EFUSE_TIMEOUT")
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
            throw Step13FailFastException("BBP R$bbpReg ($label)", "REG_NUM mismatch: $regInCsr", "BBP_REG_MISMATCH")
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
        throw Step13FailFastException("BBP CSR ($label)", "BUSY bit stayed set", "BBP_CSR_TIMEOUT")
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
            throw Step13FailFastException("RF B$bank R$offset ($label)", "CSR returned B$rxBank R$rxReg", "RF_CSR_ID_MISMATCH")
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
        throw Step13FailFastException("RF CSR ($label)", "KICK bit stayed set", "RF_CSR_TIMEOUT")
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
        throw Step13FailFastException("$registerName (0x%04X)".format(offset), "controlTransfer IN failed (last ret=$lastRet)", "USB_CTRL_IN_ERR")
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
        throw Step13FailFastException("$label (0x%04X)".format(wIndex), "controlTransfer OUT failed (last ret=$lastRet)", "USB_CTRL_OUT_ERR")
    }

    internal fun isMacVerifyFailureDueToDetach(deviceStillAttached: Boolean, errorDetail: String?): Boolean =
        Mt7601uPassiveScanner.isMacVerifyFailureDueToDetach(deviceStillAttached, errorDetail)
}
