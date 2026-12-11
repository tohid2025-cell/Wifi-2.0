package com.example.usb

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Step 8: MT7601U BBP initialization.
 * Follows Linux kernel drivers/net/wireless/mediatek/mt7601u/:
 *   - init.c: mt7601u_init_bbp() (calls mt7601u_wait_bbp_ready, then writes bbp_common_vals + bbp_chip_vals)
 *   - initvals.h: bbp_common_vals[] (16 entries) + bbp_chip_vals[] (150 entries)
 *   - regs.h / phy.c: MT_BBP_CSR_CFG (0x101C) serial CSR access (BUSY=BIT(17), READ=BIT(16))
 *
 * Scope restrictions:
 * - Writes bbp_common_vals + bbp_chip_vals using the working serial BBP CSR method:
 *     write = BUSY (0x00020000) | ((reg & 0xFF) << 8) | (val & 0xFF)
 *     read  = BUSY (0x00020000) | READ (0x00010000) | ((reg & 0xFF) << 8) == 0x00030000 | ((reg & 0xFF) << 8)
 * - Reads back and compares each register after write; mismatches are logged clearly but ignored
 *   (Linux mt7601u_write_reg_pairs does not read back or fail on read-back differences).
 * - Does NOT do RF init, RF calibration, channel setting, RX/TX, or radio enable.
 * - Verifies MT_MAC_SYS_CTRL (0x1004) starts and stays 0x00000000.
 */
object Mt7601uBbpInitializer {

    const val MT_BBP_CSR_CFG = 0x101C
    const val MT_BBP_CSR_CFG_VAL_MASK = 0x000000FF
    const val MT_BBP_CSR_CFG_REG_NUM_SHIFT = 8
    const val MT_BBP_CSR_CFG_READ = 1 shl 16          // 0x00010000
    const val MT_BBP_CSR_CFG_BUSY = 1 shl 17          // 0x00020000
    const val MT_BBP_CSR_CFG_SERIAL_READ_CMD = MT_BBP_CSR_CFG_BUSY or MT_BBP_CSR_CFG_READ // 0x00030000
    const val MT_BBP_REG_VERSION = 0

    const val BBP_CSR_BUSY_POLL_ATTEMPTS = 200
    const val BBP_CSR_BUSY_POLL_DELAY_MS = 1L

    const val REPLUG_AND_RELOAD_MESSAGE =
        "Unplug and replug the dongle, then run Steps 1..7 again."

    data class BbpRegEntry(
        val reg: Int,
        val value: Int,
        val sourceGroup: String,
    )

    /**
     * Exact bbp_common_vals[] (16 entries) from Linux drivers/net/wireless/mediatek/mt7601u/initvals.h.
     */
    val BBP_COMMON_VALS: List<BbpRegEntry> = listOf(
        BbpRegEntry(65, 0x2C, "bbp_common_vals"),
        BbpRegEntry(66, 0x38, "bbp_common_vals"),
        BbpRegEntry(68, 0x0B, "bbp_common_vals"),
        BbpRegEntry(69, 0x12, "bbp_common_vals"),
        BbpRegEntry(70, 0x0A, "bbp_common_vals"),
        BbpRegEntry(73, 0x10, "bbp_common_vals"),
        BbpRegEntry(81, 0x37, "bbp_common_vals"),
        BbpRegEntry(82, 0x62, "bbp_common_vals"),
        BbpRegEntry(83, 0x6A, "bbp_common_vals"),
        BbpRegEntry(84, 0x99, "bbp_common_vals"),
        BbpRegEntry(86, 0x00, "bbp_common_vals"),
        BbpRegEntry(91, 0x04, "bbp_common_vals"),
        BbpRegEntry(92, 0x00, "bbp_common_vals"),
        BbpRegEntry(103, 0x00, "bbp_common_vals"),
        BbpRegEntry(105, 0x05, "bbp_common_vals"),
        BbpRegEntry(106, 0x35, "bbp_common_vals"),
    )

    /**
     * Exact bbp_chip_vals[] (150 entries) from Linux drivers/net/wireless/mediatek/mt7601u/initvals.h.
     */
    val BBP_CHIP_VALS: List<BbpRegEntry> = listOf(
        BbpRegEntry(1, 0x04, "bbp_chip_vals"),
        BbpRegEntry(4, 0x40, "bbp_chip_vals"),
        BbpRegEntry(20, 0x06, "bbp_chip_vals"),
        BbpRegEntry(31, 0x08, "bbp_chip_vals"),
        // CCK Tx Control
        BbpRegEntry(178, 0xFF, "bbp_chip_vals"),
        // AGC/Sync controls
        BbpRegEntry(66, 0x14, "bbp_chip_vals"),
        BbpRegEntry(68, 0x8B, "bbp_chip_vals"),
        BbpRegEntry(69, 0x12, "bbp_chip_vals"),
        BbpRegEntry(70, 0x09, "bbp_chip_vals"),
        BbpRegEntry(73, 0x11, "bbp_chip_vals"),
        BbpRegEntry(75, 0x60, "bbp_chip_vals"),
        BbpRegEntry(76, 0x44, "bbp_chip_vals"),
        BbpRegEntry(84, 0x9A, "bbp_chip_vals"),
        BbpRegEntry(86, 0x38, "bbp_chip_vals"),
        BbpRegEntry(91, 0x07, "bbp_chip_vals"),
        BbpRegEntry(92, 0x02, "bbp_chip_vals"),
        // Rx Path Controls
        BbpRegEntry(99, 0x50, "bbp_chip_vals"),
        BbpRegEntry(101, 0x00, "bbp_chip_vals"),
        BbpRegEntry(103, 0xC0, "bbp_chip_vals"),
        BbpRegEntry(104, 0x92, "bbp_chip_vals"),
        BbpRegEntry(105, 0x3C, "bbp_chip_vals"),
        BbpRegEntry(106, 0x03, "bbp_chip_vals"),
        BbpRegEntry(128, 0x12, "bbp_chip_vals"),
        // Change RXWI content: Gain Report
        BbpRegEntry(142, 0x04, "bbp_chip_vals"),
        BbpRegEntry(143, 0x37, "bbp_chip_vals"),
        // Change RXWI content: Antenna Report
        BbpRegEntry(142, 0x03, "bbp_chip_vals"),
        BbpRegEntry(143, 0x99, "bbp_chip_vals"),
        // CCK Receiver Control
        BbpRegEntry(160, 0xEB, "bbp_chip_vals"),
        BbpRegEntry(161, 0xC4, "bbp_chip_vals"),
        BbpRegEntry(162, 0x77, "bbp_chip_vals"),
        BbpRegEntry(163, 0xF9, "bbp_chip_vals"),
        BbpRegEntry(164, 0x88, "bbp_chip_vals"),
        BbpRegEntry(165, 0x80, "bbp_chip_vals"),
        BbpRegEntry(166, 0xFF, "bbp_chip_vals"),
        BbpRegEntry(167, 0xE4, "bbp_chip_vals"),
        // Added AGC/GLRT registers accessed through R195 and R196
        BbpRegEntry(195, 0x00, "bbp_chip_vals"),
        BbpRegEntry(196, 0x00, "bbp_chip_vals"),
        BbpRegEntry(195, 0x01, "bbp_chip_vals"),
        BbpRegEntry(196, 0x04, "bbp_chip_vals"),
        BbpRegEntry(195, 0x02, "bbp_chip_vals"),
        BbpRegEntry(196, 0x20, "bbp_chip_vals"),
        BbpRegEntry(195, 0x03, "bbp_chip_vals"),
        BbpRegEntry(196, 0x0A, "bbp_chip_vals"),
        BbpRegEntry(195, 0x06, "bbp_chip_vals"),
        BbpRegEntry(196, 0x16, "bbp_chip_vals"),
        BbpRegEntry(195, 0x07, "bbp_chip_vals"),
        BbpRegEntry(196, 0x05, "bbp_chip_vals"),
        BbpRegEntry(195, 0x08, "bbp_chip_vals"),
        BbpRegEntry(196, 0x37, "bbp_chip_vals"),
        BbpRegEntry(195, 0x0A, "bbp_chip_vals"),
        BbpRegEntry(196, 0x15, "bbp_chip_vals"),
        BbpRegEntry(195, 0x0B, "bbp_chip_vals"),
        BbpRegEntry(196, 0x17, "bbp_chip_vals"),
        BbpRegEntry(195, 0x0C, "bbp_chip_vals"),
        BbpRegEntry(196, 0x06, "bbp_chip_vals"),
        BbpRegEntry(195, 0x0D, "bbp_chip_vals"),
        BbpRegEntry(196, 0x09, "bbp_chip_vals"),
        BbpRegEntry(195, 0x0E, "bbp_chip_vals"),
        BbpRegEntry(196, 0x05, "bbp_chip_vals"),
        BbpRegEntry(195, 0x0F, "bbp_chip_vals"),
        BbpRegEntry(196, 0x09, "bbp_chip_vals"),
        BbpRegEntry(195, 0x10, "bbp_chip_vals"),
        BbpRegEntry(196, 0x20, "bbp_chip_vals"),
        BbpRegEntry(195, 0x20, "bbp_chip_vals"),
        BbpRegEntry(196, 0x17, "bbp_chip_vals"),
        BbpRegEntry(195, 0x21, "bbp_chip_vals"),
        BbpRegEntry(196, 0x06, "bbp_chip_vals"),
        BbpRegEntry(195, 0x22, "bbp_chip_vals"),
        BbpRegEntry(196, 0x09, "bbp_chip_vals"),
        BbpRegEntry(195, 0x23, "bbp_chip_vals"),
        BbpRegEntry(196, 0x17, "bbp_chip_vals"),
        BbpRegEntry(195, 0x24, "bbp_chip_vals"),
        BbpRegEntry(196, 0x06, "bbp_chip_vals"),
        BbpRegEntry(195, 0x25, "bbp_chip_vals"),
        BbpRegEntry(196, 0x09, "bbp_chip_vals"),
        BbpRegEntry(195, 0x26, "bbp_chip_vals"),
        BbpRegEntry(196, 0x17, "bbp_chip_vals"),
        BbpRegEntry(195, 0x27, "bbp_chip_vals"),
        BbpRegEntry(196, 0x06, "bbp_chip_vals"),
        BbpRegEntry(195, 0x28, "bbp_chip_vals"),
        BbpRegEntry(196, 0x09, "bbp_chip_vals"),
        BbpRegEntry(195, 0x29, "bbp_chip_vals"),
        BbpRegEntry(196, 0x05, "bbp_chip_vals"),
        BbpRegEntry(195, 0x2A, "bbp_chip_vals"),
        BbpRegEntry(196, 0x09, "bbp_chip_vals"),
        BbpRegEntry(195, 0x80, "bbp_chip_vals"),
        BbpRegEntry(196, 0x8B, "bbp_chip_vals"),
        BbpRegEntry(195, 0x81, "bbp_chip_vals"),
        BbpRegEntry(196, 0x12, "bbp_chip_vals"),
        BbpRegEntry(195, 0x82, "bbp_chip_vals"),
        BbpRegEntry(196, 0x09, "bbp_chip_vals"),
        BbpRegEntry(195, 0x83, "bbp_chip_vals"),
        BbpRegEntry(196, 0x17, "bbp_chip_vals"),
        BbpRegEntry(195, 0x84, "bbp_chip_vals"),
        BbpRegEntry(196, 0x11, "bbp_chip_vals"),
        BbpRegEntry(195, 0x85, "bbp_chip_vals"),
        BbpRegEntry(196, 0x00, "bbp_chip_vals"),
        BbpRegEntry(195, 0x86, "bbp_chip_vals"),
        BbpRegEntry(196, 0x00, "bbp_chip_vals"),
        BbpRegEntry(195, 0x87, "bbp_chip_vals"),
        BbpRegEntry(196, 0x18, "bbp_chip_vals"),
        BbpRegEntry(195, 0x88, "bbp_chip_vals"),
        BbpRegEntry(196, 0x60, "bbp_chip_vals"),
        BbpRegEntry(195, 0x89, "bbp_chip_vals"),
        BbpRegEntry(196, 0x44, "bbp_chip_vals"),
        BbpRegEntry(195, 0x8A, "bbp_chip_vals"),
        BbpRegEntry(196, 0x8B, "bbp_chip_vals"),
        BbpRegEntry(195, 0x8B, "bbp_chip_vals"),
        BbpRegEntry(196, 0x8B, "bbp_chip_vals"),
        BbpRegEntry(195, 0x8C, "bbp_chip_vals"),
        BbpRegEntry(196, 0x8B, "bbp_chip_vals"),
        BbpRegEntry(195, 0x8D, "bbp_chip_vals"),
        BbpRegEntry(196, 0x8B, "bbp_chip_vals"),
        BbpRegEntry(195, 0x8E, "bbp_chip_vals"),
        BbpRegEntry(196, 0x09, "bbp_chip_vals"),
        BbpRegEntry(195, 0x8F, "bbp_chip_vals"),
        BbpRegEntry(196, 0x09, "bbp_chip_vals"),
        BbpRegEntry(195, 0x90, "bbp_chip_vals"),
        BbpRegEntry(196, 0x09, "bbp_chip_vals"),
        BbpRegEntry(195, 0x91, "bbp_chip_vals"),
        BbpRegEntry(196, 0x09, "bbp_chip_vals"),
        BbpRegEntry(195, 0x92, "bbp_chip_vals"),
        BbpRegEntry(196, 0x11, "bbp_chip_vals"),
        BbpRegEntry(195, 0x93, "bbp_chip_vals"),
        BbpRegEntry(196, 0x11, "bbp_chip_vals"),
        BbpRegEntry(195, 0x94, "bbp_chip_vals"),
        BbpRegEntry(196, 0x11, "bbp_chip_vals"),
        BbpRegEntry(195, 0x95, "bbp_chip_vals"),
        BbpRegEntry(196, 0x11, "bbp_chip_vals"),
        // PPAD
        BbpRegEntry(47, 0x80, "bbp_chip_vals"),
        BbpRegEntry(60, 0x80, "bbp_chip_vals"),
        BbpRegEntry(150, 0xD2, "bbp_chip_vals"),
        BbpRegEntry(151, 0x32, "bbp_chip_vals"),
        BbpRegEntry(152, 0x23, "bbp_chip_vals"),
        BbpRegEntry(153, 0x41, "bbp_chip_vals"),
        BbpRegEntry(154, 0x00, "bbp_chip_vals"),
        BbpRegEntry(155, 0x4F, "bbp_chip_vals"),
        BbpRegEntry(253, 0x7E, "bbp_chip_vals"),
        BbpRegEntry(195, 0x30, "bbp_chip_vals"),
        BbpRegEntry(196, 0x32, "bbp_chip_vals"),
        BbpRegEntry(195, 0x31, "bbp_chip_vals"),
        BbpRegEntry(196, 0x23, "bbp_chip_vals"),
        BbpRegEntry(195, 0x32, "bbp_chip_vals"),
        BbpRegEntry(196, 0x45, "bbp_chip_vals"),
        BbpRegEntry(195, 0x35, "bbp_chip_vals"),
        BbpRegEntry(196, 0x4A, "bbp_chip_vals"),
        BbpRegEntry(195, 0x36, "bbp_chip_vals"),
        BbpRegEntry(196, 0x5A, "bbp_chip_vals"),
        BbpRegEntry(195, 0x37, "bbp_chip_vals"),
        BbpRegEntry(196, 0x5A, "bbp_chip_vals"),
    )

    val BBP_INIT_TABLE: List<BbpRegEntry> = BBP_COMMON_VALS + BBP_CHIP_VALS

    fun buildBbpSerialWriteCommand(bbpReg: Int, value: Int): Int {
        return MT_BBP_CSR_CFG_BUSY or
            ((bbpReg and 0xFF) shl MT_BBP_CSR_CFG_REG_NUM_SHIFT) or
            (value and MT_BBP_CSR_CFG_VAL_MASK)
    }

    fun buildBbpSerialReadCommand(bbpReg: Int): Int {
        return MT_BBP_CSR_CFG_SERIAL_READ_CMD or
            ((bbpReg and 0xFF) shl MT_BBP_CSR_CFG_REG_NUM_SHIFT)
    }

    fun extractBbpValue(csrValue: Int): Int = csrValue and MT_BBP_CSR_CFG_VAL_MASK

    fun isBbpBusy(csrValue: Int): Boolean = (csrValue and MT_BBP_CSR_CFG_BUSY) != 0

    fun isBbpVersionReady(bbpR0: Int): Boolean {
        val u8 = bbpR0 and 0xFF
        return u8 != 0x00 && u8 != 0xFF
    }

    fun formatCompactRegLine(
        index1Based: Int,
        totalCount: Int,
        bbpReg: Int,
        writtenValue: Int,
        readBackValue: Int,
    ): String {
        val regNum = bbpReg and 0xFF
        val wrVal = writtenValue and 0xFF
        val rdVal = readBackValue and 0xFF
        return if (wrVal == rdVal) {
            "[%02d/%d] BBP R%d <= 0x%02X OK".format(index1Based, totalCount, regNum, wrVal)
        } else {
            "[%02d/%d] BBP R%d <= 0x%02X MISMATCH (read=0x%02X, ignored)".format(
                index1Based,
                totalCount,
                regNum,
                wrVal,
                rdVal,
            )
        }
    }

    private class Step8FailFastException(
        val stepOrRegister: String,
        val detail: String,
    ) : Exception("$stepOrRegister: $detail")

    sealed interface BbpInitOutcome {
        data class Completed(val result: Mt7601uBbpInitResult) : BbpInitOutcome
        data class FirmwareNotRunning(val comReg0Value: Int?) : BbpInitOutcome
        data class FailFastError(
            val stepOrRegister: String,
            val detail: String,
            val message: String = REPLUG_AND_RELOAD_MESSAGE,
        ) : BbpInitOutcome
    }

    suspend fun initBbp(
        manager: UsbManager,
        device: UsbDevice,
        log: (LogLevel, String, String?) -> Unit,
        fullLog: (LogLevel, String, String?) -> Unit = log,
    ): BbpInitOutcome = withContext(Dispatchers.IO) {
        var connection: UsbDeviceConnection? = null
        var claimedInterface: UsbInterface? = null
        var bbpR0 = 0
        var writtenCount = 0
        val mismatches = mutableListOf<Mt7601uBbpRegMismatch>()
        var macSysCtrlFinal = -1

        fun emitBoth(level: LogLevel, title: String, detail: String?) {
            log(level, title, detail)
            if (fullLog !== log) fullLog(level, title, detail)
        }

        fun emitStep8Summary(
            passed: Boolean,
            keyLine2: String,
            keyLine3: String,
            statusLine4: String,
            errorCode: String,
        ) {
            val (sTitle, sDetail) = StepLogFormatter.formatFiveLineStepSummary(
                step = 8,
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
                emitStep8Summary(false, "RegsWritten=0/${BBP_INIT_TABLE.size}", "Mismatches=0", "BBP_R0=N/A | MAC_SYS_CTRL=N/A", err)
                return@withContext BbpInitOutcome.FailFastError("USB interface check", err)
            }

            val intf0 = device.getInterface(0)
            emitBoth(
                LogLevel.STEP,
                "Step 8.1: Open 148F:7601 & claim interface 0 (initvals.h: bbp_common_vals=${BBP_COMMON_VALS.size} + bbp_chip_vals=${BBP_CHIP_VALS.size})",
                null,
            )

            connection = manager.openDevice(device)
            if (connection == null) {
                val err = "openDevice() returned null"
                emitStep8Summary(false, "RegsWritten=0/${BBP_INIT_TABLE.size}", "Mismatches=0", "BBP_R0=N/A | MAC_SYS_CTRL=N/A", err)
                return@withContext BbpInitOutcome.FailFastError("openDevice()", err)
            }
            val claimed = connection.claimInterface(intf0, true)
            fullLog(LogLevel.INFO, "claimInterface(0, force=true) -> $claimed", null)
            if (!claimed) {
                val err = "claimInterface(0, force=true) returned false"
                emitStep8Summary(false, "RegsWritten=0/${BBP_INIT_TABLE.size}", "Mismatches=0", "BBP_R0=N/A | MAC_SYS_CTRL=N/A", err)
                return@withContext BbpInitOutcome.FailFastError("claimInterface(0, force=true)", err)
            }
            claimedInterface = intf0

            // Step 8.2: Verify COM_REG0 == 1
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
                emitStep8Summary(
                    passed = false,
                    keyLine2 = "RegsWritten=0/${BBP_INIT_TABLE.size}",
                    keyLine3 = "Mismatches=0 | Firmware not running ($errCode != 0x00000001)",
                    statusLine4 = "BBP_R0=N/A | MAC_SYS_CTRL=N/A",
                    errorCode = errCode,
                )
                return@withContext BbpInitOutcome.FirmwareNotRunning(comReg0)
            }

            // Step 8.3: Verify MAC_SYS_CTRL == 0x00000000 (RF/RX/TX must remain disabled) and BBP R0 ready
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
                throw Step8FailFastException(
                    "MT_MAC_SYS_CTRL (0x1004)",
                    "Expected 0x00000000 (RF/RX/TX OFF) before BBP init, got $hex",
                )
            }
            log(LogLevel.RX, "MT_MAC_SYS_CTRL 0x1004 => 0x00000000 (RF/RX/TX OFF) OK", null)

            val (r0Val, r0Raw) = readBbpSerialFailFast(
                connection = connection,
                bbpReg = MT_BBP_REG_VERSION,
                label = "BBP R0 pre-check",
                fullLog = fullLog,
                logFullDetail = true,
            )
            bbpR0 = r0Val
            if (!isBbpVersionReady(bbpR0)) {
                val r0Hex = "0x%02X".format(bbpR0)
                log(LogLevel.ERROR, "BBP R0 => $r0Hex FAIL (not ready; run Step 7 first)", r0Raw)
                throw Step8FailFastException(
                    "BBP R0 ready check",
                    "BBP R0 read $r0Hex (run Step 7 first)",
                )
            }
            log(LogLevel.RX, "BBP R0 => 0x%02X (serial 0x00030000) OK".format(bbpR0), null)

            // Step 8.4: Write bbp_common_vals + bbp_chip_vals via serial BBP CSR, read back & compare
            val total = BBP_INIT_TABLE.size
            emitBoth(
                LogLevel.STEP,
                "Step 8.2: Write $total BBP registers (${BBP_COMMON_VALS.size} common + ${BBP_CHIP_VALS.size} chip) via serial CSR 0x101C + read-back",
                null,
            )

            for ((idx, entry) in BBP_INIT_TABLE.withIndex()) {
                val writeCmd = buildBbpSerialWriteCommand(entry.reg, entry.value)
                val (_, wrRaw) = writeReg32WithRaw(
                    connection = connection,
                    registerName = "BBP R${entry.reg} (${entry.sourceGroup} [${idx + 1}/$total])",
                    offset = MT_BBP_CSR_CFG,
                    value = writeCmd,
                    fullLog = fullLog,
                    logToFull = idx == 0 || idx == total - 1,
                )
                // Wait until BUSY clears after serial write before issuing read-back
                pollBbpNotBusyFailFast(
                    connection = connection,
                    phaseLabel = "post-write R${entry.reg}",
                    fullLog = fullLog,
                    logFirstSuccess = idx == 0,
                )
                writtenCount++

                val (readBackVal, rdRaw) = readBbpSerialFailFast(
                    connection = connection,
                    bbpReg = entry.reg,
                    label = "verify R${entry.reg} [${idx + 1}/$total]",
                    fullLog = fullLog,
                    logFullDetail = idx == 0 || idx == total - 1,
                )

                val matched = (readBackVal and 0xFF) == (entry.value and 0xFF)
                val line = formatCompactRegLine(
                    index1Based = idx + 1,
                    totalCount = total,
                    bbpReg = entry.reg,
                    writtenValue = entry.value,
                    readBackValue = readBackVal,
                )

                if (matched) {
                    log(LogLevel.TX, line, null)
                    fullLog(
                        LogLevel.TX,
                        line,
                        if (idx == 0 || idx == total - 1) "wr: $wrRaw\nrd: $rdRaw" else null,
                    )
                } else {
                    mismatches += Mt7601uBbpRegMismatch(
                        index = idx + 1,
                        bbpReg = entry.reg,
                        writtenValue = entry.value,
                        readBackValue = readBackVal,
                        sourceGroup = entry.sourceGroup,
                    )
                    val rawCombined = "group=${entry.sourceGroup} | wr_cmd=${Mt7601uProtocol.formatU32Hex(writeCmd)} ($wrRaw)\nrd: $rdRaw"
                    emitBoth(LogLevel.WARN, line, rawCombined)
                }
            }

            // Step 8.5: Re-read MAC_SYS_CTRL and BBP R0 to confirm RX/TX/RF stayed OFF
            val (postMacCtrl, postMacRaw) = readRegisterWithRaw(
                connection = connection,
                registerName = "MT_MAC_SYS_CTRL (post-BBP verify)",
                offset = Mt7601uMacInitializer.MT_MAC_SYS_CTRL,
                fullLog = fullLog,
            )
            macSysCtrlFinal = postMacCtrl
            val postMacHex = Mt7601uProtocol.formatU32Hex(postMacCtrl)
            if (postMacCtrl != 0x00000000) {
                log(LogLevel.ERROR, "MT_MAC_SYS_CTRL 0x1004 => $postMacHex FAIL (changed from 0x00000000)", postMacRaw)
                throw Step8FailFastException(
                    "MT_MAC_SYS_CTRL (0x1004) post-check",
                    "Changed unexpectedly to $postMacHex",
                )
            }
            log(LogLevel.RX, "MT_MAC_SYS_CTRL 0x1004 => 0x00000000 (RF/RX/TX=OFF verified)", postMacRaw)

            val (postR0, _) = readBbpSerialFailFast(
                connection = connection,
                bbpReg = MT_BBP_REG_VERSION,
                label = "BBP R0 post-check",
                fullLog = fullLog,
                logFullDetail = false,
            )
            if (isBbpVersionReady(postR0)) {
                bbpR0 = postR0
            }

            val mismatchNote = if (mismatches.isEmpty()) {
                "Mismatches=0"
            } else {
                "Mismatches=${mismatches.size} (ignored per Linux mt7601u)"
            }
            val errCode = if (mismatches.isEmpty()) "NONE" else "MISMATCH_IGNORED(${mismatches.size})"
            val headline = "BBP init OK ($writtenCount/$total regs)"

            emitStep8Summary(
                passed = true,
                keyLine2 = "RegsWritten=$writtenCount/$total (common=${BBP_COMMON_VALS.size}, chip=${BBP_CHIP_VALS.size})",
                keyLine3 = mismatchNote,
                statusLine4 = "BBP_R0=0x%02X | MAC_SYS_CTRL=$postMacHex (RF/RX/TX=OFF)".format(bbpR0),
                errorCode = errCode,
            )

            BbpInitOutcome.Completed(
                Mt7601uBbpInitResult(
                    bbpVersionByte = bbpR0,
                    commonCount = BBP_COMMON_VALS.size,
                    chipCount = BBP_CHIP_VALS.size,
                    registersWritten = writtenCount,
                    mismatches = mismatches,
                    macSysCtrlValue = macSysCtrlFinal,
                    summaryHeadline = headline,
                ),
            )
        } catch (e: Step8FailFastException) {
            val macHex = if (macSysCtrlFinal == -1) "N/A" else Mt7601uProtocol.formatU32Hex(macSysCtrlFinal)
            val r0Str = if (bbpR0 == 0) "0x00" else "0x%02X".format(bbpR0)
            emitBoth(
                LogLevel.ERROR,
                "FAIL-FAST: ${e.stepOrRegister} failed — ${e.detail}",
                REPLUG_AND_RELOAD_MESSAGE,
            )
            emitStep8Summary(
                passed = false,
                keyLine2 = "RegsWritten=$writtenCount/${BBP_INIT_TABLE.size} (failed at ${e.stepOrRegister})",
                keyLine3 = "Mismatches=${mismatches.size}",
                statusLine4 = "BBP_R0=$r0Str | MAC_SYS_CTRL=$macHex",
                errorCode = e.detail,
            )
            BbpInitOutcome.FailFastError(
                stepOrRegister = e.stepOrRegister,
                detail = e.detail,
                message = REPLUG_AND_RELOAD_MESSAGE,
            )
        } catch (e: Exception) {
            val detail = e.message ?: e::class.java.simpleName
            val macHex = if (macSysCtrlFinal == -1) "N/A" else Mt7601uProtocol.formatU32Hex(macSysCtrlFinal)
            val r0Str = if (bbpR0 == 0) "0x00" else "0x%02X".format(bbpR0)
            emitBoth(
                LogLevel.ERROR,
                "Step 8 exception: $detail",
                REPLUG_AND_RELOAD_MESSAGE,
            )
            emitStep8Summary(
                passed = false,
                keyLine2 = "RegsWritten=$writtenCount/${BBP_INIT_TABLE.size} (exception)",
                keyLine3 = "Mismatches=${mismatches.size}",
                statusLine4 = "BBP_R0=$r0Str | MAC_SYS_CTRL=$macHex",
                errorCode = detail,
            )
            BbpInitOutcome.FailFastError(
                stepOrRegister = "Exception",
                detail = detail,
                message = REPLUG_AND_RELOAD_MESSAGE,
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

    private suspend fun readBbpSerialFailFast(
        connection: UsbDeviceConnection,
        bbpReg: Int,
        label: String,
        fullLog: (LogLevel, String, String?) -> Unit,
        logFullDetail: Boolean,
    ): Pair<Int, String> {
        val (_, preRaw) = pollBbpNotBusyFailFast(
            connection = connection,
            phaseLabel = "$label pre-cmd",
            fullLog = fullLog,
            logFirstSuccess = logFullDetail,
        )
        val reqVal = buildBbpSerialReadCommand(bbpReg)
        val (_, writeRaw) = writeReg32WithRaw(
            connection = connection,
            registerName = "MT_BBP_CSR_CFG (read R$bbpReg, $label)",
            offset = MT_BBP_CSR_CFG,
            value = reqVal,
            fullLog = fullLog,
            logToFull = logFullDetail,
        )
        val (doneVal, postRaw) = pollBbpNotBusyFailFast(
            connection = connection,
            phaseLabel = "$label post-cmd",
            fullLog = fullLog,
            logFirstSuccess = logFullDetail,
        )
        val byteVal = extractBbpValue(doneVal)
        val rawDetail = buildString {
            appendLine("pre: $preRaw")
            appendLine("rd_cmd 0x101C <= ${Mt7601uProtocol.formatU32Hex(reqVal)}: $writeRaw")
            append("rd_val 0x101C => ${Mt7601uProtocol.formatU32Hex(doneVal)} (R$bbpReg=0x%02X): $postRaw".format(byteVal))
        }
        return byteVal to rawDetail
    }

    private suspend fun pollBbpNotBusyFailFast(
        connection: UsbDeviceConnection,
        phaseLabel: String,
        fullLog: (LogLevel, String, String?) -> Unit,
        logFirstSuccess: Boolean,
    ): Pair<Int, String> {
        for (poll in 1..BBP_CSR_BUSY_POLL_ATTEMPTS) {
            val (csrVal, raw) = readRegisterWithRaw(
                connection = connection,
                registerName = "MT_BBP_CSR_CFG ($phaseLabel poll #$poll)",
                offset = MT_BBP_CSR_CFG,
                fullLog = fullLog,
                logToFull = logFirstSuccess && poll == 1,
            )
            if (!isBbpBusy(csrVal)) {
                return csrVal to raw
            }
            delay(BBP_CSR_BUSY_POLL_DELAY_MS)
        }
        throw Step8FailFastException(
            "MT_BBP_CSR_CFG (0x101C) $phaseLabel",
            "BUSY bit (BIT(17)) did not clear after $BBP_CSR_BUSY_POLL_ATTEMPTS polls",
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
            throw Step8FailFastException(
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
            throw Step8FailFastException(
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
            throw Step8FailFastException(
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
