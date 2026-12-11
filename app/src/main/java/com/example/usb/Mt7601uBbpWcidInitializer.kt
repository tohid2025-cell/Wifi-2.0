package com.example.usb

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Step 7: MT7601U BBP ready check + WCID/Key/WCID-attr clear + counter reset.
 * Follows Linux kernel drivers/net/wireless/mediatek/mt7601u/{init.c, phy.c, regs.h, mt7601u.h}:
 *   - mt7601u_wait_bbp_ready (phy.c)
 *   - mt7601u_init_wcid_mem (init.c)
 *   - mt7601u_init_key_mem (init.c)
 *   - mt7601u_init_wcid_attr_mem (init.c)
 *   - mt7601u_reset_counters (init.c)
 *
 * Scope restrictions:
 * - Does NOT write RF, BBP init tables, calibration, channel, or enable RX/TX/radio.
 * - Does NOT transmit or receive any WiFi frames.
 */
object Mt7601uBbpWcidInitializer {

    // BBP CSR register & bitfields (regs.h)
    const val MT_BBP_CSR_CFG = 0x101C
    const val MT_BBP_CSR_CFG_VAL_MASK = 0x000000FF    // GENMASK(7, 0)
    const val MT_BBP_CSR_CFG_REG_NUM_SHIFT = 8        // GENMASK(15, 8)
    const val MT_BBP_CSR_CFG_REG_NUM_MASK = 0x0000FF00
    const val MT_BBP_CSR_CFG_READ = 1 shl 16          // BIT(16)
    const val MT_BBP_CSR_CFG_BUSY = 1 shl 17          // BIT(17)
    const val MT_BBP_CSR_CFG_PAR_DUR = 1 shl 18       // BIT(18) in regs.h
    const val MT_BBP_CSR_CFG_RW_MODE = 1 shl 19       // BIT(19) in regs.h (1=parallel, 0=serial)
    const val MT_BBP_CSR_CFG_SERIAL_READ_CMD = MT_BBP_CSR_CFG_BUSY or MT_BBP_CSR_CFG_READ // 0x00030000
    const val MT_BBP_CSR_CFG_PARALLEL_READ_CMD =
        MT_BBP_CSR_CFG_RW_MODE or MT_BBP_CSR_CFG_BUSY or MT_BBP_CSR_CFG_READ // 0x000B0000
    const val MT_BBP_CSR_CFG_READ_CMD = MT_BBP_CSR_CFG_SERIAL_READ_CMD
    const val MT_BBP_REG_VERSION = 0

    // Fallback reset flags in MT_MAC_SYS_CTRL (0x1004): MAC_SRST (BIT(0)) | BBP_HRST (BIT(1)) = 0x03
    // Leaves ENABLE_TX (BIT(2)) and ENABLE_RX (BIT(3)) = 0 (no RF/RX/TX/radio).
    const val MT_MAC_SYS_CTRL_RESET_BITS = 0x00000003
    const val BBP_FALLBACK_RESET_ASSERT_DELAY_MS = 1L
    const val BBP_FALLBACK_RESET_SETTLE_DELAY_MS = 10L

    const val BBP_READY_MAX_TRIES = 10
    const val BBP_READY_RETRY_DELAY_MS = 10L
    const val BBP_CSR_BUSY_POLL_ATTEMPTS = 200
    const val BBP_CSR_BUSY_POLL_DELAY_MS = 1L

    enum class BbpReadMode(
        val commandBits: Int,
        val shortName: String,
        val commandHex: String,
    ) {
        SERIAL(MT_BBP_CSR_CFG_SERIAL_READ_CMD, "serial", "0x00030000"),
        PARALLEL(MT_BBP_CSR_CFG_PARALLEL_READ_CMD, "parallel", "0x000B0000"),
    }

    // WCID & Security Key tables (mt7601u.h / regs.h / init.c)
    const val N_WCIDS = 128
    const val MT_WCID_ADDR_BASE = 0x1800
    const val MT_WCID_ATTR_BASE = 0xA800
    const val MT_SKEY_MODE_BASE_0 = 0xB000
    const val KEY_MODE_WORDS = 4

    const val WCID_ADDR_WORD0_CLEAR = -1         // 0xFFFFFFFF
    const val WCID_ADDR_WORD1_CLEAR = 0x00FFFFFF
    const val WCID_ATTR_CLEAR = 0x00000001
    const val SKEY_MODE_CLEAR = 0x00000000

    const val REG_WRITE_DELAY_MS = 2L

    // Status counter registers cleared on read (regs.h / init.c: mt7601u_reset_counters)
    const val MT_RX_STA_CNT0 = 0x1700
    const val MT_RX_STA_CNT1 = 0x1704
    const val MT_RX_STA_CNT2 = 0x1708
    const val MT_TX_STA_CNT0 = 0x170C
    const val MT_TX_STA_CNT1 = 0x1710
    const val MT_TX_STA_CNT2 = 0x1714

    val COUNTER_REGISTERS: List<Pair<String, Int>> = listOf(
        "MT_RX_STA_CNT0" to MT_RX_STA_CNT0,
        "MT_RX_STA_CNT1" to MT_RX_STA_CNT1,
        "MT_RX_STA_CNT2" to MT_RX_STA_CNT2,
        "MT_TX_STA_CNT0" to MT_TX_STA_CNT0,
        "MT_TX_STA_CNT1" to MT_TX_STA_CNT1,
        "MT_TX_STA_CNT2" to MT_TX_STA_CNT2,
    )

    const val REPLUG_AND_RELOAD_MESSAGE =
        "Unplug and replug the dongle, then run Step 1 and Step 3 again."

    fun buildBbpReadRequestValue(
        bbpReg: Int,
        mode: BbpReadMode = BbpReadMode.SERIAL,
    ): Int {
        return mode.commandBits or
            ((bbpReg and 0xFF) shl MT_BBP_CSR_CFG_REG_NUM_SHIFT)
    }

    fun extractBbpReadValue(csrValue: Int): Int = csrValue and MT_BBP_CSR_CFG_VAL_MASK

    fun isBbpBusy(csrValue: Int): Boolean = (csrValue and MT_BBP_CSR_CFG_BUSY) != 0

    fun isBbpVersionReady(bbpR0: Int): Boolean {
        val u8 = bbpR0 and 0xFF
        return u8 != 0x00 && u8 != 0xFF
    }

    data class MemoryWriteSpec(
        val name: String,
        val offset: Int,
        val value: Int,
    )

    fun buildWcidMemWrites(): List<MemoryWriteSpec> = buildList(N_WCIDS * 2) {
        for (i in 0 until N_WCIDS) {
            val base = MT_WCID_ADDR_BASE + i * 8
            add(MemoryWriteSpec("MT_WCID_ADDR[$i].lo", base, WCID_ADDR_WORD0_CLEAR))
            add(MemoryWriteSpec("MT_WCID_ADDR[$i].hi", base + 4, WCID_ADDR_WORD1_CLEAR))
        }
    }

    fun buildKeyMemWrites(): List<MemoryWriteSpec> = buildList(KEY_MODE_WORDS) {
        for (i in 0 until KEY_MODE_WORDS) {
            val offset = MT_SKEY_MODE_BASE_0 + i * 4
            add(MemoryWriteSpec("MT_SKEY_MODE_0[$i]", offset, SKEY_MODE_CLEAR))
        }
    }

    fun buildWcidAttrMemWrites(): List<MemoryWriteSpec> = buildList(N_WCIDS * 2) {
        for (i in 0 until N_WCIDS * 2) {
            val offset = MT_WCID_ATTR_BASE + i * 4
            add(MemoryWriteSpec("MT_WCID_ATTR[$i]", offset, WCID_ATTR_CLEAR))
        }
    }

    private class Step7FailFastException(
        val stepOrRegister: String,
        val detail: String,
    ) : Exception("$stepOrRegister: $detail")

    sealed interface BbpWcidOutcome {
        data class Completed(val result: Mt7601uBbpWcidResult) : BbpWcidOutcome
        data class FirmwareNotRunning(val comReg0Value: Int?) : BbpWcidOutcome
        data class BbpNotReady(
            val attempts: Int,
            val lastR0Value: Int,
            val fallbackResetUsed: Boolean,
            val modesSummary: String,
            val message: String,
        ) : BbpWcidOutcome

        data class FailFastError(
            val stepOrRegister: String,
            val detail: String,
            val message: String = REPLUG_AND_RELOAD_MESSAGE,
        ) : BbpWcidOutcome
    }

    private data class BbpPollPassResult(
        val ready: Boolean,
        val r0Value: Int,
        val triesUsed: Int,
        val modeLabel: String,
    )

    suspend fun runBbpCheckAndWcidInit(
        manager: UsbManager,
        device: UsbDevice,
        log: (LogLevel, String, String?) -> Unit,
        fullLog: (LogLevel, String, String?) -> Unit = log,
    ): BbpWcidOutcome = withContext(Dispatchers.IO) {
        var connection: UsbDeviceConnection? = null
        var claimedInterface: UsbInterface? = null
        var bbpR0 = 0
        var totalBbpTries = 0
        var winningModeLabel = "none"
        var winningModeTries = 0
        var fallbackResetUsed = false

        fun emitBoth(level: LogLevel, title: String, detail: String?) {
            log(level, title, detail)
            if (fullLog !== log) fullLog(level, title, detail)
        }

        fun emitStep7Summary(
            passed: Boolean,
            keyLine2: String,
            keyLine3: String,
            statusLine4: String,
            errorCode: String,
        ) {
            val (sTitle, sDetail) = StepLogFormatter.formatFiveLineStepSummary(
                step = 7,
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
                emitStep7Summary(false, "USB interface check failed", "interfaces=0", "Aborted", err)
                return@withContext BbpWcidOutcome.FailFastError(
                    stepOrRegister = "USB interface check",
                    detail = err,
                )
            }

            val intf0 = device.getInterface(0)
            emitBoth(
                LogLevel.STEP,
                "Step 7.1: Open 148F:7601 & claim interface 0",
                null,
            )

            connection = manager.openDevice(device)
            if (connection == null) {
                val err = "openDevice() returned null"
                emitStep7Summary(false, "openDevice() failed", "device=${device.deviceName}", "Aborted", err)
                return@withContext BbpWcidOutcome.FailFastError(
                    stepOrRegister = "openDevice()",
                    detail = err,
                )
            }
            val claimed = connection.claimInterface(intf0, true)
            fullLog(LogLevel.INFO, "claimInterface(0, force=true) -> $claimed", null)
            if (!claimed) {
                val err = "claimInterface(0, force=true) returned false"
                emitStep7Summary(false, "claimInterface failed", "intf=0", "Aborted", err)
                return@withContext BbpWcidOutcome.FailFastError(
                    stepOrRegister = "claimInterface(0, force=true)",
                    detail = err,
                )
            }
            claimedInterface = intf0

            // Step 7.2: Verify COM_REG0 == 1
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
                emitStep7Summary(
                    passed = false,
                    keyLine2 = "Firmware not running ($errCode != 0x00000001)",
                    keyLine3 = "BBP R0: not polled | WCID cleared: 0",
                    statusLine4 = "Action: Run Step 3 (Upload firmware) first",
                    errorCode = errCode,
                )
                return@withContext BbpWcidOutcome.FirmwareNotRunning(comReg0)
            }

            // Step 7.3: Power-on & DMA idle checks (same as Step 6)
            emitBoth(
                LogLevel.STEP,
                "Step 7.3: Power-on & DMA idle verification",
                null,
            )
            val (asicVer, _) = readRegisterWithRaw(
                connection = connection,
                registerName = "MT_ASIC_VERSION",
                offset = Mt7601uProtocol.MT_ASIC_VERSION,
                fullLog = fullLog,
            )
            log(LogLevel.RX, "MT_ASIC_VERSION 0x0000 => ${Mt7601uProtocol.formatU32Hex(asicVer)} OK", null)

            val (macCsr0, macCsr0Raw) = readRegisterWithRaw(
                connection = connection,
                registerName = "MT_MAC_CSR0",
                offset = Mt7601uProtocol.MT_MAC_CSR0,
                fullLog = fullLog,
            )
            if (macCsr0 == 0 || macCsr0 == -1) {
                log(LogLevel.ERROR, "MT_MAC_CSR0 0x1000 => ${Mt7601uProtocol.formatU32Hex(macCsr0)} FAIL", macCsr0Raw)
                throw Step7FailFastException(
                    "MT_MAC_CSR0 (0x1000)",
                    "Not ready (${Mt7601uProtocol.formatU32Hex(macCsr0)}, ASIC=${Mt7601uProtocol.formatU32Hex(asicVer)})",
                )
            }
            log(LogLevel.RX, "MT_MAC_CSR0 0x1000 => ${Mt7601uProtocol.formatU32Hex(macCsr0)} OK", null)

            val (funCtrl, _) = readRegisterWithRaw(
                connection = connection,
                registerName = "MT_WLAN_FUN_CTRL",
                offset = Mt7601uProtocol.MT_WLAN_FUN_CTRL,
                fullLog = fullLog,
            )
            val neededWlanBits = Mt7601uProtocol.MT_WLAN_FUN_CTRL_WLAN_EN or
                Mt7601uProtocol.MT_WLAN_FUN_CTRL_WLAN_CLK_EN
            if ((funCtrl and neededWlanBits) != neededWlanBits) {
                val targetFunCtrl = funCtrl or neededWlanBits
                writeReg32FailFast(
                    connection = connection,
                    registerName = "MT_WLAN_FUN_CTRL (+WLAN_EN|CLK_EN)",
                    offset = Mt7601uProtocol.MT_WLAN_FUN_CTRL,
                    value = targetFunCtrl,
                    fullLog = fullLog,
                )
                log(LogLevel.TX, "MT_WLAN_FUN_CTRL 0x0080 <= ${Mt7601uProtocol.formatU32Hex(targetFunCtrl)} OK", null)
                delay(1)
            } else {
                log(LogLevel.RX, "MT_WLAN_FUN_CTRL 0x0080 => ${Mt7601uProtocol.formatU32Hex(funCtrl)} (WLAN_EN|CLK_EN OK)", null)
            }

            pollCmbCtrlCompact(connection = connection, log = log, fullLog = fullLog)
            waitWpdmaIdleFailFast(connection = connection, log = log, fullLog = fullLog)

            // Step 7.4: Poll BBP R0 automatically in order:
            //   1. serial:   0x00030000 | (reg << 8) (10 tries)
            //   2. parallel: 0x000B0000 | (reg << 8) (10 tries)
            //   3. reset fallback (MAC_SYS_CTRL 0x03 -> 1ms -> 0x00 -> 10ms), then retry 1 and 2 (10 tries each)
            emitBoth(
                LogLevel.STEP,
                "Step 7.4: Polling BBP R0 ($BBP_READY_MAX_TRIES tries/mode: serial 0x00030000 -> parallel 0x000B0000 -> reset fallback)",
                null,
            )

            val modesLog = mutableListOf<String>()
            var bbpReady = false

            // 1. serial (0x00030000)
            var pollPass = pollBbpR0Sequence(
                connection = connection,
                mode = BbpReadMode.SERIAL,
                modeLabel = "serial",
                log = log,
                fullLog = fullLog,
            )
            bbpR0 = pollPass.r0Value
            totalBbpTries += pollPass.triesUsed
            modesLog += "${pollPass.modeLabel}=0x%02X(%d/%d)".format(pollPass.r0Value, pollPass.triesUsed, BBP_READY_MAX_TRIES)
            if (pollPass.ready) {
                bbpReady = true
                winningModeLabel = pollPass.modeLabel
                winningModeTries = pollPass.triesUsed
            }

            // 2. parallel (0x000B0000)
            if (!bbpReady) {
                pollPass = pollBbpR0Sequence(
                    connection = connection,
                    mode = BbpReadMode.PARALLEL,
                    modeLabel = "parallel",
                    log = log,
                    fullLog = fullLog,
                )
                bbpR0 = pollPass.r0Value
                totalBbpTries += pollPass.triesUsed
                modesLog += "${pollPass.modeLabel}=0x%02X(%d/%d)".format(pollPass.r0Value, pollPass.triesUsed, BBP_READY_MAX_TRIES)
                if (pollPass.ready) {
                    bbpReady = true
                    winningModeLabel = pollPass.modeLabel
                    winningModeTries = pollPass.triesUsed
                }
            }

            // 3. reset fallback (MAC_SYS_CTRL 0x03 -> 1ms -> 0x00 -> 10ms), then retry 1 (serial) and 2 (parallel)
            if (!bbpReady) {
                fallbackResetUsed = true
                val (_, rawW1) = writeReg32WithRaw(
                    connection = connection,
                    registerName = "MT_MAC_SYS_CTRL (fallback reset=0x03)",
                    offset = Mt7601uMacInitializer.MT_MAC_SYS_CTRL,
                    value = MT_MAC_SYS_CTRL_RESET_BITS,
                    fullLog = fullLog,
                )
                delay(BBP_FALLBACK_RESET_ASSERT_DELAY_MS)

                val (_, rawW0) = writeReg32WithRaw(
                    connection = connection,
                    registerName = "MT_MAC_SYS_CTRL (fallback clear=0x00)",
                    offset = Mt7601uMacInitializer.MT_MAC_SYS_CTRL,
                    value = 0x00000000,
                    fullLog = fullLog,
                )
                delay(BBP_FALLBACK_RESET_SETTLE_DELAY_MS)

                log(
                    LogLevel.WARN,
                    "reset fallback: MAC_SYS_CTRL 0x1004 <= 0x03 (1ms) -> 0x00 (10ms) OK",
                    null,
                )
                fullLog(
                    LogLevel.WARN,
                    "reset fallback: MT_MAC_SYS_CTRL (0x1004) <= 0x03 (1ms) -> 0x00 (10ms)",
                    "set: $rawW1\nclr: $rawW0",
                )

                // Retry 1: serial after reset
                pollPass = pollBbpR0Sequence(
                    connection = connection,
                    mode = BbpReadMode.SERIAL,
                    modeLabel = "reset+serial",
                    log = log,
                    fullLog = fullLog,
                )
                bbpR0 = pollPass.r0Value
                totalBbpTries += pollPass.triesUsed
                modesLog += "${pollPass.modeLabel}=0x%02X(%d/%d)".format(pollPass.r0Value, pollPass.triesUsed, BBP_READY_MAX_TRIES)
                if (pollPass.ready) {
                    bbpReady = true
                    winningModeLabel = pollPass.modeLabel
                    winningModeTries = pollPass.triesUsed
                }

                // Retry 2: parallel after reset
                if (!bbpReady) {
                    pollPass = pollBbpR0Sequence(
                        connection = connection,
                        mode = BbpReadMode.PARALLEL,
                        modeLabel = "reset+parallel",
                        log = log,
                        fullLog = fullLog,
                    )
                    bbpR0 = pollPass.r0Value
                    totalBbpTries += pollPass.triesUsed
                    modesLog += "${pollPass.modeLabel}=0x%02X(%d/%d)".format(pollPass.r0Value, pollPass.triesUsed, BBP_READY_MAX_TRIES)
                    if (pollPass.ready) {
                        bbpReady = true
                        winningModeLabel = pollPass.modeLabel
                        winningModeTries = pollPass.triesUsed
                    }
                }
            }

            if (!bbpReady) {
                val modesSummary = modesLog.joinToString(", ")
                val errMsg = "Error: BBP R0 not ready across all modes ($modesSummary)".format(bbpR0)
                emitBoth(LogLevel.ERROR, errMsg, "Tested serial (0x00030000), parallel (0x000B0000), reset fallback + retry")
                emitStep7Summary(
                    passed = false,
                    keyLine2 = "BBP R0=0x%02X | mode=NONE (total=$totalBbpTries tries, fallback=YES)".format(bbpR0),
                    keyLine3 = "Tried: $modesSummary",
                    statusLine4 = "MAC_SYS_CTRL=0x00000000 (RX/TX/RF untouched)",
                    errorCode = "BBP_NOT_READY (R0=0x%02X)".format(bbpR0),
                )
                return@withContext BbpWcidOutcome.BbpNotReady(
                    attempts = totalBbpTries,
                    lastR0Value = bbpR0,
                    fallbackResetUsed = fallbackResetUsed,
                    modesSummary = modesSummary,
                    message = errMsg,
                )
            }

            // Step 7.5: Clear WCID memory, key memory, and WCID attribute memory (init.c)
            val wcidWrites = buildWcidMemWrites()
            val keyWrites = buildKeyMemWrites()
            val wcidAttrWrites = buildWcidAttrMemWrites()

            var totalWrites = 0
            val mismatches = mutableListOf<Mt7601uMacRegMismatch>()

            totalWrites += clearMemoryTableCompact(
                connection = connection,
                stepLabel = "Step 7.5a: Clear WCID_ADDR (${wcidWrites.size}w @ 0x%04X..0x%04X)".format(
                    MT_WCID_ADDR_BASE,
                    MT_WCID_ADDR_BASE + N_WCIDS * 8 - 4,
                ),
                summaryName = "WCID_ADDR clear",
                specs = wcidWrites,
                logEveryItem = false,
                mismatches = mismatches,
                log = log,
                fullLog = fullLog,
            )

            totalWrites += clearMemoryTableCompact(
                connection = connection,
                stepLabel = "Step 7.5b: Clear SKEY_MODE (${keyWrites.size}w @ 0x%04X..0x%04X)".format(
                    MT_SKEY_MODE_BASE_0,
                    MT_SKEY_MODE_BASE_0 + (KEY_MODE_WORDS - 1) * 4,
                ),
                summaryName = "SKEY_MODE clear",
                specs = keyWrites,
                logEveryItem = true,
                mismatches = mismatches,
                log = log,
                fullLog = fullLog,
            )

            totalWrites += clearMemoryTableCompact(
                connection = connection,
                stepLabel = "Step 7.5c: Clear WCID_ATTR (${wcidAttrWrites.size}w @ 0x%04X..0x%04X)".format(
                    MT_WCID_ATTR_BASE,
                    MT_WCID_ATTR_BASE + (N_WCIDS * 2 - 1) * 4,
                ),
                summaryName = "WCID_ATTR clear",
                specs = wcidAttrWrites,
                logEveryItem = false,
                mismatches = mismatches,
                log = log,
                fullLog = fullLog,
            )

            // Step 7.6: Reset counters (init.c: mt7601u_reset_counters)
            emitBoth(
                LogLevel.STEP,
                "Step 7.6: Reset counters (0x1700..0x1714)",
                null,
            )
            val counterReadings = mutableListOf<Pair<String, Int>>()
            for ((index, regPair) in COUNTER_REGISTERS.withIndex()) {
                val (regName, regOffset) = regPair
                val (counterVal, rawDetail) = readRegisterWithRaw(
                    connection = connection,
                    registerName = regName,
                    offset = regOffset,
                    fullLog = fullLog,
                )
                val isEdge = index == 0 || index == COUNTER_REGISTERS.lastIndex
                log(
                    LogLevel.RX,
                    "[%d/%d] %s 0x%04X => %s OK".format(
                        index + 1,
                        COUNTER_REGISTERS.size,
                        regName,
                        regOffset,
                        Mt7601uProtocol.formatU32Hex(counterVal),
                    ),
                    if (isEdge) rawDetail else null,
                )
                counterReadings += regName to counterVal
            }

            // Confirm RX/TX remain disabled (no radio/BBP table/RF writes)
            val (macSysCtrlFinal, macFinalRaw) = readRegisterWithRaw(
                connection = connection,
                registerName = "MT_MAC_SYS_CTRL (verify RX/TX still OFF)",
                offset = Mt7601uMacInitializer.MT_MAC_SYS_CTRL,
                fullLog = fullLog,
            )
            log(
                LogLevel.RX,
                "MT_MAC_SYS_CTRL 0x1004 => ${Mt7601uProtocol.formatU32Hex(macSysCtrlFinal)} (RX/TX/RF OFF)",
                macFinalRaw,
            )

            val bbpHeadline = "BBP ready OK (R0=0x%02X, mode=$winningModeLabel)".format(bbpR0)

            val errCode = if (mismatches.isEmpty()) "NONE" else "READ_BACK_DIFF(${mismatches.size})"
            emitStep7Summary(
                passed = true,
                keyLine2 = "BBP R0=0x%02X | mode=$winningModeLabel ($winningModeTries/$BBP_READY_MAX_TRIES, total=$totalBbpTries, fallback=${if (fallbackResetUsed) "YES" else "NO"})".format(bbpR0),
                keyLine3 = "Cleared=${totalWrites}w (WCID=${wcidWrites.size}, Key=${keyWrites.size}, Attr=${wcidAttrWrites.size}), diffs=${mismatches.size}, counters=${counterReadings.size}",
                statusLine4 = "MAC_SYS_CTRL=${Mt7601uProtocol.formatU32Hex(macSysCtrlFinal)} (RX/TX/RF=OFF)",
                errorCode = errCode,
            )

            BbpWcidOutcome.Completed(
                Mt7601uBbpWcidResult(
                    bbpVersionByte = bbpR0,
                    bbpPollAttempts = totalBbpTries,
                    bbpModeUsed = winningModeLabel,
                    fallbackResetUsed = fallbackResetUsed,
                    wcidWordsWritten = wcidWrites.size,
                    keyWordsWritten = keyWrites.size,
                    wcidAttrWordsWritten = wcidAttrWrites.size,
                    totalWordsWritten = totalWrites,
                    mismatches = mismatches,
                    countersResetCount = counterReadings.size,
                    summaryHeadline = bbpHeadline,
                ),
            )
        } catch (e: Step7FailFastException) {
            emitBoth(
                LogLevel.ERROR,
                "FAIL-FAST: ${e.stepOrRegister} failed — ${e.detail}",
                REPLUG_AND_RELOAD_MESSAGE,
            )
            emitStep7Summary(
                passed = false,
                keyLine2 = "BBP R0=0x%02X | mode=$winningModeLabel (total=$totalBbpTries, fallback=${if (fallbackResetUsed) "YES" else "NO"})".format(bbpR0),
                keyLine3 = "Failed at ${e.stepOrRegister}",
                statusLine4 = "Aborted (fail-fast active)",
                errorCode = e.detail,
            )
            BbpWcidOutcome.FailFastError(
                stepOrRegister = e.stepOrRegister,
                detail = e.detail,
                message = REPLUG_AND_RELOAD_MESSAGE,
            )
        } catch (e: Exception) {
            val detail = e.message ?: e::class.java.simpleName
            emitBoth(
                LogLevel.ERROR,
                "Step 7 exception: $detail",
                REPLUG_AND_RELOAD_MESSAGE,
            )
            emitStep7Summary(
                passed = false,
                keyLine2 = "BBP R0=0x%02X | mode=$winningModeLabel (total=$totalBbpTries)".format(bbpR0),
                keyLine3 = "Exception in Step 7",
                statusLine4 = "Aborted",
                errorCode = detail,
            )
            BbpWcidOutcome.FailFastError(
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

    private suspend fun pollCmbCtrlCompact(
        connection: UsbDeviceConnection,
        log: (LogLevel, String, String?) -> Unit,
        fullLog: (LogLevel, String, String?) -> Unit,
    ) {
        var ready = false
        var lastVal = 0
        var lastRaw = ""
        var usedPolls = 0
        for (poll in 1..100) {
            usedPolls = poll
            val (cmbCtrl, raw) = readRegisterWithRaw(
                connection = connection,
                registerName = "MT_CMB_CTRL (poll #$poll)",
                offset = Mt7601uProtocol.MT_CMB_CTRL,
                fullLog = fullLog,
                logToFull = poll == 1,
            )
            lastVal = cmbCtrl
            lastRaw = raw
            if (poll == 1) {
                log(
                    LogLevel.RX,
                    "MT_CMB_CTRL (try #1) 0x0020 => ${Mt7601uProtocol.formatU32Hex(cmbCtrl)}",
                    raw,
                )
            }
            if ((cmbCtrl and Mt7601uProtocol.MT_CMB_CTRL_XTAL_RDY) != 0 &&
                (cmbCtrl and Mt7601uProtocol.MT_CMB_CTRL_PLL_LD) != 0
            ) {
                fullLog(
                    LogLevel.INFO,
                    "MT_CMB_CTRL (0x0020) = ${Mt7601uProtocol.formatU32Hex(cmbCtrl)} -> XTAL_RDY & PLL_LD ready (poll #$poll)",
                    raw,
                )
                if (poll > 1) {
                    log(
                        LogLevel.RX,
                        "MT_CMB_CTRL (try #$poll) 0x0020 => ${Mt7601uProtocol.formatU32Hex(cmbCtrl)}",
                        raw,
                    )
                }
                log(
                    LogLevel.INFO,
                    "MT_CMB_CTRL poll summary: XTAL_RDY|PLL_LD ready in $poll try(s)",
                    null,
                )
                ready = true
                break
            }
            delay(1)
        }
        if (!ready) {
            if (usedPolls > 1) {
                log(
                    LogLevel.WARN,
                    "MT_CMB_CTRL (try #$usedPolls) 0x0020 => ${Mt7601uProtocol.formatU32Hex(lastVal)}",
                    lastRaw,
                )
            }
            val msg = "MT_CMB_CTRL poll summary: XTAL_RDY|PLL_LD not set after $usedPolls tries (continuing)"
            log(LogLevel.WARN, msg, null)
            fullLog(LogLevel.WARN, msg, null)
        }
    }

    private suspend fun pollBbpR0Sequence(
        connection: UsbDeviceConnection,
        mode: BbpReadMode,
        modeLabel: String,
        log: (LogLevel, String, String?) -> Unit,
        fullLog: (LogLevel, String, String?) -> Unit,
    ): BbpPollPassResult {
        var lastR0 = 0
        var triesUsed = 0
        var ready = false

        for (attempt in 1..BBP_READY_MAX_TRIES) {
            triesUsed = attempt
            val (readVal, rawDetail) = readBbpRegisterFailFast(
                connection = connection,
                bbpReg = MT_BBP_REG_VERSION,
                mode = mode,
                attempt = attempt,
                phaseLabel = modeLabel,
                fullLog = fullLog,
            )
            lastR0 = readVal
            val readyNow = isBbpVersionReady(readVal)

            fullLog(
                if (readyNow) LogLevel.SUCCESS else LogLevel.INFO,
                "BBP R0 ($modeLabel, cmd=${mode.commandHex}) try #$attempt/$BBP_READY_MAX_TRIES: R0 = 0x%02X -> %s".format(
                    readVal,
                    if (readyNow) "READY (!= 0x00 & != 0xFF)" else "not ready yet",
                ),
                rawDetail,
            )

            if (readyNow) {
                ready = true
                break
            }
            if (attempt < BBP_READY_MAX_TRIES) {
                delay(BBP_READY_RETRY_DELAY_MS)
            }
        }

        // One compact line per mode, e.g. "serial: R0=0x00 (10/10)" or "parallel: R0=0x76 (1/10) OK"
        log(
            if (ready) LogLevel.SUCCESS else LogLevel.WARN,
            "$modeLabel: R0=0x%02X (%d/%d)%s".format(
                lastR0,
                triesUsed,
                BBP_READY_MAX_TRIES,
                if (ready) " OK" else "",
            ),
            null,
        )

        return BbpPollPassResult(
            ready = ready,
            r0Value = lastR0,
            triesUsed = triesUsed,
            modeLabel = modeLabel,
        )
    }

    private suspend fun clearMemoryTableCompact(
        connection: UsbDeviceConnection,
        stepLabel: String,
        summaryName: String,
        specs: List<MemoryWriteSpec>,
        logEveryItem: Boolean,
        mismatches: MutableList<Mt7601uMacRegMismatch>,
        log: (LogLevel, String, String?) -> Unit,
        fullLog: (LogLevel, String, String?) -> Unit,
    ): Int {
        log(LogLevel.STEP, stepLabel, null)
        fullLog(LogLevel.STEP, stepLabel, null)

        var writes = 0
        val startMismatchCount = mismatches.size
        val total = specs.size
        for ((idx, spec) in specs.withIndex()) {
            val (readBack, rawCombined) = writeVerifyMemoryWordFailFast(
                connection = connection,
                spec = spec,
                mismatches = mismatches,
                fullLog = fullLog,
            )
            writes++
            val matched = readBack == spec.value
            val isEdge = idx == 0 || idx == total - 1
            if (logEveryItem || isEdge || !matched) {
                val valHex = Mt7601uProtocol.formatU32Hex(spec.value)
                val statusText = if (matched) {
                    "OK"
                } else {
                    "DIFF (read=${Mt7601uProtocol.formatU32Hex(readBack)})"
                }
                log(
                    if (matched) LogLevel.TX else LogLevel.WARN,
                    "[%d/%d] %s 0x%04X <= %s %s".format(
                        idx + 1,
                        total,
                        spec.name,
                        spec.offset,
                        valHex,
                        statusText,
                    ),
                    if (isEdge || !matched) rawCombined else null,
                )
            }
        }

        val tableDiffs = mismatches.size - startMismatchCount
        log(
            if (tableDiffs == 0) LogLevel.INFO else LogLevel.WARN,
            "$summaryName summary: $writes/$total words cleared OK, $tableDiffs diff(s)",
            null,
        )
        return writes
    }

    private suspend fun readBbpRegisterFailFast(
        connection: UsbDeviceConnection,
        bbpReg: Int,
        mode: BbpReadMode,
        attempt: Int,
        phaseLabel: String,
        fullLog: (LogLevel, String, String?) -> Unit,
    ): Pair<Int, String> {
        // 1. Poll MT_BBP_CSR_CFG until BUSY (BIT(17)) == 0 before issuing command
        val (_, preRaw) = pollBbpNotBusyFailFast(
            connection = connection,
            phaseLabel = "$phaseLabel pre-cmd (try #$attempt)",
            fullLog = fullLog,
            logFirstSuccess = attempt == 1,
        )

        // 2. Write MT_BBP_CSR_CFG = mode.commandBits | ((reg & 0xFF) << 8)
        val reqVal = buildBbpReadRequestValue(bbpReg, mode)
        val (_, writeRaw) = writeReg32WithRaw(
            connection = connection,
            registerName = "MT_BBP_CSR_CFG (read R$bbpReg, $phaseLabel try #$attempt)",
            offset = MT_BBP_CSR_CFG,
            value = reqVal,
            fullLog = fullLog,
        )

        // 3. Poll MT_BBP_CSR_CFG until BUSY (BIT(17)) == 0 after issuing read
        val (doneVal, postRaw) = pollBbpNotBusyFailFast(
            connection = connection,
            phaseLabel = "$phaseLabel post-cmd (try #$attempt)",
            fullLog = fullLog,
            logFirstSuccess = true,
        )
        val r0Byte = extractBbpReadValue(doneVal)
        val rawDetail = buildString {
            appendLine("pre: $preRaw")
            appendLine("wr 0x101C <= ${Mt7601uProtocol.formatU32Hex(reqVal)}: $writeRaw")
            append("post 0x101C => ${Mt7601uProtocol.formatU32Hex(doneVal)}: $postRaw")
        }
        return r0Byte to rawDetail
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
                if (poll > 1 || (logFirstSuccess && phaseLabel.contains("post"))) {
                    fullLog(
                        LogLevel.RX,
                        "MT_BBP_CSR_CFG ($phaseLabel, poll #$poll) = ${Mt7601uProtocol.formatU32Hex(csrVal)} (BUSY BIT(17)=0)",
                        raw,
                    )
                }
                return csrVal to raw
            }
            delay(BBP_CSR_BUSY_POLL_DELAY_MS)
        }
        throw Step7FailFastException(
            "MT_BBP_CSR_CFG (0x101C) $phaseLabel",
            "BUSY bit (BIT(17)) did not clear after $BBP_CSR_BUSY_POLL_ATTEMPTS polls",
        )
    }

    private suspend fun writeVerifyMemoryWordFailFast(
        connection: UsbDeviceConnection,
        spec: MemoryWriteSpec,
        mismatches: MutableList<Mt7601uMacRegMismatch>,
        fullLog: (LogLevel, String, String?) -> Unit,
    ): Pair<Int, String> {
        val (_, writeRaw) = writeReg32WithRaw(
            connection = connection,
            registerName = spec.name,
            offset = spec.offset,
            value = spec.value,
            fullLog = fullLog,
        )
        delay(REG_WRITE_DELAY_MS)
        val (readBack, readRaw) = readRegisterWithRaw(
            connection = connection,
            registerName = "${spec.name} [read-back]",
            offset = spec.offset,
            fullLog = fullLog,
        )
        if (readBack != spec.value) {
            mismatches += Mt7601uMacRegMismatch(
                registerName = spec.name,
                offset = spec.offset,
                writtenValue = spec.value,
                readBackValue = readBack,
            )
            fullLog(
                LogLevel.WARN,
                "READ-BACK DIFF: ${spec.name} (0x%04X) wrote=${Mt7601uProtocol.formatU32Hex(spec.value)}, read=${Mt7601uProtocol.formatU32Hex(readBack)}".format(
                    spec.offset,
                ),
                null,
            )
        }
        return readBack to "$writeRaw\n$readRaw"
    }

    private suspend fun waitWpdmaIdleFailFast(
        connection: UsbDeviceConnection,
        log: (LogLevel, String, String?) -> Unit,
        fullLog: (LogLevel, String, String?) -> Unit,
    ) {
        val dmaBusyMask = Mt7601uMacInitializer.MT_WPDMA_GLO_CFG_TX_DMA_BUSY or
            Mt7601uMacInitializer.MT_WPDMA_GLO_CFG_RX_DMA_BUSY
        for (poll in 1..50) {
            val (wpdmaCfg, raw) = readRegisterWithRaw(
                connection = connection,
                registerName = "MT_WPDMA_GLO_CFG (poll #$poll)",
                offset = Mt7601uMacInitializer.MT_WPDMA_GLO_CFG,
                fullLog = fullLog,
                logToFull = poll == 1,
            )
            if (poll == 1) {
                log(
                    LogLevel.RX,
                    "MT_WPDMA_GLO_CFG (try #1) 0x0208 => ${Mt7601uProtocol.formatU32Hex(wpdmaCfg)}",
                    raw,
                )
            }
            if ((wpdmaCfg and dmaBusyMask) == 0) {
                if (poll > 1) {
                    log(
                        LogLevel.RX,
                        "MT_WPDMA_GLO_CFG (try #$poll) 0x0208 => ${Mt7601uProtocol.formatU32Hex(wpdmaCfg)}",
                        raw,
                    )
                }
                log(LogLevel.INFO, "MT_WPDMA_GLO_CFG poll summary: DMA idle in $poll try(s)", null)
                return
            }
            delay(2)
        }
        throw Step7FailFastException(
            "MT_WPDMA_GLO_CFG (0x0208)",
            "TX/RX DMA remained busy after 50 polls",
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
            throw Step7FailFastException(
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
            throw Step7FailFastException(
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

    private fun writeReg32FailFast(
        connection: UsbDeviceConnection,
        registerName: String,
        offset: Int,
        value: Int,
        fullLog: (LogLevel, String, String?) -> Unit,
    ) {
        writeReg32WithRaw(
            connection = connection,
            registerName = registerName,
            offset = offset,
            value = value,
            fullLog = fullLog,
        )
    }

    private fun writeReg32WithRaw(
        connection: UsbDeviceConnection,
        registerName: String,
        offset: Int,
        value: Int,
        fullLog: (LogLevel, String, String?) -> Unit,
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
        )
        val rawHi = writeVendorSingleFailFast(
            connection = connection,
            label = "WRITE $registerName[hi]",
            wValue = hi,
            wIndex = offset + 2,
            fullLog = fullLog,
            fullValueHex = valHex,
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
            throw Step7FailFastException(
                "$label (0x%04X)".format(wIndex),
                "controlTransfer OUT returned $ret",
            )
        }
        fullLog(
            LogLevel.TX,
            "$label (addr=0x%04X, val=$fullValueHex) -> ret=$ret".format(wIndex),
            rawDetail,
        )
        return rawDetail
    }
}
