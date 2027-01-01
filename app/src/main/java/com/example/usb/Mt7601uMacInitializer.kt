package com.example.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.hardware.usb.UsbRequest
import java.nio.ByteBuffer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Step 6: MT7601U MAC initialization (MAC part only).
 * Follows Linux kernel drivers/net/wireless/mediatek/mt7601u/{init.c, initvals.h, mac.c, dma.c, regs.h}.
 *
 * Scope restrictions:
 * - Programs MAC address (MT_MAC_ADDR_DW0 / DW1) from EEPROM.
 * - Writes MAC register init tables (mac_common_vals + mac_chip_vals + MT_AUX_CLK_CFG) with write+delay+read-back.
 * - Configures USB RX DMA (MT_USB_DMA_CFG) and verifies/prepares bulk IN endpoint 0x84 (MT_EP_IN_PKT_RX).
 * - Does NOT touch PHY, BBP, RF, channel, scan, or any WiFi frames, and leaves ENABLE_RX / ENABLE_TX = 0.
 */
object Mt7601uMacInitializer {

    // Endpoints & RX URB buffer size (usb.h / mt7601u.h / dma.c)
    const val MT_EP_IN_PKT_RX_ADDR = 0x84
    const val MT_RX_URB_SIZE = 4096 // PAGE_SIZE (MT_RX_ORDER = 0)
    const val REG_WRITE_DELAY_MS = 2L

    // MAC & USB DMA registers (regs.h)
    const val MT_WPDMA_GLO_CFG = 0x0208
    const val MT_WPDMA_GLO_CFG_TX_DMA_BUSY = 1 shl 1
    const val MT_WPDMA_GLO_CFG_RX_DMA_BUSY = 1 shl 3

    const val MT_USB_DMA_CFG_RX_DROP_OR_PAD = 1 shl 18  // BIT(18) = 0x00040000
    const val MT_USB_DMA_CFG_RX_BULK_AGG_EN = 1 shl 21  // BIT(21) = 0x00200000

    const val MT_TSO_CTRL = 0x0250
    const val MT_HEADER_TRANS_CTRL_REG = 0x0260
    const val MT_BCN_OFFSET_BASE = 0x041C
    fun mtBcnOffset(n: Int): Int = MT_BCN_OFFSET_BASE + (n shl 2)

    const val MT_FCE_PARAMETERS = 0x0804
    const val MT_FCE_CSO = 0x0808
    const val MT_PAUSE_ENABLE_CONTROL1 = 0x0A38

    const val MT_MAC_SYS_CTRL = 0x1004
    const val MT_MAC_SYS_CTRL_ENABLE_TX = 1 shl 2
    const val MT_MAC_SYS_CTRL_ENABLE_RX = 1 shl 3
    const val MT_MAC_ADDR_DW0 = 0x1008
    const val MT_MAC_ADDR_DW1 = 0x100C
    const val MT_MAC_ADDR_DW1_U2ME_MASK = 0x00FF0000 // GENMASK(23, 16)
    const val MT_MAX_LEN_CFG = 0x1018

    const val MT_XIFS_TIME_CFG = 0x1100
    const val MT_BKOFF_SLOT_CFG = 0x1104
    const val MT_PWR_PIN_CFG = 0x1204
    const val MT_AUX_CLK_CFG = 0x120C

    const val MT_TX_SW_CFG0 = 0x1330
    const val MT_TX_SW_CFG1 = 0x1334
    const val MT_TX_SW_CFG2 = 0x1338
    const val MT_TXOP_CTRL_CFG = 0x1340
    const val MT_TX_RTS_CFG = 0x1344
    const val MT_TX_TIMEOUT_CFG = 0x1348
    const val MT_TX_RETRY_CFG = 0x134C
    const val MT_TX_LINK_CFG = 0x1350
    const val MT_CCK_PROT_CFG = 0x1364
    const val MT_OFDM_PROT_CFG = 0x1368
    const val MT_MM20_PROT_CFG = 0x136C
    const val MT_MM40_PROT_CFG = 0x1370
    const val MT_GF20_PROT_CFG = 0x1374
    const val MT_GF40_PROT_CFG = 0x1378
    const val MT_EXP_ACK_TIME = 0x1380
    const val MT_TX0_RF_GAIN_CORR = 0x13A0
    const val MT_TX0_RF_GAIN_ATTEN = 0x13A8
    const val MT_TX0_BB_GAIN_ATTEN = 0x13C0
    const val MT_TX_ALC_VGA3 = 0x13C8

    const val MT_RX_FILTR_CFG = 0x1400
    const val MT_AUTO_RSP_CFG = 0x1404
    const val MT_LEGACY_BASIC_RATE = 0x1408
    const val MT_HT_BASIC_RATE = 0x140C

    const val MT_PN_PAD_MODE = 0x150C
    const val MT_TXOP_HLDR_ET = 0x1608

    const val REPLUG_AND_RELOAD_MESSAGE =
        "Unplug and replug the dongle, then run Step 1 and Step 3 again."

    data class MacRegEntry(
        val name: String,
        val offset: Int,
        val value: Int,
        val sourceGroup: String,
    )

    /**
     * Exact MAC initialization register tables from Linux drivers/net/wireless/mediatek/mt7601u/initvals.h
     * (`mac_common_vals` + `mac_chip_vals`) plus `MT_AUX_CLK_CFG = 0` from `mt7601u_init_hardware` (`init.c`).
     */
    val MAC_COMMON_VALS: List<MacRegEntry> = listOf(
        MacRegEntry("MT_LEGACY_BASIC_RATE", MT_LEGACY_BASIC_RATE, 0x0000013F, "mac_common_vals"),
        MacRegEntry("MT_HT_BASIC_RATE", MT_HT_BASIC_RATE, 0x00008003, "mac_common_vals"),
        MacRegEntry("MT_MAC_SYS_CTRL", MT_MAC_SYS_CTRL, 0x00000000, "mac_common_vals"),
        MacRegEntry("MT_RX_FILTR_CFG", MT_RX_FILTR_CFG, 0x00017F97, "mac_common_vals"),
        MacRegEntry("MT_BKOFF_SLOT_CFG", MT_BKOFF_SLOT_CFG, 0x00000209, "mac_common_vals"),
        MacRegEntry("MT_TX_SW_CFG0", MT_TX_SW_CFG0, 0x00000000, "mac_common_vals"),
        MacRegEntry("MT_TX_SW_CFG1", MT_TX_SW_CFG1, 0x00080606, "mac_common_vals"),
        MacRegEntry("MT_TX_SW_CFG2", MT_TX_SW_CFG2, 0x00000000, "mac_common_vals"),
        MacRegEntry("MT_TXOP_CTRL_CFG", MT_TXOP_CTRL_CFG, 0x0000583F, "mac_common_vals"),
        MacRegEntry("MT_TX_RTS_CFG", MT_TX_RTS_CFG, 0x00092B20, "mac_common_vals"),
        MacRegEntry("MT_TX_LINK_CFG", MT_TX_LINK_CFG, 0x00001020, "mac_common_vals"),
        MacRegEntry("MT_TX_TIMEOUT_CFG", MT_TX_TIMEOUT_CFG, 0x000A2090, "mac_common_vals"),
        MacRegEntry("MT_MAX_LEN_CFG", MT_MAX_LEN_CFG, 0x00003FFF, "mac_common_vals"),
        MacRegEntry("MT_TX_RETRY_CFG", MT_TX_RETRY_CFG, 0x47D01F0F, "mac_common_vals"),
        MacRegEntry("MT_AUTO_RSP_CFG", MT_AUTO_RSP_CFG, 0x00000013, "mac_common_vals"),
        MacRegEntry("MT_CCK_PROT_CFG", MT_CCK_PROT_CFG, 0x05740003, "mac_common_vals"),
        MacRegEntry("MT_OFDM_PROT_CFG", MT_OFDM_PROT_CFG, 0x05740003, "mac_common_vals"),
        MacRegEntry("MT_GF20_PROT_CFG", MT_GF20_PROT_CFG, 0x01744004, "mac_common_vals"),
        MacRegEntry("MT_MM20_PROT_CFG", MT_MM20_PROT_CFG, 0x01744004, "mac_common_vals"),
        MacRegEntry("MT_MM40_PROT_CFG", MT_MM40_PROT_CFG, 0x03F44084, "mac_common_vals"),
        MacRegEntry("MT_EXP_ACK_TIME", MT_EXP_ACK_TIME, 0x002400CA, "mac_common_vals"),
        MacRegEntry("MT_TXOP_HLDR_ET", MT_TXOP_HLDR_ET, 0x00000002, "mac_common_vals"),
        MacRegEntry("MT_XIFS_TIME_CFG", MT_XIFS_TIME_CFG, 0x33A41010, "mac_common_vals"),
        MacRegEntry("MT_PWR_PIN_CFG", MT_PWR_PIN_CFG, 0x00000000, "mac_common_vals"),
        MacRegEntry("MT_PN_PAD_MODE", MT_PN_PAD_MODE, 0x00000001, "mac_common_vals"),
    )

    val MAC_CHIP_VALS: List<MacRegEntry> = listOf(
        MacRegEntry("MT_TSO_CTRL", MT_TSO_CTRL, 0x00006050, "mac_chip_vals"),
        MacRegEntry("MT_BCN_OFFSET(0)", mtBcnOffset(0), 0x18100800, "mac_chip_vals"),
        MacRegEntry("MT_BCN_OFFSET(1)", mtBcnOffset(1), 0x38302820, "mac_chip_vals"),
        MacRegEntry("MT_PBF_SYS_CTRL", Mt7601uProtocol.MT_PBF_SYS_CTRL, 0x00080C00, "mac_chip_vals"),
        MacRegEntry("MT_PBF_CFG", Mt7601uProtocol.MT_PBF_CFG, 0x7F723C1F, "mac_chip_vals"),
        MacRegEntry("MT_FCE_PSE_CTRL", Mt7601uProtocol.MT_FCE_PSE_CTRL, 0x00000001, "mac_chip_vals"),
        MacRegEntry("MT_PAUSE_ENABLE_CONTROL1", MT_PAUSE_ENABLE_CONTROL1, 0x00000000, "mac_chip_vals"),
        MacRegEntry("MT_TX0_RF_GAIN_CORR", MT_TX0_RF_GAIN_CORR, 0x003B0005, "mac_chip_vals"),
        MacRegEntry("MT_TX0_RF_GAIN_ATTEN", MT_TX0_RF_GAIN_ATTEN, 0x00006900, "mac_chip_vals"),
        MacRegEntry("MT_TX0_BB_GAIN_ATTEN", MT_TX0_BB_GAIN_ATTEN, 0x00000400, "mac_chip_vals"),
        MacRegEntry("MT_TX_ALC_VGA3", MT_TX_ALC_VGA3, 0x00060006, "mac_chip_vals"),
        MacRegEntry("MT_TX_SW_CFG0", MT_TX_SW_CFG0, 0x00000402, "mac_chip_vals"),
        MacRegEntry("MT_TX_SW_CFG1", MT_TX_SW_CFG1, 0x00000000, "mac_chip_vals"),
        MacRegEntry("MT_TX_SW_CFG2", MT_TX_SW_CFG2, 0x00000000, "mac_chip_vals"),
        MacRegEntry("MT_HEADER_TRANS_CTRL_REG", MT_HEADER_TRANS_CTRL_REG, 0x00000000, "mac_chip_vals"),
        MacRegEntry("MT_FCE_CSO", MT_FCE_CSO, 0x0000030F, "mac_chip_vals"),
        MacRegEntry("MT_FCE_PARAMETERS", MT_FCE_PARAMETERS, 0x00256F0F, "mac_chip_vals"),
    )

    val MAC_INIT_TABLE: List<MacRegEntry> = MAC_COMMON_VALS + MAC_CHIP_VALS + listOf(
        MacRegEntry("MT_AUX_CLK_CFG", MT_AUX_CLK_CFG, 0x00000000, "init.c"),
    )

    fun isValidUnicastMac(mac: ByteArray): Boolean {
        if (mac.size != 6) return false
        val b0 = mac[0].toInt() and 0xFF
        val isMulticast = (b0 and 0x01) != 0
        val allZero = mac.all { it == 0.toByte() }
        val allFf = mac.all { (it.toInt() and 0xFF) == 0xFF }
        return !isMulticast && !allZero && !allFf
    }

    fun sanitizeOrFallbackMac(rawMac: ByteArray): Pair<ByteArray, Boolean> {
        require(rawMac.size == 6) { "MAC must be 6 bytes, got ${rawMac.size}" }
        if (isValidUnicastMac(rawMac)) return rawMac.copyOf() to true
        val fallback = rawMac.copyOf()
        fallback[0] = ((fallback[0].toInt() and 0xFE) or 0x02).toByte()
        if (fallback.all { it == 0.toByte() || (it.toInt() and 0xFF) == 0xFF }) {
            fallback[0] = 0x02
            fallback[1] = 0x76
            fallback[2] = 0x01
            fallback[3] = 0x00
            fallback[4] = 0x00
            fallback[5] = 0x01
        }
        return fallback to false
    }

    /**
     * `mt7601u_set_macaddr`:
     *   DW0 = get_unaligned_le32(mac)
     *   DW1 = get_unaligned_le16(mac + 4) | FIELD_PREP(MT_MAC_ADDR_DW1_U2ME_MASK, 0xff)
     */
    fun buildMacAddrDw0(mac: ByteArray): Int {
        require(mac.size >= 4) { "Expected at least 4 MAC bytes" }
        return Mt7601uProtocol.decodeLe32(mac, 0)
    }

    fun buildMacAddrDw1(mac: ByteArray): Int {
        require(mac.size >= 6) { "Expected 6 MAC bytes" }
        return Mt7601uProtocol.decodeLe16(mac, 4) or MT_MAC_ADDR_DW1_U2ME_MASK
    }

    /**
     * Computes `MT_USB_DMA_CFG` for RX setup matching `mt7601u/init.c`:
     * enables `RX_BULK_EN | TX_BULK_EN`, disables `RX_BULK_AGG_EN` (receive one frame per URB),
     * and clears `RX_DROP_OR_PAD`.
     */
    fun buildUsbRxDmaConfigValue(currentValue: Int): Int {
        return (currentValue or
            Mt7601uProtocol.MT_USB_DMA_CFG_RX_BULK_EN or
            Mt7601uProtocol.MT_USB_DMA_CFG_TX_BULK_EN) and
            (MT_USB_DMA_CFG_RX_BULK_AGG_EN or MT_USB_DMA_CFG_RX_DROP_OR_PAD).inv()
    }

    fun formatMacBytes(mac: ByteArray): String =
        mac.joinToString(":") { "%02X".format(it.toInt() and 0xFF) }

    private class MacInitFailFastException(
        val stepOrRegister: String,
        val detail: String,
    ) : Exception("$stepOrRegister: $detail")

    sealed interface MacInitOutcome {
        data class Completed(
            val result: Mt7601uMacInitResult,
            val eepromLoaded: Mt7601uEepromResult,
        ) : MacInitOutcome

        data class FirmwareNotRunning(val comReg0Value: Int?) : MacInitOutcome

        data class FailFastError(
            val stepOrRegister: String,
            val detail: String,
            val message: String = REPLUG_AND_RELOAD_MESSAGE,
        ) : MacInitOutcome
    }

    suspend fun initMac(
        manager: UsbManager,
        device: UsbDevice,
        cachedEeprom: Mt7601uEepromResult?,
        log: (LogLevel, String, String?) -> Unit,
    ): MacInitOutcome = withContext(Dispatchers.IO) {
        var connection: UsbDeviceConnection? = null
        var claimedInterface: UsbInterface? = null

        try {
            if (device.interfaceCount == 0) {
                return@withContext MacInitOutcome.FailFastError(
                    stepOrRegister = "USB interface check",
                    detail = "148F:7601 reports 0 USB interfaces",
                )
            }

            val intf0 = device.getInterface(0)
            val epRx = findPktRxInEndpoint(intf0)
            if (epRx == null) {
                val msg = "Missing bulk IN receive endpoint (0x84 / MT_EP_IN_PKT_RX) on interface 0"
                log(LogLevel.ERROR, msg, REPLUG_AND_RELOAD_MESSAGE)
                return@withContext MacInitOutcome.FailFastError(
                    stepOrRegister = "EP 0x84 lookup",
                    detail = msg,
                )
            }

            log(
                LogLevel.STEP,
                "Step 6.1: Opening 148F:7601 & claiming interface 0 (force=true)...",
                "EP_RX=0x%02X (type=BULK IN, maxPkt=${epRx.maxPacketSize}B) | fail-fast active".format(epRx.address),
            )

            connection = manager.openDevice(device)
            if (connection == null) {
                return@withContext MacInitOutcome.FailFastError(
                    stepOrRegister = "openDevice()",
                    detail = "openDevice() returned null",
                )
            }
            val claimed = connection.claimInterface(intf0, true)
            log(LogLevel.INFO, "claimInterface(0, force=true) -> $claimed", null)
            if (!claimed) {
                return@withContext MacInitOutcome.FailFastError(
                    stepOrRegister = "claimInterface(0, force=true)",
                    detail = "Returned false",
                )
            }
            claimedInterface = intf0

            // Step 6.2: Verify COM_REG0 == 1
            log(
                LogLevel.STEP,
                "Step 6.2: Verifying firmware running (MT_MCU_COM_REG0 == 0x00000001)...",
                null,
            )
            val comReg0 = readRegisterFailFast(
                connection = connection,
                registerName = "MT_MCU_COM_REG0",
                offset = Mt7601uProtocol.MT_MCU_COM_REG0,
                log = log,
            )
            if (comReg0 != 1) {
                log(
                    LogLevel.WARN,
                    "MT_MCU_COM_REG0 = ${Mt7601uProtocol.formatU32Hex(comReg0)} (!= 1) — firmware not running",
                    "Run Step 3 (Upload firmware) before Step 6.",
                )
                return@withContext MacInitOutcome.FirmwareNotRunning(comReg0)
            }
            log(LogLevel.SUCCESS, "Firmware confirmed running: MT_MCU_COM_REG0 = 0x00000001", null)

            // Step 6.3: Minimal power-on / ASIC / WPDMA checks before MAC init
            log(
                LogLevel.STEP,
                "Step 6.3: ASIC, power-on & DMA idle verification (no BBP/PHY/RF touched)...",
                null,
            )
            val asicVer = readRegisterFailFast(
                connection = connection,
                registerName = "MT_ASIC_VERSION",
                offset = Mt7601uProtocol.MT_ASIC_VERSION,
                log = log,
            )
            val macCsr0 = readRegisterFailFast(
                connection = connection,
                registerName = "MT_MAC_CSR0",
                offset = Mt7601uProtocol.MT_MAC_CSR0,
                log = log,
            )
            if (macCsr0 == 0 || macCsr0 == -1) {
                throw MacInitFailFastException(
                    "MT_MAC_CSR0 (0x1000)",
                    "Not ready (${Mt7601uProtocol.formatU32Hex(macCsr0)}, ASIC=${Mt7601uProtocol.formatU32Hex(asicVer)})",
                )
            }

            val funCtrl = readRegisterFailFast(
                connection = connection,
                registerName = "MT_WLAN_FUN_CTRL",
                offset = Mt7601uProtocol.MT_WLAN_FUN_CTRL,
                log = log,
            )
            val neededWlanBits = Mt7601uProtocol.MT_WLAN_FUN_CTRL_WLAN_EN or
                Mt7601uProtocol.MT_WLAN_FUN_CTRL_WLAN_CLK_EN
            if ((funCtrl and neededWlanBits) != neededWlanBits) {
                writeReg32FailFast(
                    connection = connection,
                    registerName = "MT_WLAN_FUN_CTRL (+WLAN_EN|CLK_EN)",
                    offset = Mt7601uProtocol.MT_WLAN_FUN_CTRL,
                    value = funCtrl or neededWlanBits,
                    log = log,
                )
                delay(1)
            } else {
                log(
                    LogLevel.INFO,
                    "MT_WLAN_FUN_CTRL already has WLAN_EN | WLAN_CLK_EN (${Mt7601uProtocol.formatU32Hex(funCtrl)})",
                    null,
                )
            }

            var xtalPllReady = false
            for (poll in 1..100) {
                val cmbCtrl = readRegisterFailFast(
                    connection = connection,
                    registerName = "MT_CMB_CTRL (poll #$poll)",
                    offset = Mt7601uProtocol.MT_CMB_CTRL,
                    log = log,
                    logSuccess = poll == 1,
                )
                if ((cmbCtrl and Mt7601uProtocol.MT_CMB_CTRL_XTAL_RDY) != 0 &&
                    (cmbCtrl and Mt7601uProtocol.MT_CMB_CTRL_PLL_LD) != 0
                ) {
                    log(
                        LogLevel.INFO,
                        "MT_CMB_CTRL (0x0020) = ${Mt7601uProtocol.formatU32Hex(cmbCtrl)} -> XTAL_RDY & PLL_LD ready (poll #$poll)",
                        null,
                    )
                    xtalPllReady = true
                    break
                }
                delay(1)
            }
            if (!xtalPllReady) {
                log(LogLevel.WARN, "MT_CMB_CTRL XTAL_RDY|PLL_LD not set after 100 polls (continuing)", null)
            }

            waitWpdmaIdleFailFast(connection = connection, log = log)

            // Step 6.4: Obtain EEPROM (reuse Step 4 result if already cached, else read via eFuse identically)
            val eeprom = if (cachedEeprom != null &&
                cachedEeprom.rawBytes.size >= Mt7601uEepromReader.MT7601U_EEPROM_SIZE
            ) {
                log(
                    LogLevel.STEP,
                    "Step 6.4: Reusing Step 4 EEPROM data (MAC=${cachedEeprom.macAddress}, ver=0x%02X)".format(
                        cachedEeprom.eepromVersion,
                    ),
                    null,
                )
                cachedEeprom
            } else {
                log(
                    LogLevel.STEP,
                    "Step 6.4: Reading 256B EEPROM via eFuse (same as Step 4)...",
                    null,
                )
                readEepromInternalFailFast(connection = connection, log = log)
            }

            // Step 6.5: Program MAC address (mac.c: mt7601u_set_macaddr)
            val rawMac = eeprom.rawBytes.copyOfRange(
                Mt7601uEepromReader.MT_EE_MAC_ADDR,
                Mt7601uEepromReader.MT_EE_MAC_ADDR + 6,
            )
            val (factoryMac, macWasValid) = sanitizeOrFallbackMac(rawMac)
            val factoryMacString = formatMacBytes(factoryMac)
            if (!macWasValid) {
                log(
                    LogLevel.WARN,
                    "EEPROM MAC ${formatMacBytes(rawMac)} is invalid/multicast — using fallback unicast MAC $factoryMacString",
                    null,
                )
            }
            val (effectiveMac, isRandomisedOverride) = DongleMacManager.resolveEffectiveMac(factoryMac)
            val macString = formatMacBytes(effectiveMac)

            log(
                LogLevel.STEP,
                if (isRandomisedOverride) {
                    "Step 6.5: Programming randomised dongle MAC $macString (factory=$factoryMacString) into MT_MAC_ADDR_DW0 / DW1..."
                } else {
                    "Step 6.5: Programming factory MAC address $macString (MT_MAC_ADDR_DW0 / DW1)..."
                },
                null,
            )
            var registersWritten = 0
            val mismatches = mutableListOf<Mt7601uMacRegMismatch>()

            val dw0Val = buildMacAddrDw0(effectiveMac)
            val dw1Val = buildMacAddrDw1(effectiveMac)
            registersWritten += writeVerifyRegisterFailFast(
                connection = connection,
                name = "MT_MAC_ADDR_DW0",
                offset = MT_MAC_ADDR_DW0,
                value = dw0Val,
                mismatches = mismatches,
                log = log,
            )
            registersWritten += writeVerifyRegisterFailFast(
                connection = connection,
                name = "MT_MAC_ADDR_DW1",
                offset = MT_MAC_ADDR_DW1,
                value = dw1Val,
                mismatches = mismatches,
                log = log,
            )

            // Step 6.6: Write Linux mac_reg init tables (mac_common_vals + mac_chip_vals + MT_AUX_CLK_CFG)
            log(
                LogLevel.STEP,
                "Step 6.6: Writing Linux mt7601u MAC init table (${MAC_INIT_TABLE.size} registers: mac_common_vals=${MAC_COMMON_VALS.size}, mac_chip_vals=${MAC_CHIP_VALS.size}, init.c=1)...",
                "Every register write includes ${REG_WRITE_DELAY_MS}ms delay and read-back verification.",
            )
            for ((index, entry) in MAC_INIT_TABLE.withIndex()) {
                log(
                    LogLevel.INFO,
                    "[%02d/%02d] (%s) %s (0x%04X) <= %s".format(
                        index + 1,
                        MAC_INIT_TABLE.size,
                        entry.sourceGroup,
                        entry.name,
                        entry.offset,
                        Mt7601uProtocol.formatU32Hex(entry.value),
                    ),
                    null,
                )
                registersWritten += writeVerifyRegisterFailFast(
                    connection = connection,
                    name = entry.name,
                    offset = entry.offset,
                    value = entry.value,
                    mismatches = mismatches,
                    log = log,
                )
            }

            // Step 6.7: Set up bulk IN receive endpoint (0x84) & USB RX DMA without enabling RX/radio
            log(
                LogLevel.STEP,
                "Step 6.7: Preparing bulk IN endpoint 0x%02X (MT_EP_IN_PKT_RX) & USB RX DMA (RX/radio stay OFF)...".format(
                    epRx.address,
                ),
                null,
            )
            val usbDmaInitial = readRegisterFailFast(
                connection = connection,
                registerName = "MT_USB_DMA_CFG (before RX prep)",
                offset = Mt7601uProtocol.MT_USB_DMA_CFG,
                log = log,
            )

            // Pulse MT_USB_DMA_CFG_RX_DROP_OR_PAD per init.c
            val dmaCfgDropSet = usbDmaInitial or MT_USB_DMA_CFG_RX_DROP_OR_PAD
            writeReg32FailFast(
                connection = connection,
                registerName = "MT_USB_DMA_CFG (+RX_DROP_OR_PAD)",
                offset = Mt7601uProtocol.MT_USB_DMA_CFG,
                value = dmaCfgDropSet,
                log = log,
            )
            registersWritten++
            delay(REG_WRITE_DELAY_MS)

            val dmaCfgFinalTarget = buildUsbRxDmaConfigValue(usbDmaInitial)
            registersWritten += writeVerifyRegisterFailFast(
                connection = connection,
                name = "MT_USB_DMA_CFG (RX_BULK_EN|TX_BULK_EN, NO_AGG)",
                offset = Mt7601uProtocol.MT_USB_DMA_CFG,
                value = dmaCfgFinalTarget,
                mismatches = mismatches,
                log = log,
            )
            val usbDmaFinalReadBack = mismatches
                .lastOrNull { it.offset == Mt7601uProtocol.MT_USB_DMA_CFG }
                ?.readBackValue ?: dmaCfgFinalTarget

            // Prepare Android USB Host UsbRequest + direct RX buffer on EP 0x84 without submitting/queuing
            val rxUrbPrepared = prepareRxEndpointUrb(
                connection = connection,
                epRx = epRx,
                log = log,
            )
            if (!rxUrbPrepared) {
                throw MacInitFailFastException(
                    "EP 0x%02X RX UsbRequest.initialize()".format(epRx.address),
                    "Failed to initialize USB Host request on bulk IN endpoint 0x%02X".format(epRx.address),
                )
            }

            // Confirm MT_MAC_SYS_CTRL leaves ENABLE_RX (BIT(3)) and ENABLE_TX (BIT(2)) disabled
            val macSysCtrlFinal = readRegisterFailFast(
                connection = connection,
                registerName = "MT_MAC_SYS_CTRL (verify RX/radio OFF)",
                offset = MT_MAC_SYS_CTRL,
                log = log,
            )
            val rxDisabled = (macSysCtrlFinal and (MT_MAC_SYS_CTRL_ENABLE_RX or MT_MAC_SYS_CTRL_ENABLE_TX)) == 0
            if (!rxDisabled) {
                throw MacInitFailFastException(
                    "MT_MAC_SYS_CTRL (0x1004)",
                    "Expected ENABLE_RX=0 & ENABLE_TX=0, got ${Mt7601uProtocol.formatU32Hex(macSysCtrlFinal)}",
                )
            }

            val mismatchSummary = if (mismatches.isEmpty()) {
                "0 read-back mismatches"
            } else {
                mismatches.joinToString("\n") { m ->
                    "• %s (0x%04X): wrote=%s read=%s".format(
                        m.registerName,
                        m.offset,
                        Mt7601uProtocol.formatU32Hex(m.writtenValue),
                        Mt7601uProtocol.formatU32Hex(m.readBackValue),
                    )
                }
            }

            log(
                LogLevel.SUCCESS,
                "MAC init OK — wrote $registersWritten registers | ${mismatches.size} mismatch(es) | MAC=$macString | EP 0x%02X ready (RX/radio OFF)".format(
                    epRx.address,
                ),
                buildString {
                    appendLine("MAC Address: $macString (DW0=${Mt7601uProtocol.formatU32Hex(dw0Val)}, DW1=${Mt7601uProtocol.formatU32Hex(dw1Val)})")
                    appendLine("Registers written: $registersWritten (2 MAC addr + ${MAC_INIT_TABLE.size} mac_reg table + 2 USB_DMA_CFG)")
                    appendLine("EP 0x%02X (MT_EP_IN_PKT_RX): maxPkt=${epRx.maxPacketSize}B, URB=${MT_RX_URB_SIZE}B, USB_DMA_CFG=${Mt7601uProtocol.formatU32Hex(usbDmaFinalReadBack)}, MAC_SYS_CTRL=${Mt7601uProtocol.formatU32Hex(macSysCtrlFinal)} (RX=0, TX=0)".format(epRx.address))
                    append("Read-back differences (${mismatches.size}):\n$mismatchSummary")
                },
            )

            MacInitOutcome.Completed(
                result = Mt7601uMacInitResult(
                    macAddress = macString,
                    registersWritten = registersWritten,
                    mismatches = mismatches,
                    rxEndpointAddress = epRx.address,
                    rxMaxPacketSize = epRx.maxPacketSize,
                    rxUrbSize = MT_RX_URB_SIZE,
                    usbDmaCfgValue = usbDmaFinalReadBack,
                    macSysCtrlValue = macSysCtrlFinal,
                    rxRadioDisabled = rxDisabled,
                    summaryHeadline = "MAC init OK",
                ),
                eepromLoaded = eeprom,
            )
        } catch (e: MacInitFailFastException) {
            log(
                LogLevel.ERROR,
                "FAIL-FAST: ${e.stepOrRegister} failed — ${e.detail}",
                REPLUG_AND_RELOAD_MESSAGE,
            )
            MacInitOutcome.FailFastError(
                stepOrRegister = e.stepOrRegister,
                detail = e.detail,
                message = REPLUG_AND_RELOAD_MESSAGE,
            )
        } catch (e: Exception) {
            val detail = e.message ?: e::class.java.simpleName
            log(
                LogLevel.ERROR,
                "Step 6 exception: $detail",
                REPLUG_AND_RELOAD_MESSAGE,
            )
            MacInitOutcome.FailFastError(
                stepOrRegister = "Exception",
                detail = detail,
                message = REPLUG_AND_RELOAD_MESSAGE,
            )
        } finally {
            if (connection != null && claimedInterface != null) {
                val released = runCatching { connection.releaseInterface(claimedInterface) }.getOrNull()
                log(LogLevel.INFO, "releaseInterface(0) -> $released", null)
            }
            if (connection != null) {
                runCatching { connection.close() }
                log(LogLevel.INFO, "UsbDeviceConnection closed", null)
            }
        }
    }

    private suspend fun writeVerifyRegisterFailFast(
        connection: UsbDeviceConnection,
        name: String,
        offset: Int,
        value: Int,
        mismatches: MutableList<Mt7601uMacRegMismatch>,
        log: (LogLevel, String, String?) -> Unit,
    ): Int {
        writeReg32FailFast(
            connection = connection,
            registerName = name,
            offset = offset,
            value = value,
            log = log,
        )
        delay(REG_WRITE_DELAY_MS)
        val readBack = readRegisterFailFast(
            connection = connection,
            registerName = "$name [read-back]",
            offset = offset,
            log = log,
        )
        if (readBack != value) {
            mismatches += Mt7601uMacRegMismatch(
                registerName = name,
                offset = offset,
                writtenValue = value,
                readBackValue = readBack,
            )
            log(
                LogLevel.WARN,
                "READ-BACK DIFF: $name (0x%04X) wrote=${Mt7601uProtocol.formatU32Hex(value)}, read=${Mt7601uProtocol.formatU32Hex(readBack)}".format(
                    offset,
                ),
                null,
            )
        } else {
            log(
                LogLevel.INFO,
                "VERIFIED $name (0x%04X) == ${Mt7601uProtocol.formatU32Hex(readBack)}".format(offset),
                null,
            )
        }
        return 1
    }

    private fun prepareRxEndpointUrb(
        connection: UsbDeviceConnection,
        epRx: UsbEndpoint,
        log: (LogLevel, String, String?) -> Unit,
    ): Boolean {
        val buffer = ByteBuffer.allocateDirect(MT_RX_URB_SIZE)
        val request = UsbRequest()
        return try {
            val initialized = request.initialize(connection, epRx)
            log(
                if (initialized) LogLevel.INFO else LogLevel.ERROR,
                "EP 0x%02X UsbRequest.initialize() -> $initialized (buf=${buffer.capacity()}B, maxPkt=${epRx.maxPacketSize}B, not queued yet)".format(
                    epRx.address,
                ),
                "Prepared RX endpoint handle cleanly without starting transfers or enabling MAC RX.",
            )
            initialized
        } finally {
            runCatching { request.close() }
        }
    }

    private suspend fun waitWpdmaIdleFailFast(
        connection: UsbDeviceConnection,
        log: (LogLevel, String, String?) -> Unit,
    ) {
        val dmaBusyMask = MT_WPDMA_GLO_CFG_TX_DMA_BUSY or MT_WPDMA_GLO_CFG_RX_DMA_BUSY
        for (poll in 1..50) {
            val wpdmaCfg = readRegisterFailFast(
                connection = connection,
                registerName = "MT_WPDMA_GLO_CFG (poll #$poll)",
                offset = MT_WPDMA_GLO_CFG,
                log = log,
                logSuccess = poll == 1,
            )
            if ((wpdmaCfg and dmaBusyMask) == 0) {
                return
            }
            delay(2)
        }
        throw MacInitFailFastException(
            "MT_WPDMA_GLO_CFG (0x0208)",
            "TX/RX DMA remained busy after 50 polls",
        )
    }

    private suspend fun readEepromInternalFailFast(
        connection: UsbDeviceConnection,
        log: (LogLevel, String, String?) -> Unit,
    ): Mt7601uEepromResult {
        val efuseCtrlInitial = readRegisterFailFast(
            connection = connection,
            registerName = "MT_EFUSE_CTRL (SEL check)",
            offset = Mt7601uEepromReader.MT_EFUSE_CTRL,
            log = log,
        )
        val efuseSelPresent = (efuseCtrlInitial and Mt7601uEepromReader.MT_EFUSE_CTRL_SEL) != 0
        val eepromBytes = ByteArray(Mt7601uEepromReader.MT7601U_EEPROM_SIZE)

        for (addr in 0 until Mt7601uEepromReader.MT7601U_EEPROM_SIZE step 16) {
            val ctrlBefore = readRegisterFailFast(
                connection = connection,
                registerName = "MT_EFUSE_CTRL (blk 0x%02X)".format(addr),
                offset = Mt7601uEepromReader.MT_EFUSE_CTRL,
                log = log,
            )
            val kickVal = Mt7601uEepromReader.buildEfuseCtrlKickValue(
                currentCtrl = ctrlBefore,
                addr = addr,
                mode = Mt7601uEepromReader.MT_EE_READ,
            )
            writeReg32FailFast(
                connection = connection,
                registerName = "MT_EFUSE_CTRL (KICK addr=0x%02X)".format(addr),
                offset = Mt7601uEepromReader.MT_EFUSE_CTRL,
                value = kickVal,
                log = log,
            )

            var kickCleared = false
            for (poll in 1..100) {
                val ctrlPoll = readRegisterFailFast(
                    connection = connection,
                    registerName = "MT_EFUSE_CTRL (wait KICK=0 blk 0x%02X #%d)".format(addr, poll),
                    offset = Mt7601uEepromReader.MT_EFUSE_CTRL,
                    log = log,
                    logSuccess = poll == 1,
                )
                if ((ctrlPoll and Mt7601uEepromReader.MT_EFUSE_CTRL_KICK) == 0) {
                    kickCleared = true
                    break
                }
                delay(1)
            }
            if (!kickCleared) {
                throw MacInitFailFastException(
                    "MT_EFUSE_CTRL (blk 0x%02X)".format(addr),
                    "eFuse KICK timeout after 100 polls",
                )
            }

            delay(1)
            for (wordIdx in 0 until 4) {
                val dataRegOffset = Mt7601uEepromReader.mtEfuseDataOffset(wordIdx)
                val wordVal = readRegisterFailFast(
                    connection = connection,
                    registerName = "MT_EFUSE_DATA%d (blk 0x%02X)".format(wordIdx, addr),
                    offset = dataRegOffset,
                    log = log,
                )
                Mt7601uProtocol.writeLe32(eepromBytes, addr + wordIdx * 4, wordVal)
            }
        }

        val parsed = Mt7601uEepromReader.parseEepromBytes(eepromBytes, efuseSelPresent = efuseSelPresent)
        log(
            LogLevel.INFO,
            "EEPROM read in Step 6: MAC=${parsed.macAddress} | EEPROM ver=0x%02X | FAE=0x%02X".format(
                parsed.eepromVersion,
                parsed.faeVersion,
            ),
            null,
        )
        return parsed
    }

    private fun findPktRxInEndpoint(intf: UsbInterface): UsbEndpoint? {
        var firstBulkIn: UsbEndpoint? = null
        for (i in 0 until intf.endpointCount) {
            val ep = intf.getEndpoint(i)
            if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK &&
                ep.direction == UsbConstants.USB_DIR_IN
            ) {
                if (ep.address == MT_EP_IN_PKT_RX_ADDR) return ep
                if (firstBulkIn == null) firstBulkIn = ep
            }
        }
        return firstBulkIn
    }

    private fun readRegisterFailFast(
        connection: UsbDeviceConnection,
        registerName: String,
        offset: Int,
        log: (LogLevel, String, String?) -> Unit,
        logSuccess: Boolean = true,
    ): Int {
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
        if (ret < 0) {
            log(
                LogLevel.ERROR,
                "controlTransfer IN: $registerName (0x%04X) -> ret=$ret".format(offset),
                "bmRequestType=0xC0, bRequest=0x07, wValue=0x0000, wIndex=0x%04X, len=4".format(offset),
            )
            throw MacInitFailFastException(
                "$registerName (0x%04X) read".format(offset),
                "controlTransfer IN returned $ret",
            )
        }
        val rawSlice = buf.copyOfRange(0, ret.coerceAtMost(buf.size))
        if (ret != Mt7601uProtocol.MT_VEND_BUF_SIZE) {
            log(
                LogLevel.ERROR,
                "controlTransfer IN: $registerName (0x%04X) short read ret=$ret (expected 4)".format(offset),
                "Raw=${ScsiBotProtocol.formatHex(rawSlice)}",
            )
            throw MacInitFailFastException(
                "$registerName (0x%04X) read".format(offset),
                "Short control read ret=$ret",
            )
        }
        val value = Mt7601uProtocol.decodeLe32(rawSlice)
        if (logSuccess) {
            log(
                LogLevel.RX,
                "controlTransfer IN: $registerName (0x%04X) = ${Mt7601uProtocol.formatU32Hex(value)} (ret=$ret)".format(offset),
                "bmRequestType=0xC0, bRequest=0x07, wValue=0x0000, wIndex=0x%04X | Raw LE: ${ScsiBotProtocol.formatHex(rawSlice)}".format(offset),
            )
        }
        return value
    }

    private fun writeReg32FailFast(
        connection: UsbDeviceConnection,
        registerName: String,
        offset: Int,
        value: Int,
        log: (LogLevel, String, String?) -> Unit,
    ) {
        val lo = value and 0xFFFF
        val hi = (value ushr 16) and 0xFFFF
        writeVendorSingleFailFast(
            connection = connection,
            label = "WRITE $registerName[lo]",
            wValue = lo,
            wIndex = offset,
            log = log,
            fullValueHex = Mt7601uProtocol.formatU32Hex(value),
        )
        writeVendorSingleFailFast(
            connection = connection,
            label = "WRITE $registerName[hi]",
            wValue = hi,
            wIndex = offset + 2,
            log = log,
            fullValueHex = Mt7601uProtocol.formatU32Hex(value),
        )
    }

    private fun writeVendorSingleFailFast(
        connection: UsbDeviceConnection,
        label: String,
        wValue: Int,
        wIndex: Int,
        log: (LogLevel, String, String?) -> Unit,
        fullValueHex: String,
    ) {
        val ret = connection.controlTransfer(
            Mt7601uProtocol.BM_REQUEST_TYPE_VENDOR_OUT,
            Mt7601uProtocol.MT_VEND_WRITE,
            wValue,
            wIndex,
            null,
            0,
            Mt7601uProtocol.MT_VEND_REQ_TOUT_MS,
        )
        if (ret < 0) {
            log(
                LogLevel.ERROR,
                "$label (addr=0x%04X, val=$fullValueHex) -> ret=$ret".format(wIndex),
                "bmRequestType=0x40, bRequest=0x02, wValue=0x%04X, wIndex=0x%04X, len=0".format(wValue, wIndex),
            )
            throw MacInitFailFastException(
                "$label (0x%04X)".format(wIndex),
                "controlTransfer OUT returned $ret",
            )
        }
        log(
            LogLevel.TX,
            "$label (addr=0x%04X, val=$fullValueHex) -> ret=$ret".format(wIndex),
            "bmRequestType=0x40, bRequest=0x02, wValue=0x%04X, wIndex=0x%04X, len=0".format(wValue, wIndex),
        )
    }
}
