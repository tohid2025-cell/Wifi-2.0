package com.example.usb

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Step 9: MT7601U RF initialization (non-calibration, non-channel, non-TX/RX portion).
 * Follows mainline Linux drivers/net/wireless/mediatek/mt7601u/:
 *   - regs.h: MT_RF_CSR_CFG (0x0500) bit layout:
 *       DATA     = GENMASK(7, 0)   (bits 0..7)
 *       REG_ID   = GENMASK(13, 8)  (bits 8..13, max 63)
 *       REG_BANK = GENMASK(17, 14) (bits 14..17, max 15)
 *       WR       = BIT(30)         (0x40000000)
 *       KICK     = BIT(31)         (0x80000000)
 *   - phy.c: mt7601u_rf_wr(), mt7601u_rf_rr(), and RF init portion of mt7601u_phy_init():
 *       1) Read MT_RF_PA_MODE_CFG0 (0x121C) & MT_RF_PA_MODE_CFG1 (0x1220)
 *       2) Write RF B0 R12 = dev->ee->rf_freq_off (from EEPROM 0x3A + 0xDB comp)
 *       3) Write rf_central (44 entries, Bank 0), rf_channel (60 entries, Bank 4), rf_vga (59 entries, Bank 5)
 *   - initvals_phy.h: exact rf_central[], rf_channel[], rf_vga[] tables.
 *
 * Scope restrictions:
 * - Writes all RF registers strictly through MT_RF_CSR_CFG (0x0500) CSR method (mt7601u_rf_wr)
 *   and reads back through mt7601u_rf_rr.
 * - Mismatches between written byte and read-back DATA byte are reported clearly (non-fatal),
 *   whereas KICK polling timeout or mt7601u_rf_rr BANK/REG_ID mismatch fails fast like Linux (-ETIMEDOUT).
 * - Does NOT run mt7601u_init_cal, MCU calibration commands, channel setting, RX/TX, or radio enable.
 * - Verifies MT_MAC_SYS_CTRL (0x1004) starts and stays 0x00000000.
 */
object Mt7601uRfInitializer {

    // regs.h: MT_RF_CSR_CFG (0x0500)
    const val MT_RF_CSR_CFG = 0x0500
    const val MT_RF_CSR_CFG_DATA_MASK = 0x000000FF          // GENMASK(7, 0)
    const val MT_RF_CSR_CFG_REG_ID_SHIFT = 8                // GENMASK(13, 8)
    const val MT_RF_CSR_CFG_REG_ID_MASK = 0x3F
    const val MT_RF_CSR_CFG_REG_BANK_SHIFT = 14             // GENMASK(17, 14)
    const val MT_RF_CSR_CFG_REG_BANK_MASK = 0x0F
    const val MT_RF_CSR_CFG_WR = 1 shl 30                   // BIT(30) = 0x40000000
    const val MT_RF_CSR_CFG_KICK = 1 shl 31                 // BIT(31) = 0x80000000.toInt()

    // regs.h: PA mode config (read in mt7601u_phy_init)
    const val MT_RF_PA_MODE_CFG0 = 0x121C
    const val MT_RF_PA_MODE_CFG1 = 0x1220

    // eeprom.h: frequency offset fields for dev->ee->rf_freq_off
    const val MT_EE_FREQ_OFFSET = 0x3A
    const val MT_EE_FREQ_OFFSET_COMPENSATION = 0xDB

    // phy.c: mt76_poll(dev, MT_RF_CSR_CFG, MT_RF_CSR_CFG_KICK, 0, 100)
    const val RF_CSR_KICK_POLL_ATTEMPTS = 100
    const val RF_CSR_KICK_POLL_DELAY_MS = 1L

    const val REPLUG_AND_RELOAD_MESSAGE =
        "Unplug and replug the dongle, then run Steps 1..8 again."

    data class RfRegEntry(
        val bank: Int,
        val reg: Int,
        val value: Int,
        val sourceGroup: String,
    )

    /**
     * Exact rf_central[] (44 entries, Bank 0) from Linux drivers/net/wireless/mediatek/mt7601u/initvals_phy.h.
     */
    val RF_CENTRAL_VALS: List<RfRegEntry> = listOf(
        RfRegEntry(0, 0, 0x02, "rf_central"),
        RfRegEntry(0, 1, 0x01, "rf_central"),
        RfRegEntry(0, 2, 0x11, "rf_central"),
        RfRegEntry(0, 3, 0xFF, "rf_central"),
        RfRegEntry(0, 4, 0x0A, "rf_central"),
        RfRegEntry(0, 5, 0x20, "rf_central"),
        RfRegEntry(0, 6, 0x00, "rf_central"),
        // B/G
        RfRegEntry(0, 7, 0x00, "rf_central"),
        RfRegEntry(0, 8, 0x00, "rf_central"),
        RfRegEntry(0, 9, 0x00, "rf_central"),
        RfRegEntry(0, 10, 0x00, "rf_central"),
        RfRegEntry(0, 11, 0x21, "rf_central"),
        // XO (40MHz xtal; note R12 is written before rf_central from dev->ee->rf_freq_off)
        RfRegEntry(0, 13, 0x00, "rf_central"),
        RfRegEntry(0, 14, 0x7C, "rf_central"),
        RfRegEntry(0, 15, 0x22, "rf_central"),
        RfRegEntry(0, 16, 0x80, "rf_central"),
        // PLL
        RfRegEntry(0, 17, 0x99, "rf_central"),
        RfRegEntry(0, 18, 0x99, "rf_central"),
        RfRegEntry(0, 19, 0x09, "rf_central"),
        RfRegEntry(0, 20, 0x50, "rf_central"),
        RfRegEntry(0, 21, 0xB0, "rf_central"),
        RfRegEntry(0, 22, 0x00, "rf_central"),
        RfRegEntry(0, 23, 0xC5, "rf_central"),
        RfRegEntry(0, 24, 0xFC, "rf_central"),
        RfRegEntry(0, 25, 0x40, "rf_central"),
        RfRegEntry(0, 26, 0x4D, "rf_central"),
        RfRegEntry(0, 27, 0x02, "rf_central"),
        RfRegEntry(0, 28, 0x72, "rf_central"),
        RfRegEntry(0, 29, 0x01, "rf_central"),
        RfRegEntry(0, 30, 0x00, "rf_central"),
        RfRegEntry(0, 31, 0x00, "rf_central"),
        // test ports
        RfRegEntry(0, 32, 0x00, "rf_central"),
        RfRegEntry(0, 33, 0x00, "rf_central"),
        RfRegEntry(0, 34, 0x23, "rf_central"),
        RfRegEntry(0, 35, 0x01, "rf_central"),
        RfRegEntry(0, 36, 0x00, "rf_central"),
        RfRegEntry(0, 37, 0x00, "rf_central"),
        // ADC/DAC
        RfRegEntry(0, 38, 0x00, "rf_central"),
        RfRegEntry(0, 39, 0x20, "rf_central"),
        RfRegEntry(0, 40, 0x00, "rf_central"),
        RfRegEntry(0, 41, 0xD0, "rf_central"),
        RfRegEntry(0, 42, 0x1B, "rf_central"),
        RfRegEntry(0, 43, 0x02, "rf_central"),
        RfRegEntry(0, 44, 0x00, "rf_central"),
    )

    /**
     * Exact rf_channel[] (60 entries, Bank 4) from Linux drivers/net/wireless/mediatek/mt7601u/initvals_phy.h.
     */
    val RF_CHANNEL_VALS: List<RfRegEntry> = listOf(
        RfRegEntry(4, 0, 0x01, "rf_channel"),
        RfRegEntry(4, 1, 0x00, "rf_channel"),
        RfRegEntry(4, 2, 0x00, "rf_channel"),
        RfRegEntry(4, 3, 0x00, "rf_channel"),
        // LDO
        RfRegEntry(4, 4, 0x00, "rf_channel"),
        RfRegEntry(4, 5, 0x08, "rf_channel"),
        RfRegEntry(4, 6, 0x00, "rf_channel"),
        // RX
        RfRegEntry(4, 7, 0x5B, "rf_channel"),
        RfRegEntry(4, 8, 0x52, "rf_channel"),
        RfRegEntry(4, 9, 0xB6, "rf_channel"),
        RfRegEntry(4, 10, 0x57, "rf_channel"),
        RfRegEntry(4, 11, 0x33, "rf_channel"),
        RfRegEntry(4, 12, 0x22, "rf_channel"),
        RfRegEntry(4, 13, 0x3D, "rf_channel"),
        RfRegEntry(4, 14, 0x3E, "rf_channel"),
        RfRegEntry(4, 15, 0x13, "rf_channel"),
        RfRegEntry(4, 16, 0x22, "rf_channel"),
        RfRegEntry(4, 17, 0x23, "rf_channel"),
        RfRegEntry(4, 18, 0x02, "rf_channel"),
        RfRegEntry(4, 19, 0xA4, "rf_channel"),
        RfRegEntry(4, 20, 0x01, "rf_channel"),
        RfRegEntry(4, 21, 0x12, "rf_channel"),
        RfRegEntry(4, 22, 0x80, "rf_channel"),
        RfRegEntry(4, 23, 0xB3, "rf_channel"),
        RfRegEntry(4, 24, 0x00, "rf_channel"),
        RfRegEntry(4, 25, 0x00, "rf_channel"),
        RfRegEntry(4, 26, 0x00, "rf_channel"),
        RfRegEntry(4, 27, 0x00, "rf_channel"),
        // LOGEN
        RfRegEntry(4, 28, 0x18, "rf_channel"),
        RfRegEntry(4, 29, 0xEE, "rf_channel"),
        RfRegEntry(4, 30, 0x6B, "rf_channel"),
        RfRegEntry(4, 31, 0x31, "rf_channel"),
        RfRegEntry(4, 32, 0x5D, "rf_channel"),
        RfRegEntry(4, 33, 0x00, "rf_channel"),
        // TX
        RfRegEntry(4, 34, 0x96, "rf_channel"),
        RfRegEntry(4, 35, 0x55, "rf_channel"),
        RfRegEntry(4, 36, 0x08, "rf_channel"),
        RfRegEntry(4, 37, 0xBB, "rf_channel"),
        RfRegEntry(4, 38, 0xB3, "rf_channel"),
        RfRegEntry(4, 39, 0xB3, "rf_channel"),
        RfRegEntry(4, 40, 0x03, "rf_channel"),
        RfRegEntry(4, 41, 0x00, "rf_channel"),
        RfRegEntry(4, 42, 0x00, "rf_channel"),
        RfRegEntry(4, 43, 0xC5, "rf_channel"),
        RfRegEntry(4, 44, 0xC5, "rf_channel"),
        RfRegEntry(4, 45, 0xC5, "rf_channel"),
        RfRegEntry(4, 46, 0x07, "rf_channel"),
        RfRegEntry(4, 47, 0xA8, "rf_channel"),
        RfRegEntry(4, 48, 0xEF, "rf_channel"),
        RfRegEntry(4, 49, 0x1A, "rf_channel"),
        // PA
        RfRegEntry(4, 54, 0x07, "rf_channel"),
        RfRegEntry(4, 55, 0xA7, "rf_channel"),
        RfRegEntry(4, 56, 0xCC, "rf_channel"),
        RfRegEntry(4, 57, 0x14, "rf_channel"),
        RfRegEntry(4, 58, 0x07, "rf_channel"),
        RfRegEntry(4, 59, 0xA8, "rf_channel"),
        RfRegEntry(4, 60, 0xD7, "rf_channel"),
        RfRegEntry(4, 61, 0x10, "rf_channel"),
        RfRegEntry(4, 62, 0x1C, "rf_channel"),
        RfRegEntry(4, 63, 0x00, "rf_channel"),
    )

    /**
     * Exact rf_vga[] (59 entries, Bank 5) from Linux drivers/net/wireless/mediatek/mt7601u/initvals_phy.h.
     */
    val RF_VGA_VALS: List<RfRegEntry> = listOf(
        RfRegEntry(5, 0, 0x47, "rf_vga"),
        RfRegEntry(5, 1, 0x00, "rf_vga"),
        RfRegEntry(5, 2, 0x00, "rf_vga"),
        RfRegEntry(5, 3, 0x08, "rf_vga"),
        RfRegEntry(5, 4, 0x04, "rf_vga"),
        RfRegEntry(5, 5, 0x20, "rf_vga"),
        RfRegEntry(5, 6, 0x3A, "rf_vga"),
        RfRegEntry(5, 7, 0x3A, "rf_vga"),
        RfRegEntry(5, 8, 0x00, "rf_vga"),
        RfRegEntry(5, 9, 0x00, "rf_vga"),
        RfRegEntry(5, 10, 0x10, "rf_vga"),
        RfRegEntry(5, 11, 0x10, "rf_vga"),
        RfRegEntry(5, 12, 0x10, "rf_vga"),
        RfRegEntry(5, 13, 0x10, "rf_vga"),
        RfRegEntry(5, 14, 0x10, "rf_vga"),
        RfRegEntry(5, 15, 0x20, "rf_vga"),
        RfRegEntry(5, 16, 0x22, "rf_vga"),
        RfRegEntry(5, 17, 0x7C, "rf_vga"),
        RfRegEntry(5, 18, 0x00, "rf_vga"),
        RfRegEntry(5, 19, 0x00, "rf_vga"),
        RfRegEntry(5, 20, 0x00, "rf_vga"),
        RfRegEntry(5, 21, 0xF1, "rf_vga"),
        RfRegEntry(5, 22, 0x11, "rf_vga"),
        RfRegEntry(5, 23, 0x02, "rf_vga"),
        RfRegEntry(5, 24, 0x41, "rf_vga"),
        RfRegEntry(5, 25, 0x20, "rf_vga"),
        RfRegEntry(5, 26, 0x00, "rf_vga"),
        RfRegEntry(5, 27, 0xD7, "rf_vga"),
        RfRegEntry(5, 28, 0xA2, "rf_vga"),
        RfRegEntry(5, 29, 0x20, "rf_vga"),
        RfRegEntry(5, 30, 0x49, "rf_vga"),
        RfRegEntry(5, 31, 0x20, "rf_vga"),
        RfRegEntry(5, 32, 0x04, "rf_vga"),
        RfRegEntry(5, 33, 0xF1, "rf_vga"),
        RfRegEntry(5, 34, 0xA1, "rf_vga"),
        RfRegEntry(5, 35, 0x01, "rf_vga"),
        RfRegEntry(5, 41, 0x00, "rf_vga"),
        RfRegEntry(5, 42, 0x00, "rf_vga"),
        RfRegEntry(5, 43, 0x00, "rf_vga"),
        RfRegEntry(5, 44, 0x00, "rf_vga"),
        RfRegEntry(5, 45, 0x00, "rf_vga"),
        RfRegEntry(5, 46, 0x00, "rf_vga"),
        RfRegEntry(5, 47, 0x00, "rf_vga"),
        RfRegEntry(5, 48, 0x00, "rf_vga"),
        RfRegEntry(5, 49, 0x00, "rf_vga"),
        RfRegEntry(5, 50, 0x00, "rf_vga"),
        RfRegEntry(5, 51, 0x00, "rf_vga"),
        RfRegEntry(5, 52, 0x00, "rf_vga"),
        RfRegEntry(5, 53, 0x00, "rf_vga"),
        RfRegEntry(5, 54, 0x00, "rf_vga"),
        RfRegEntry(5, 55, 0x00, "rf_vga"),
        RfRegEntry(5, 56, 0x00, "rf_vga"),
        RfRegEntry(5, 57, 0x00, "rf_vga"),
        RfRegEntry(5, 58, 0x31, "rf_vga"),
        RfRegEntry(5, 59, 0x31, "rf_vga"),
        RfRegEntry(5, 60, 0x0A, "rf_vga"),
        RfRegEntry(5, 61, 0x02, "rf_vga"),
        RfRegEntry(5, 62, 0x00, "rf_vga"),
        RfRegEntry(5, 63, 0x00, "rf_vga"),
    )

    val RF_INIT_STATIC_TABLE: List<RfRegEntry> = RF_CENTRAL_VALS + RF_CHANNEL_VALS + RF_VGA_VALS

    const val TOTAL_RF_INIT_ENTRIES: Int = 1 + 44 + 60 + 59 // B0 R12 + rf_central + rf_channel + rf_vga = 164

    fun buildRfInitSequence(rfFreqOff: Int): List<RfRegEntry> {
        return listOf(RfRegEntry(0, 12, rfFreqOff and 0xFF, "eeprom_rf_freq_off")) + RF_INIT_STATIC_TABLE
    }

    /**
     * Exact Linux eeprom.c mt7601u_set_rf_freq_off() arithmetic.
     */
    fun computeRfFreqOffset(rawFreqOffsetByte: Int, rawCompByte: Int): Int {
        val base = if ((rawFreqOffsetByte and 0xFF) == 0xFF) 0 else (rawFreqOffsetByte and 0xFF)
        val comp = if ((rawCompByte and 0xFF) == 0xFF) 0 else (rawCompByte and 0xFF)
        return if ((comp and 0x80) != 0) {
            (base - (comp and 0x7F)) and 0xFF
        } else {
            (base + comp) and 0xFF
        }
    }

    fun computeRfFreqOffset(eepromBytes: ByteArray): Int {
        require(eepromBytes.size > MT_EE_FREQ_OFFSET_COMPENSATION) {
            "Expected full 256B EEPROM for rf_freq_off, got ${eepromBytes.size}B"
        }
        return computeRfFreqOffset(
            rawFreqOffsetByte = eepromBytes[MT_EE_FREQ_OFFSET].toInt() and 0xFF,
            rawCompByte = eepromBytes[MT_EE_FREQ_OFFSET_COMPENSATION].toInt() and 0xFF,
        )
    }

    /**
     * Exact mt7601u_rf_wr() CSR command word (regs.h + phy.c):
     *   FIELD_PREP(DATA, value) | FIELD_PREP(REG_ID, offset) | FIELD_PREP(REG_BANK, bank) | WR | KICK
     */
    fun buildRfCsrWriteCommand(bank: Int, offset: Int, value: Int): Int {
        require(offset in 0..63) { "RF register offset out of range (0..63): $offset" }
        require(bank in 0..15) { "RF bank out of range (0..15): $bank" }
        return (value and MT_RF_CSR_CFG_DATA_MASK) or
            ((offset and MT_RF_CSR_CFG_REG_ID_MASK) shl MT_RF_CSR_CFG_REG_ID_SHIFT) or
            ((bank and MT_RF_CSR_CFG_REG_BANK_MASK) shl MT_RF_CSR_CFG_REG_BANK_SHIFT) or
            MT_RF_CSR_CFG_WR or
            MT_RF_CSR_CFG_KICK
    }

    /**
     * Exact mt7601u_rf_rr() CSR command word (regs.h + phy.c):
     *   FIELD_PREP(REG_ID, offset) | FIELD_PREP(REG_BANK, bank) | KICK  (WR=0)
     */
    fun buildRfCsrReadCommand(bank: Int, offset: Int): Int {
        require(offset in 0..63) { "RF register offset out of range (0..63): $offset" }
        require(bank in 0..15) { "RF bank out of range (0..15): $bank" }
        return ((offset and MT_RF_CSR_CFG_REG_ID_MASK) shl MT_RF_CSR_CFG_REG_ID_SHIFT) or
            ((bank and MT_RF_CSR_CFG_REG_BANK_MASK) shl MT_RF_CSR_CFG_REG_BANK_SHIFT) or
            MT_RF_CSR_CFG_KICK
    }

    fun isRfKickBusy(csrValue: Int): Boolean = (csrValue and MT_RF_CSR_CFG_KICK) != 0

    fun extractRfData(csrValue: Int): Int = csrValue and MT_RF_CSR_CFG_DATA_MASK

    fun extractRfRegId(csrValue: Int): Int =
        (csrValue ushr MT_RF_CSR_CFG_REG_ID_SHIFT) and MT_RF_CSR_CFG_REG_ID_MASK

    fun extractRfBank(csrValue: Int): Int =
        (csrValue ushr MT_RF_CSR_CFG_REG_BANK_SHIFT) and MT_RF_CSR_CFG_REG_BANK_MASK

    fun formatCompactRegLine(
        index1Based: Int,
        totalCount: Int,
        bank: Int,
        rfReg: Int,
        writtenValue: Int,
        readBackValue: Int,
    ): String {
        val wrVal = writtenValue and 0xFF
        val rdVal = readBackValue and 0xFF
        return if (wrVal == rdVal) {
            "[%02d/%d] RF B%d R%d <= 0x%02X OK".format(index1Based, totalCount, bank, rfReg, wrVal)
        } else {
            "[%02d/%d] RF B%d R%d <= 0x%02X MISMATCH (read=0x%02X, ignored)".format(
                index1Based,
                totalCount,
                bank,
                rfReg,
                wrVal,
                rdVal,
            )
        }
    }

    private class Step9FailFastException(
        val stepOrRegister: String,
        val detail: String,
    ) : Exception("$stepOrRegister: $detail")

    sealed interface RfInitOutcome {
        data class Completed(val result: Mt7601uRfInitResult) : RfInitOutcome
        data class FirmwareNotRunning(val comReg0Value: Int?) : RfInitOutcome
        data class FailFastError(
            val stepOrRegister: String,
            val detail: String,
            val message: String = REPLUG_AND_RELOAD_MESSAGE,
        ) : RfInitOutcome
    }

    suspend fun initRf(
        manager: UsbManager,
        device: UsbDevice,
        eepromBytes: ByteArray?,
        log: (LogLevel, String, String?) -> Unit,
        fullLog: (LogLevel, String, String?) -> Unit = log,
    ): RfInitOutcome = withContext(Dispatchers.IO) {
        var connection: UsbDeviceConnection? = null
        var claimedInterface: UsbInterface? = null
        var bbpR0 = 0
        var writtenCount = 0
        val mismatches = mutableListOf<Mt7601uRfRegMismatch>()
        var macSysCtrlFinal = -1

        fun emitBoth(level: LogLevel, title: String, detail: String?) {
            log(level, title, detail)
            if (fullLog !== log) fullLog(level, title, detail)
        }

        fun emitStep9Summary(
            passed: Boolean,
            keyLine2: String,
            keyLine3: String,
            statusLine4: String,
            errorCode: String,
        ) {
            val (sTitle, sDetail) = StepLogFormatter.formatFiveLineStepSummary(
                step = 9,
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
                emitStep9Summary(
                    false,
                    "RegsWritten=0/$TOTAL_RF_INIT_ENTRIES",
                    "Mismatches=0",
                    "BBP_R0=N/A | MAC_SYS_CTRL=N/A",
                    err,
                )
                return@withContext RfInitOutcome.FailFastError("USB interface check", err)
            }

            val intf0 = device.getInterface(0)
            emitBoth(
                LogLevel.STEP,
                "Step 9.1: Open 148F:7601 & claim interface 0 (phy.c: B0 R12 + rf_central=${RF_CENTRAL_VALS.size} + rf_channel=${RF_CHANNEL_VALS.size} + rf_vga=${RF_VGA_VALS.size})",
                null,
            )

            connection = manager.openDevice(device)
            if (connection == null) {
                val err = "openDevice() returned null"
                emitStep9Summary(false, "RegsWritten=0/$TOTAL_RF_INIT_ENTRIES", "Mismatches=0", "BBP_R0=N/A | MAC_SYS_CTRL=N/A", err)
                return@withContext RfInitOutcome.FailFastError("openDevice()", err)
            }
            val claimed = connection.claimInterface(intf0, true)
            fullLog(LogLevel.INFO, "claimInterface(0, force=true) -> $claimed", null)
            if (!claimed) {
                val err = "claimInterface(0, force=true) returned false"
                emitStep9Summary(false, "RegsWritten=0/$TOTAL_RF_INIT_ENTRIES", "Mismatches=0", "BBP_R0=N/A | MAC_SYS_CTRL=N/A", err)
                return@withContext RfInitOutcome.FailFastError("claimInterface(0, force=true)", err)
            }
            claimedInterface = intf0

            // Step 9.2: Verify COM_REG0 == 1
            val (comReg0, comReg0Raw) = readRegisterWithRaw(
                connection = connection,
                registerName = "MT_MCU_COM_REG0",
                offset = Mt7601uProtocol.MT_MCU_COM_REG0,
                fullLog = fullLog,
            )
            log(
                if (comReg0 == 1) LogLevel.SUCCESS else LogLevel.WARN,
                "MT_MCU_COM_REG0 0x0730 => ${Mt7601uProtocol.formatU32Hex(comReg0)} (${if (comReg0 == 1) "FW running" else "NOT running"})",
                if (comReg0 != 1) comReg0Raw else null,
            )
            if (comReg0 != 1) {
                val errCode = "COM_REG0=${Mt7601uProtocol.formatU32Hex(comReg0)}"
                emitStep9Summary(
                    passed = false,
                    keyLine2 = "RegsWritten=0/$TOTAL_RF_INIT_ENTRIES",
                    keyLine3 = "Mismatches=0 | Firmware not running ($errCode != 0x00000001)",
                    statusLine4 = "BBP_R0=N/A | MAC_SYS_CTRL=N/A",
                    errorCode = errCode,
                )
                return@withContext RfInitOutcome.FirmwareNotRunning(comReg0)
            }

            // Step 9.3: Verify MAC_SYS_CTRL == 0x00000000 (no RX/TX/radio) & BBP R0 ready
            val (macSysCtrlInitial, macInitialRaw) = readRegisterWithRaw(
                connection = connection,
                registerName = "MT_MAC_SYS_CTRL (pre-check)",
                offset = Mt7601uMacInitializer.MT_MAC_SYS_CTRL,
                fullLog = fullLog,
            )
            macSysCtrlFinal = macSysCtrlInitial
            if (macSysCtrlInitial != 0x00000000) {
                val hex = Mt7601uProtocol.formatU32Hex(macSysCtrlInitial)
                log(LogLevel.ERROR, "MT_MAC_SYS_CTRL 0x1004 => $hex FAIL (must be 0x00000000)", macInitialRaw)
                throw Step9FailFastException(
                    "MT_MAC_SYS_CTRL (0x1004)",
                    "Expected 0x00000000 (RF/RX/TX OFF) before RF init, got $hex",
                )
            }
            log(LogLevel.RX, "MT_MAC_SYS_CTRL 0x1004 => 0x00000000 (RF/RX/TX OFF) OK", null)

            val (r0Val, r0Raw) = readBbpR0SerialFailFast(
                connection = connection,
                label = "BBP R0 pre-check",
                fullLog = fullLog,
            )
            bbpR0 = r0Val
            if (!Mt7601uBbpInitializer.isBbpVersionReady(bbpR0)) {
                val r0Hex = "0x%02X".format(bbpR0)
                log(LogLevel.ERROR, "BBP R0 => $r0Hex FAIL (not ready; run Step 7/8 first)", r0Raw)
                throw Step9FailFastException(
                    "BBP R0 ready check",
                    "BBP R0 read $r0Hex (run Step 7/8 first)",
                )
            }
            log(LogLevel.RX, "BBP R0 => 0x%02X OK".format(bbpR0), null)

            // Read MT_RF_PA_MODE_CFG0 / CFG1 just like mt7601u_phy_init()
            val (paCfg0, _) = readRegisterWithRaw(
                connection = connection,
                registerName = "MT_RF_PA_MODE_CFG0",
                offset = MT_RF_PA_MODE_CFG0,
                fullLog = fullLog,
            )
            val (paCfg1, _) = readRegisterWithRaw(
                connection = connection,
                registerName = "MT_RF_PA_MODE_CFG1",
                offset = MT_RF_PA_MODE_CFG1,
                fullLog = fullLog,
            )
            log(
                LogLevel.RX,
                "PA_MODE_CFG0=${Mt7601uProtocol.formatU32Hex(paCfg0)} | CFG1=${Mt7601uProtocol.formatU32Hex(paCfg1)}",
                null,
            )

            // Determine rf_freq_off from cached Step 4 EEPROM or direct eFuse block 0x30 & 0xD0 read
            val fromCachedEeprom = eepromBytes != null && eepromBytes.size > MT_EE_FREQ_OFFSET_COMPENSATION
            val rfFreqOff = if (fromCachedEeprom) {
                computeRfFreqOffset(eepromBytes!!)
            } else {
                readRfFreqOffsetFromEfuse(connection, fullLog)
            }
            log(
                LogLevel.INFO,
                "RF B0 R12 target rf_freq_off=0x%02X (%s EEPROM 0x3A/0xDB)".format(
                    rfFreqOff,
                    if (fromCachedEeprom) "cached Step 4" else "eFuse read",
                ),
                null,
            )

            // Step 9.4: Write B0 R12 + rf_central + rf_channel + rf_vga via MT_RF_CSR_CFG (0x0500)
            val entries = buildRfInitSequence(rfFreqOff)
            val total = entries.size
            emitBoth(
                LogLevel.STEP,
                "Step 9.2: Write $total RF registers (B0 R12 + rf_central=${RF_CENTRAL_VALS.size} + rf_channel=${RF_CHANNEL_VALS.size} + rf_vga=${RF_VGA_VALS.size}) via MT_RF_CSR_CFG 0x0500",
                null,
            )

            for ((idx, entry) in entries.withIndex()) {
                val (wrCmd, wrRaw) = writeRfCsrFailFast(
                    connection = connection,
                    bank = entry.bank,
                    offset = entry.reg,
                    value = entry.value,
                    label = "${entry.sourceGroup} [${idx + 1}/$total]",
                    fullLog = fullLog,
                    logFullDetail = idx == 0 || idx == total - 1,
                )
                writtenCount++

                val (readBackVal, rdRaw) = readRfCsrFailFast(
                    connection = connection,
                    bank = entry.bank,
                    offset = entry.reg,
                    label = "verify B%d R%d [%d/%d]".format(entry.bank, entry.reg, idx + 1, total),
                    fullLog = fullLog,
                    logFullDetail = idx == 0 || idx == total - 1,
                )

                val matched = (readBackVal and 0xFF) == (entry.value and 0xFF)
                val line = formatCompactRegLine(
                    index1Based = idx + 1,
                    totalCount = total,
                    bank = entry.bank,
                    rfReg = entry.reg,
                    writtenValue = entry.value,
                    readBackValue = readBackVal,
                )

                if (matched) {
                    log(LogLevel.TX, line, null)
                    fullLog(
                        LogLevel.TX,
                        line,
                        if (idx == 0 || idx == total - 1) "wr(cmd=${Mt7601uProtocol.formatU32Hex(wrCmd)}): $wrRaw\nrd: $rdRaw" else null,
                    )
                } else {
                    mismatches += Mt7601uRfRegMismatch(
                        index = idx + 1,
                        bank = entry.bank,
                        rfReg = entry.reg,
                        writtenValue = entry.value,
                        readBackValue = readBackVal,
                        sourceGroup = entry.sourceGroup,
                    )
                    val rawCombined = "group=${entry.sourceGroup} | wr_cmd=${Mt7601uProtocol.formatU32Hex(wrCmd)} ($wrRaw)\nrd: $rdRaw"
                    emitBoth(LogLevel.WARN, line, rawCombined)
                }
            }

            // Step 9.5: Re-read MAC_SYS_CTRL and BBP R0 to confirm RX/TX/RF stayed OFF
            val (postMacCtrl, postMacRaw) = readRegisterWithRaw(
                connection = connection,
                registerName = "MT_MAC_SYS_CTRL (post-RF verify)",
                offset = Mt7601uMacInitializer.MT_MAC_SYS_CTRL,
                fullLog = fullLog,
            )
            macSysCtrlFinal = postMacCtrl
            val postMacHex = Mt7601uProtocol.formatU32Hex(postMacCtrl)
            if (postMacCtrl != 0x00000000) {
                log(LogLevel.ERROR, "MT_MAC_SYS_CTRL 0x1004 => $postMacHex FAIL (changed from 0x00000000)", postMacRaw)
                throw Step9FailFastException(
                    "MT_MAC_SYS_CTRL (0x1004) post-check",
                    "Changed unexpectedly to $postMacHex",
                )
            }
            log(LogLevel.RX, "MT_MAC_SYS_CTRL 0x1004 => 0x00000000 (RF/RX/TX=OFF verified)", postMacRaw)

            val (postR0, _) = readBbpR0SerialFailFast(
                connection = connection,
                label = "BBP R0 post-check",
                fullLog = fullLog,
            )
            if (Mt7601uBbpInitializer.isBbpVersionReady(postR0)) {
                bbpR0 = postR0
            }

            val mismatchNote = if (mismatches.isEmpty()) {
                "Mismatches=0"
            } else {
                "Mismatches=${mismatches.size} (non-fatal)"
            }
            val errCode = if (mismatches.isEmpty()) "NONE" else "MISMATCH_NONFATAL(${mismatches.size})"
            val headline = "RF init OK ($writtenCount/$total regs)"

            emitStep9Summary(
                passed = true,
                keyLine2 = "RegsWritten=$writtenCount/$total (B0_R12=0x%02X, central=${RF_CENTRAL_VALS.size}, ch=${RF_CHANNEL_VALS.size}, vga=${RF_VGA_VALS.size})".format(rfFreqOff),
                keyLine3 = mismatchNote,
                statusLine4 = "BBP_R0=0x%02X | MAC_SYS_CTRL=$postMacHex (RF/RX/TX=OFF)".format(bbpR0),
                errorCode = errCode,
            )

            RfInitOutcome.Completed(
                Mt7601uRfInitResult(
                    rfFreqOff = rfFreqOff,
                    rfFreqOffFromEeprom = fromCachedEeprom,
                    centralCount = RF_CENTRAL_VALS.size,
                    channelCount = RF_CHANNEL_VALS.size,
                    vgaCount = RF_VGA_VALS.size,
                    registersWritten = writtenCount,
                    mismatches = mismatches,
                    bbpVersionByte = bbpR0,
                    macSysCtrlValue = macSysCtrlFinal,
                    summaryHeadline = headline,
                ),
            )
        } catch (e: Step9FailFastException) {
            val macHex = if (macSysCtrlFinal == -1) "N/A" else Mt7601uProtocol.formatU32Hex(macSysCtrlFinal)
            val r0Str = if (bbpR0 == 0) "0x00" else "0x%02X".format(bbpR0)
            emitBoth(
                LogLevel.ERROR,
                "FAIL-FAST: ${e.stepOrRegister} failed — ${e.detail}",
                REPLUG_AND_RELOAD_MESSAGE,
            )
            emitStep9Summary(
                passed = false,
                keyLine2 = "RegsWritten=$writtenCount/$TOTAL_RF_INIT_ENTRIES (failed at ${e.stepOrRegister})",
                keyLine3 = "Mismatches=${mismatches.size} | ${e.detail}",
                statusLine4 = "BBP_R0=$r0Str | MAC_SYS_CTRL=$macHex",
                errorCode = e.detail,
            )
            RfInitOutcome.FailFastError(
                stepOrRegister = e.stepOrRegister,
                detail = e.detail,
            )
        } catch (e: Exception) {
            val msg = e.message ?: e::class.java.simpleName
            val macHex = if (macSysCtrlFinal == -1) "N/A" else Mt7601uProtocol.formatU32Hex(macSysCtrlFinal)
            emitBoth(LogLevel.ERROR, "Step 9 exception: $msg", e.stackTraceToString().take(400))
            emitStep9Summary(
                passed = false,
                keyLine2 = "RegsWritten=$writtenCount/$TOTAL_RF_INIT_ENTRIES",
                keyLine3 = "Mismatches=${mismatches.size} | Exception",
                statusLine4 = "BBP_R0=0x%02X | MAC_SYS_CTRL=$macHex".format(bbpR0),
                errorCode = msg,
            )
            RfInitOutcome.FailFastError("Step 9 exception", msg)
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

    private suspend fun readRfFreqOffsetFromEfuse(
        connection: UsbDeviceConnection,
        fullLog: (LogLevel, String, String?) -> Unit,
    ): Int {
        // Block 0x30 contains offset 0x3A (word 2, byte 2); block 0xD0 contains offset 0xDB (word 2, byte 3)
        val block30 = readEfuseBlock16FailFast(connection, 0x30, fullLog)
        val blockD0 = readEfuseBlock16FailFast(connection, 0xD0, fullLog)
        val rawFreqOff = block30[MT_EE_FREQ_OFFSET - 0x30].toInt() and 0xFF
        val rawComp = blockD0[MT_EE_FREQ_OFFSET_COMPENSATION - 0xD0].toInt() and 0xFF
        return computeRfFreqOffset(rawFreqOff, rawComp)
    }

    private suspend fun readEfuseBlock16FailFast(
        connection: UsbDeviceConnection,
        alignedAddr: Int,
        fullLog: (LogLevel, String, String?) -> Unit,
    ): ByteArray {
        val (ctrlBefore, _) = readRegisterWithRaw(
            connection = connection,
            registerName = "MT_EFUSE_CTRL (blk 0x%02X)".format(alignedAddr),
            offset = Mt7601uEepromReader.MT_EFUSE_CTRL,
            fullLog = fullLog,
            logToFull = false,
        )
        val kickVal = Mt7601uEepromReader.buildEfuseCtrlKickValue(
            currentCtrl = ctrlBefore,
            addr = alignedAddr,
            mode = Mt7601uEepromReader.MT_EE_READ,
        )
        writeReg32WithRaw(
            connection = connection,
            registerName = "MT_EFUSE_CTRL (KICK 0x%02X)".format(alignedAddr),
            offset = Mt7601uEepromReader.MT_EFUSE_CTRL,
            value = kickVal,
            fullLog = fullLog,
            logToFull = false,
        )
        var cleared = false
        for (poll in 1..100) {
            val (ctrlPoll, _) = readRegisterWithRaw(
                connection = connection,
                registerName = "MT_EFUSE_CTRL poll #$poll",
                offset = Mt7601uEepromReader.MT_EFUSE_CTRL,
                fullLog = fullLog,
                logToFull = false,
            )
            if ((ctrlPoll and Mt7601uEepromReader.MT_EFUSE_CTRL_KICK) == 0) {
                cleared = true
                break
            }
            delay(1)
        }
        if (!cleared) {
            throw Step9FailFastException(
                "MT_EFUSE_CTRL (0x%02X)".format(alignedAddr),
                "eFuse KICK timeout reading rf_freq_off",
            )
        }
        delay(1)
        val block = ByteArray(16)
        for (wordIdx in 0 until 4) {
            val (wVal, _) = readRegisterWithRaw(
                connection = connection,
                registerName = "MT_EFUSE_DATA$wordIdx",
                offset = Mt7601uEepromReader.mtEfuseDataOffset(wordIdx),
                fullLog = fullLog,
                logToFull = false,
            )
            Mt7601uProtocol.writeLe32(block, wordIdx * 4, wVal)
        }
        return block
    }

    /**
     * Implements Linux phy.c mt7601u_rf_wr(dev, bank, offset, value):
     *   1) mt76_poll(dev, MT_RF_CSR_CFG, MT_RF_CSR_CFG_KICK, 0, 100)
     *   2) mt7601u_wr(dev, MT_RF_CSR_CFG, DATA | REG_ID | REG_BANK | WR | KICK)
     */
    private suspend fun writeRfCsrFailFast(
        connection: UsbDeviceConnection,
        bank: Int,
        offset: Int,
        value: Int,
        label: String,
        fullLog: (LogLevel, String, String?) -> Unit,
        logFullDetail: Boolean,
    ): Pair<Int, String> {
        val (_, preRaw) = pollRfKickClearFailFast(
            connection = connection,
            phaseLabel = "pre-wr B$bank R$offset ($label)",
            fullLog = fullLog,
            logFirstSuccess = logFullDetail,
        )
        val cmd = buildRfCsrWriteCommand(bank, offset, value)
        val (_, writeRaw) = writeReg32WithRaw(
            connection = connection,
            registerName = "MT_RF_CSR_CFG (wr B$bank R$offset, $label)",
            offset = MT_RF_CSR_CFG,
            value = cmd,
            fullLog = fullLog,
            logToFull = logFullDetail,
        )
        return cmd to "pre: $preRaw | wr_0x0500 <= ${Mt7601uProtocol.formatU32Hex(cmd)}: $writeRaw"
    }

    /**
     * Implements Linux phy.c mt7601u_rf_rr(dev, bank, offset):
     *   1) mt76_poll(dev, MT_RF_CSR_CFG, MT_RF_CSR_CFG_KICK, 0, 100)
     *   2) mt7601u_wr(dev, MT_RF_CSR_CFG, REG_ID | REG_BANK | KICK)
     *   3) mt76_poll(dev, MT_RF_CSR_CFG, MT_RF_CSR_CFG_KICK, 0, 100)
     *   4) val = mt7601u_rr(dev, MT_RF_CSR_CFG)
     *   5) Verify REG_ID == offset && REG_BANK == bank (else Linux returns -ETIMEDOUT error)
     */
    private suspend fun readRfCsrFailFast(
        connection: UsbDeviceConnection,
        bank: Int,
        offset: Int,
        label: String,
        fullLog: (LogLevel, String, String?) -> Unit,
        logFullDetail: Boolean,
    ): Pair<Int, String> {
        val (_, preRaw) = pollRfKickClearFailFast(
            connection = connection,
            phaseLabel = "pre-rd B$bank R$offset ($label)",
            fullLog = fullLog,
            logFirstSuccess = logFullDetail,
        )
        val cmd = buildRfCsrReadCommand(bank, offset)
        val (_, cmdRaw) = writeReg32WithRaw(
            connection = connection,
            registerName = "MT_RF_CSR_CFG (rd B$bank R$offset, $label)",
            offset = MT_RF_CSR_CFG,
            value = cmd,
            fullLog = fullLog,
            logToFull = logFullDetail,
        )
        val (doneVal, postRaw) = pollRfKickClearFailFast(
            connection = connection,
            phaseLabel = "post-rd B$bank R$offset ($label)",
            fullLog = fullLog,
            logFirstSuccess = logFullDetail,
        )
        val gotBank = extractRfBank(doneVal)
        val gotRegId = extractRfRegId(doneVal)
        val gotData = extractRfData(doneVal)
        val rawDetail = buildString {
            appendLine("pre: $preRaw")
            appendLine("rd_cmd 0x0500 <= ${Mt7601uProtocol.formatU32Hex(cmd)}: $cmdRaw")
            append("rd_val 0x0500 => ${Mt7601uProtocol.formatU32Hex(doneVal)} (bank=$gotBank, reg=$gotRegId, data=0x%02X): $postRaw".format(gotData))
        }
        if (gotBank != (bank and MT_RF_CSR_CFG_REG_BANK_MASK) ||
            gotRegId != (offset and MT_RF_CSR_CFG_REG_ID_MASK)
        ) {
            fullLog(
                LogLevel.ERROR,
                "mt7601u_rf_rr B$bank R$offset address echo mismatch (-ETIMEDOUT in Linux phy.c): got B$gotBank R$gotRegId",
                rawDetail,
            )
            throw Step9FailFastException(
                "MT_RF_CSR_CFG read B$bank R$offset",
                "Echo mismatch (-ETIMEDOUT): expected B$bank R$offset, got B$gotBank R$gotRegId (csr=${Mt7601uProtocol.formatU32Hex(doneVal)})",
            )
        }
        return gotData to rawDetail
    }

    private suspend fun pollRfKickClearFailFast(
        connection: UsbDeviceConnection,
        phaseLabel: String,
        fullLog: (LogLevel, String, String?) -> Unit,
        logFirstSuccess: Boolean,
    ): Pair<Int, String> {
        for (poll in 1..RF_CSR_KICK_POLL_ATTEMPTS) {
            val (csrVal, raw) = readRegisterWithRaw(
                connection = connection,
                registerName = "MT_RF_CSR_CFG ($phaseLabel poll #$poll)",
                offset = MT_RF_CSR_CFG,
                fullLog = fullLog,
                logToFull = logFirstSuccess && poll == 1,
            )
            if (!isRfKickBusy(csrVal)) {
                return csrVal to raw
            }
            delay(RF_CSR_KICK_POLL_DELAY_MS)
        }
        throw Step9FailFastException(
            "MT_RF_CSR_CFG (0x0500) $phaseLabel",
            "KICK bit (BIT(31)) did not clear after $RF_CSR_KICK_POLL_ATTEMPTS polls (-ETIMEDOUT)",
        )
    }

    private suspend fun readBbpR0SerialFailFast(
        connection: UsbDeviceConnection,
        label: String,
        fullLog: (LogLevel, String, String?) -> Unit,
    ): Pair<Int, String> {
        pollBbpNotBusyFailFast(connection, "$label pre", fullLog)
        val reqVal = Mt7601uBbpInitializer.buildBbpSerialReadCommand(Mt7601uBbpInitializer.MT_BBP_REG_VERSION)
        val (_, wrRaw) = writeReg32WithRaw(
            connection = connection,
            registerName = "MT_BBP_CSR_CFG ($label)",
            offset = Mt7601uBbpInitializer.MT_BBP_CSR_CFG,
            value = reqVal,
            fullLog = fullLog,
            logToFull = false,
        )
        val (doneVal, postRaw) = pollBbpNotBusyFailFast(connection, "$label post", fullLog)
        val byteVal = Mt7601uBbpInitializer.extractBbpValue(doneVal)
        return byteVal to "wr=$wrRaw | rd=${Mt7601uProtocol.formatU32Hex(doneVal)} ($postRaw)"
    }

    private suspend fun pollBbpNotBusyFailFast(
        connection: UsbDeviceConnection,
        phaseLabel: String,
        fullLog: (LogLevel, String, String?) -> Unit,
    ): Pair<Int, String> {
        for (poll in 1..Mt7601uBbpInitializer.BBP_CSR_BUSY_POLL_ATTEMPTS) {
            val (csrVal, raw) = readRegisterWithRaw(
                connection = connection,
                registerName = "MT_BBP_CSR_CFG ($phaseLabel poll #$poll)",
                offset = Mt7601uBbpInitializer.MT_BBP_CSR_CFG,
                fullLog = fullLog,
                logToFull = false,
            )
            if (!Mt7601uBbpInitializer.isBbpBusy(csrVal)) {
                return csrVal to raw
            }
            delay(Mt7601uBbpInitializer.BBP_CSR_BUSY_POLL_DELAY_MS)
        }
        throw Step9FailFastException(
            "MT_BBP_CSR_CFG (0x101C) $phaseLabel",
            "BUSY bit (BIT(17)) did not clear after ${Mt7601uBbpInitializer.BBP_CSR_BUSY_POLL_ATTEMPTS} polls",
        )
    }

    private fun readRegisterWithRaw(
        connection: UsbDeviceConnection,
        registerName: String,
        offset: Int,
        fullLog: (LogLevel, String, String?) -> Unit,
        logToFull: Boolean = true,
    ): Pair<Int, String> {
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
            val rawDetail = "bmRequestType=0xC0, bRequest=0x07, wValue=0x0000, wIndex=0x%04X, len=4".format(offset)
            fullLog(
                LogLevel.ERROR,
                "controlTransfer IN: $registerName (0x%04X) -> ret=$ret".format(offset),
                rawDetail,
            )
            throw Step9FailFastException(
                "$registerName (0x%04X) read".format(offset),
                "controlTransfer IN returned $ret",
            )
        }
        val rawSlice = buf.copyOfRange(0, ret.coerceAtMost(buf.size))
        if (ret != Mt7601uProtocol.MT_VEND_BUF_SIZE) {
            val rawDetail = "Raw=${ScsiBotProtocol.formatHex(rawSlice)}"
            fullLog(
                LogLevel.ERROR,
                "controlTransfer IN: $registerName (0x%04X) short read ret=$ret (expected 4)".format(offset),
                rawDetail,
            )
            throw Step9FailFastException(
                "$registerName (0x%04X) read".format(offset),
                "Short control read ret=$ret",
            )
        }
        val value = Mt7601uProtocol.decodeLe32(rawSlice)
        val rawDetail = "bmRequestType=0xC0, bRequest=0x07, wValue=0x0000, wIndex=0x%04X | Raw LE: ${ScsiBotProtocol.formatHex(rawSlice)}".format(offset)
        if (logToFull) {
            fullLog(
                LogLevel.RX,
                "controlTransfer IN: $registerName (0x%04X) = ${Mt7601uProtocol.formatU32Hex(value)} (ret=$ret)".format(offset),
                rawDetail,
            )
        }
        return value to rawDetail
    }

    private fun writeReg32WithRaw(
        connection: UsbDeviceConnection,
        registerName: String,
        offset: Int,
        value: Int,
        fullLog: (LogLevel, String, String?) -> Unit,
        logToFull: Boolean = true,
    ): Pair<Int, String> {
        val lo = value and 0xFFFF
        val hi = (value ushr 16) and 0xFFFF
        val valHex = Mt7601uProtocol.formatU32Hex(value)
        val rawLo = writeVendorSingleFailFast(
            connection = connection,
            label = "WRITE $registerName[lo]",
            wValue = lo,
            wIndex = offset,
            fullLog = fullLog,
            fullValueHex = valHex,
            logToFull = logToFull,
        )
        val rawHi = writeVendorSingleFailFast(
            connection = connection,
            label = "WRITE $registerName[hi]",
            wValue = hi,
            wIndex = offset + 2,
            fullLog = fullLog,
            fullValueHex = valHex,
            logToFull = logToFull,
        )
        return value to "$rawLo | $rawHi"
    }

    private fun writeVendorSingleFailFast(
        connection: UsbDeviceConnection,
        label: String,
        wValue: Int,
        wIndex: Int,
        fullLog: (LogLevel, String, String?) -> Unit,
        fullValueHex: String,
        logToFull: Boolean,
    ): String {
        val ret = connection.controlTransfer(
            Mt7601uProtocol.BM_REQUEST_TYPE_VENDOR_OUT,
            Mt7601uProtocol.MT_VEND_WRITE,
            wValue,
            wIndex,
            null,
            0,
            Mt7601uProtocol.MT_VEND_REQ_TOUT_MS,
        )
        val rawDetail = "bmRequestType=0x40, bRequest=0x02, wValue=0x%04X, wIndex=0x%04X, len=0".format(wValue, wIndex)
        if (ret < 0) {
            fullLog(
                LogLevel.ERROR,
                "$label (addr=0x%04X, val=$fullValueHex) -> ret=$ret".format(wIndex),
                rawDetail,
            )
            throw Step9FailFastException(
                "$label (0x%04X)".format(wIndex),
                "controlTransfer OUT returned $ret",
            )
        }
        if (logToFull) {
            fullLog(
                LogLevel.TX,
                "$label (addr=0x%04X, val=$fullValueHex) -> ret=$ret".format(wIndex),
                rawDetail,
            )
        }
        return rawDetail
    }
}
