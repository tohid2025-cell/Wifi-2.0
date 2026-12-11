package com.example.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.abs

/**
 * Step 10: MT7601U calibration & post-RF phy configuration.
 * Follows mainline Linux drivers/net/wireless/mediatek/mt7601u/{phy.c, mcu.c, init.c, eeprom.c, initvals_phy.h}:
 *   - Runs a) read_bootup_temp -> b) CAL_R(1,0) -> c) VCO cal -> d) CAL_TXDCOC(9,0)
 *     -> [e) rxdc_cal SKIPPED] -> f) set_bw_filter(true) CAL_BW(6) TX=1, RX=0
 *     -> g) CAL_LOFT(4,0) -> h) CAL_TXIQ(5,0) -> i) CAL_RXIQ(8,0) -> j) CAL_DPD(7,dpd_temp)
 *     -> [k) rxdc_cal SKIPPED] -> l) tssi_dc_gain_cal (incl. set_initial_tssi)
 *     -> m) temp_comp(true) -> n) set_rx_path(0), set_tx_dac(0), mac_set_ctrlch(false),
 *        bbp_set_ctrlch(false), bbp_set_bw(20MHz).
 *   - Never pulses MT_MAC_SYS_CTRL (0x1004); reads and verifies 0x00000000 before and after
 *     every MCU command (and at step boundaries).
 *   - Does NOT set channel, turn radio on (no CMD_POWER_SAVING_OP), or enable RX/TX.
 */
object Mt7601uCalibrator {

    // mcu.h: enum mcu_cmd
    const val CMD_RANDOM_WRITE = 12
    const val CMD_CALIBRATION_OP = 31
    const val MT_MCU_MEMMAP_BBP = 0x40000000

    // mcu.h: enum mcu_calibrate
    const val MCU_CAL_R = 1
    const val MCU_CAL_LOFT = 4
    const val MCU_CAL_TXIQ = 5
    const val MCU_CAL_BW = 6
    const val MCU_CAL_DPD = 7
    const val MCU_CAL_RXIQ = 8
    const val MCU_CAL_TXDCOC = 9

    // regs.h
    const val MT_RF_BYPASS_0 = 0x0504
    const val MT_RF_SETTING_0 = 0x050C
    const val MT_MAC_SYS_CTRL = 0x1004
    const val MT_TX_BAND_CFG = 0x132C
    const val MT_TX_ALC_CFG_1 = 0x13B4
    const val MT_TX_ALC_CFG_1_TEMP_COMP = 0x3F // GENMASK(5, 0)

    // eeprom.h
    const val MT_EE_NIC_CONF_1 = 0x36
    const val MT_EE_NIC_CONF_1_TEMP_TX_ALC = 1 shl 1
    const val MT_EE_NIC_CONF_1_TX_ALC_EN = 1 shl 13
    const val MT_EE_LNA_GAIN = 0x44
    const val MT_EE_RSSI_OFFSET = 0x46
    const val MT_EE_TX_TSSI_SLOPE = 0x6E
    const val MT_EE_TX_TSSI_OFFSET_GROUP = 0x6F
    const val MT_EE_TX_TSSI_OFFSET = 0x76
    const val MT_EE_REF_TEMP = 0xD1
    const val MT_EE_TEMPERATURE_SLOPE = 39

    // phy.c: BBP_R47_F_TEMP & temp modes
    const val BBP_R47_FLAG_MASK = 0x07
    const val BBP_R47_F_TEMP = 4
    const val TEMP_MODE_NORMAL = 0
    const val TEMP_MODE_HIGH = 1
    const val TEMP_MODE_LOW = 2

    // mcu.c: wait_for_completion_timeout(..., 300ms) x 5 tries = 1500ms
    const val MCU_CMD_SEND_TIMEOUT_MS = 500
    const val MCU_CAL_WAIT_ATTEMPTS = 5
    const val MCU_CAL_WAIT_TIMEOUT_MS = 300
    const val MCU_DRAIN_TIMEOUT_MS = 15
    const val MCU_DRAIN_MAX_READS = 16

    const val TOTAL_ACTIVE_ITEMS = 12 // a, b, c, d, f, g, h, i, j, l, m, n (e & k rxdc_cal skipped)
    val SKIPPED_ITEMS: List<String> = listOf("e", "k")

    const val REPLUG_AND_RELOAD_MESSAGE =
        "Unplug and replug the dongle, then run Steps 1..9 again."

    // Exact initvals_phy.h BBP temp compensation tables (for BW20, normal is startup default)
    val BBP_HIGH_TEMP: List<Pair<Int, Int>> = listOf(
        75 to 0x60,
        92 to 0x02,
        178 to 0xFF,
        195 to 0x88,
        196 to 0x60,
    )

    val BBP_HIGH_TEMP_BW20: List<Pair<Int, Int>> = listOf(
        69 to 0x12,
        91 to 0x07,
        195 to 0x23,
        196 to 0x17,
        195 to 0x24,
        196 to 0x06,
        195 to 0x81,
        196 to 0x12,
        195 to 0x83,
        196 to 0x17,
    )

    val BBP_LOW_TEMP: List<Pair<Int, Int>> = listOf(
        178 to 0xFF,
    )

    val BBP_LOW_TEMP_BW20: List<Pair<Int, Int>> = listOf(
        69 to 0x12,
        75 to 0x5E,
        91 to 0x07,
        92 to 0x02,
        195 to 0x23,
        196 to 0x17,
        195 to 0x24,
        196 to 0x06,
        195 to 0x81,
        196 to 0x12,
        195 to 0x83,
        196 to 0x17,
        195 to 0x88,
        196 to 0x5E,
    )

    /**
     * Exact Linux eeprom.c calibration parameter parsing (eeprom_init / set_chip_cap / set_rssi_offset / init_tssi_params).
     */
    fun parseCalibrationEeprom(eepromBytes: ByteArray): Mt7601uCalEepromParams {
        require(eepromBytes.size >= Mt7601uEepromReader.MT7601U_EEPROM_SIZE) {
            "Expected 256B EEPROM for calibration params, got ${eepromBytes.size}B"
        }

        val rawNicConf1 = Mt7601uProtocol.decodeLe16(eepromBytes, MT_EE_NIC_CONF_1)
        val hasTssi = rawNicConf1 != 0xFFFF && (rawNicConf1 and MT_EE_NIC_CONF_1_TX_ALC_EN) != 0

        val maskedNicConf1 = if ((rawNicConf1 and 0xFF) == 0xFF) {
            rawNicConf1 and 0xFF00
        } else {
            rawNicConf1
        }
        val tssiEnabled = hasTssi && (maskedNicConf1 and MT_EE_NIC_CONF_1_TEMP_TX_ALC) == 0

        val refTemp = eepromBytes[MT_EE_REF_TEMP].toInt() // signed s8
        val lnaGain = eepromBytes[MT_EE_LNA_GAIN].toInt() // signed s8

        val rawRssi0 = eepromBytes[MT_EE_RSSI_OFFSET].toInt()
        val rawRssi1 = eepromBytes[MT_EE_RSSI_OFFSET + 1].toInt()
        val rssiOffset0 = if (rawRssi0 < -10 || rawRssi0 > 10) 0 else rawRssi0
        val rssiOffset1 = if (rawRssi1 < -10 || rawRssi1 > 10) 0 else rawRssi1

        val tssiSlope: Int
        val tssiTx0DeltaOffset: Int
        val tssiOffset0: Int
        val tssiOffset1: Int
        val tssiOffset2: Int
        if (tssiEnabled) {
            tssiSlope = eepromBytes[MT_EE_TX_TSSI_SLOPE].toInt() and 0xFF
            tssiTx0DeltaOffset = (eepromBytes[MT_EE_TX_TSSI_OFFSET].toInt() and 0xFF) * 1024
            tssiOffset0 = eepromBytes[MT_EE_TX_TSSI_OFFSET_GROUP].toInt() and 0xFF
            tssiOffset1 = eepromBytes[MT_EE_TX_TSSI_OFFSET_GROUP + 1].toInt() and 0xFF
            tssiOffset2 = eepromBytes[MT_EE_TX_TSSI_OFFSET_GROUP + 2].toInt() and 0xFF
        } else {
            tssiSlope = 0
            tssiTx0DeltaOffset = 0
            tssiOffset0 = 0
            tssiOffset1 = 0
            tssiOffset2 = 0
        }

        return Mt7601uCalEepromParams(
            nicConf1 = maskedNicConf1,
            hasTssi = hasTssi,
            tssiEnabled = tssiEnabled,
            refTemp = refTemp,
            lnaGain = lnaGain,
            rssiOffset0 = rssiOffset0,
            rssiOffset1 = rssiOffset1,
            tssiSlope = tssiSlope,
            tssiTx0DeltaOffset = tssiTx0DeltaOffset,
            tssiOffset0 = tssiOffset0,
            tssiOffset1 = tssiOffset1,
            tssiOffset2 = tssiOffset2,
        )
    }

    /**
     * Exact port of Linux phy.c lin2dBd(u16 linear) -> s16.
     */
    fun lin2dBd(linearU16: Int): Int {
        val masked = linearU16 and 0xFFFF
        if (masked == 0) return -10000

        // Linux fls(x) returns 1-indexed position of highest set bit
        val fls = 32 - Integer.numberOfLeadingZeros(masked)
        val exp = fls - 16
        val mantisa = if (exp > 0) {
            masked ushr exp
        } else {
            masked shl abs(exp)
        }

        var app = if (mantisa <= 0xB800) {
            mantisa + (mantisa ushr 3) + (mantisa ushr 4) - 0x9600
        } else {
            mantisa - (mantisa ushr 3) - (mantisa ushr 6) - 0x5A00
        }
        if (app < 0) app = 0

        var dBd = ((15 + exp) shl 15) + app
        dBd = (dBd shl 2) + (dBd shl 1) + (dBd shr 6) + (dBd shr 7)
        dBd = dBd shr 10
        return dBd.toShort().toInt()
    }

    /**
     * Exact port of Linux eeprom.h int_to_s6(int val) -> u32.
     */
    fun intToS6(value: Int): Int {
        if (value < -0x20) return 0x20
        if (value > 0x1F) return 0x1F
        return value and 0x3F
    }

    fun computeBootupTemp(rawTempS8: Int, refTempS8: Int): Int =
        (rawTempS8 - refTempS8) * MT_EE_TEMPERATURE_SLOPE

    fun determineTempMode(temp: Int, on: Boolean): Int {
        val hiTemp = if (on) 350 else 400
        val loTemp = if (on) -250 else -200
        return when {
            temp > hiTemp -> TEMP_MODE_HIGH
            temp > loTemp -> TEMP_MODE_NORMAL
            else -> TEMP_MODE_LOW
        }
    }

    fun tempModeName(mode: Int): String = when (mode) {
        TEMP_MODE_HIGH -> "high"
        TEMP_MODE_LOW -> "low"
        else -> "normal"
    }

    /**
     * Exact payload for CMD_CALIBRATION_OP (31):
     *   struct { __le32 id; __le32 value; }
     */
    fun buildCalibrationPayload(calId: Int, value: Int): ByteArray {
        val payload = ByteArray(8)
        Mt7601uProtocol.writeLe32(payload, 0, calId)
        Mt7601uProtocol.writeLe32(payload, 4, value)
        return payload
    }

    /**
     * Exact payload for CMD_RANDOM_WRITE (12) on MT_MCU_MEMMAP_BBP (0x40000000):
     *   [{__le32 (base + reg), __le32 value}, ...]
     */
    fun buildRandomWriteBbpPayload(entries: List<Pair<Int, Int>>): ByteArray {
        val payload = ByteArray(entries.size * 8)
        entries.forEachIndexed { idx, (reg, value) ->
            Mt7601uProtocol.writeLe32(payload, idx * 8, MT_MCU_MEMMAP_BBP + reg)
            Mt7601uProtocol.writeLe32(payload, idx * 8 + 4, value)
        }
        return payload
    }

    fun isCmdDoneMatchingSeq(bytes: ByteArray, expectedSeq: Int): Boolean {
        val parsed = Mt7601uMcuTester.parseResponseHeader(bytes) ?: return false
        return parsed.isCmdDone && parsed.seq == expectedSeq
    }

    private class Step10FailFastException(
        val failedItem: String,
        val detail: String,
        val errorCode: String = failedItem,
    ) : Exception("$failedItem: $detail")

    sealed interface CalOutcome {
        data class Completed(val result: Mt7601uCalResult) : CalOutcome
        data class FirmwareNotRunning(val comReg0Value: Int?) : CalOutcome
        data class FailFastError(
            val failedItem: String,
            val detail: String,
            val message: String = REPLUG_AND_RELOAD_MESSAGE,
        ) : CalOutcome
    }

    suspend fun runCalibration(
        manager: UsbManager,
        device: UsbDevice,
        eepromBytes: ByteArray?,
        log: (LogLevel, String, String?) -> Unit,
        fullLog: (LogLevel, String, String?) -> Unit = log,
    ): CalOutcome = withContext(Dispatchers.IO) {
        var connection: UsbDeviceConnection? = null
        var claimedInterface: UsbInterface? = null
        var bbpR0 = 0
        var macSysCtrlFinal = -1
        var itemsDone = 0
        var currentFailedItem = "none"
        val itemLogs = mutableListOf<Mt7601uCalItemLog>()

        val emitBoth: (LogLevel, String, String?) -> Unit = { level, title, detail ->
            log(level, title, detail)
            if (fullLog !== log) fullLog(level, title, detail)
        }

        fun emitStep10Summary(
            passed: Boolean,
            keyLine2: String,
            keyLine3: String,
            statusLine4: String,
            errorCode: String,
        ) {
            val (sTitle, sDetail) = StepLogFormatter.formatFiveLineStepSummary(
                step = 10,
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
                currentFailedItem = "USB_INTERFACE"
                emitStep10Summary(false, "ItemsDone=0/$TOTAL_ACTIVE_ITEMS", "FailedItem=$currentFailedItem", "MAC_SYS_CTRL=N/A | BBP_R0=N/A", err)
                return@withContext CalOutcome.FailFastError(currentFailedItem, err)
            }

            val intf0 = device.getInterface(0)
            val epOut = findInbandCmdOutEndpoint(intf0)
            val epIn = findCmdRespInEndpoint(intf0)
            if (epOut == null || epIn == null) {
                val err = "Missing MCU endpoints on interface 0 (OUT=$epOut, IN=$epIn)"
                currentFailedItem = "MCU_ENDPOINTS"
                emitStep10Summary(false, "ItemsDone=0/$TOTAL_ACTIVE_ITEMS", "FailedItem=$currentFailedItem", "MAC_SYS_CTRL=N/A | BBP_R0=N/A", err)
                return@withContext CalOutcome.FailFastError(currentFailedItem, err)
            }

            emitBoth(
                LogLevel.STEP,
                "Step 10.1: Open 148F:7601 & verify FW / MAC_SYS_CTRL=0 / BBP R0 (rxdc_cal e,k skipped)",
                "EP OUT=0x%02X | EP IN=0x%02X | CMD_CALIBRATION_OP=31".format(epOut.address, epIn.address),
            )

            connection = manager.openDevice(device)
            if (connection == null) {
                currentFailedItem = "OPEN_DEVICE"
                emitStep10Summary(false, "ItemsDone=0/$TOTAL_ACTIVE_ITEMS", "FailedItem=$currentFailedItem", "MAC_SYS_CTRL=N/A | BBP_R0=N/A", "OPEN_DEVICE_NULL")
                return@withContext CalOutcome.FailFastError(currentFailedItem, "openDevice() returned null")
            }
            val claimed = connection.claimInterface(intf0, true)
            fullLog(LogLevel.INFO, "claimInterface(0, force=true) -> $claimed", null)
            if (!claimed) {
                currentFailedItem = "CLAIM_INTERFACE"
                emitStep10Summary(false, "ItemsDone=0/$TOTAL_ACTIVE_ITEMS", "FailedItem=$currentFailedItem", "MAC_SYS_CTRL=N/A | BBP_R0=N/A", "CLAIM_INTERFACE_FALSE")
                return@withContext CalOutcome.FailFastError(currentFailedItem, "claimInterface(0, force=true) returned false")
            }
            claimedInterface = intf0

            // Verify COM_REG0 == 1
            val (comReg0, comReg0Raw) = readRegisterWithRaw(
                connection = connection,
                registerName = "MT_MCU_COM_REG0",
                offset = Mt7601uProtocol.MT_MCU_COM_REG0,
                fullLog = fullLog,
            )
            if (comReg0 != 1) {
                val errCode = "COM_REG0=${Mt7601uProtocol.formatU32Hex(comReg0)}"
                currentFailedItem = "FW_COM_REG0"
                emitBoth(LogLevel.WARN, "MT_MCU_COM_REG0 => ${Mt7601uProtocol.formatU32Hex(comReg0)} (!= 1)", comReg0Raw)
                emitStep10Summary(false, "ItemsDone=0/$TOTAL_ACTIVE_ITEMS", "FailedItem=$currentFailedItem", "MAC_SYS_CTRL=N/A | BBP_R0=N/A", errCode)
                return@withContext CalOutcome.FirmwareNotRunning(comReg0)
            }

            // Initial MAC_SYS_CTRL == 0x00000000 and BBP R0 ready
            macSysCtrlFinal = verifyMacSysCtrlZero(connection, "pre-calibration", fullLog)
            bbpR0 = readBbpSerialFailFast(connection, 0, "BBP R0 pre-check", fullLog, logFullDetail = true).first
            if (!Mt7601uBbpInitializer.isBbpVersionReady(bbpR0)) {
                val r0Hex = "0x%02X".format(bbpR0)
                throw Step10FailFastException("BBP_R0", "BBP R0=$r0Hex not ready (run Steps 7-8 first)", "BBP_R0_NOT_READY")
            }

            // Drain any stale pending bytes on EP 0x85 before issuing MCU calibration commands
            val initialDrained = drainEp85(connection, epIn, fullLog)
            if (initialDrained > 0) {
                log(LogLevel.INFO, "Drained $initialDrained stale packet(s) from EP 0x%02X before Step 10".format(epIn.address), null)
            }

            // Load/parse EEPROM calibration fields
            val resolvedEeprom = if (eepromBytes != null && eepromBytes.size >= Mt7601uEepromReader.MT7601U_EEPROM_SIZE) {
                eepromBytes
            } else {
                log(LogLevel.INFO, "Reading 256B EEPROM from eFuse for calibration parameters...", null)
                readFull256EepromFromEfuse(connection, fullLog)
            }
            val eeParams = parseCalibrationEeprom(resolvedEeprom)
            log(
                LogLevel.INFO,
                "EEPROM cal params: ref_temp=%d, tssi=%s (slope=%d, off=[%d,%d,%d]), lna_gain=%d, rssi_off=[%d,%d]".format(
                    eeParams.refTemp,
                    eeParams.tssiEnabled,
                    eeParams.tssiSlope,
                    eeParams.tssiOffset0,
                    eeParams.tssiOffset1,
                    eeParams.tssiOffset2,
                    eeParams.lnaGain,
                    eeParams.rssiOffset0,
                    eeParams.rssiOffset1,
                ),
                null,
            )

            // ========== a) read_bootup_temp ==========
            currentFailedItem = "[a] read_bootup_temp"
            val rawTemp = readBootupTemp(connection, fullLog, emitLog = log)
            val currTemp = computeBootupTemp(rawTemp, eeParams.refTemp)
            val dpdTemp = currTemp
            itemsDone++
            val aMsg = "[a] read_bootup_temp OK (raw=%d, ref=%d, curr=%d, dpd=%d)".format(
                rawTemp,
                eeParams.refTemp,
                currTemp,
                dpdTemp,
            )
            emitBoth(LogLevel.RX, aMsg, null)
            itemLogs += Mt7601uCalItemLog("a", "read_bootup_temp", "OK")

            // Helper for MCU calibrate items b, d, f, g, h, i, j
            suspend fun runCalOp(itemTag: String, opName: String, calId: Int, value: Int, extraDesc: String? = null) {
                currentFailedItem = "[$itemTag] $opName (cal_id=$calId)"
                val res = sendMcuCalibrateAndWait(
                    connection = connection,
                    epOut = epOut,
                    epIn = epIn,
                    calId = calId,
                    calName = opName,
                    value = value,
                    fullLog = fullLog,
                )
                val suffix = if (extraDesc != null) "$extraDesc, " else ""
                val msg = "[$itemTag] $opName OK (${suffix}seq ${res.seq}, ${res.elapsedMs} ms)"
                emitBoth(LogLevel.SUCCESS, msg, null)
                itemLogs += Mt7601uCalItemLog(itemTag, opName, "OK", res.elapsedMs, res.seq)
            }

            // ========== b) CAL_R(1, 0) ==========
            runCalOp("b", "CAL_R", MCU_CAL_R, 0)
            itemsDone++

            // ========== c) VCO cal (RF B0 R4 |= 0x80, 2ms) ==========
            currentFailedItem = "[c] VCO_CAL"
            val tVcoStart = System.nanoTime()
            val rfB0R4Before = readRfCsrFailFast(connection, 0, 4, "VCO cal read RF B0 R4", fullLog)
            val rfB0R4New = (rfB0R4Before and 0xFF) or 0x80
            writeRfCsrFailFast(connection, 0, 4, rfB0R4New, "VCO cal write RF B0 R4 |= 0x80", fullLog)
            delay(2L)
            val vcoMs = ((System.nanoTime() - tVcoStart) / 1_000_000L).coerceAtLeast(0L)
            itemsDone++
            val cMsg = "[c] VCO cal OK (RF B0 R4 0x%02X -> 0x%02X, %d ms)".format(rfB0R4Before, rfB0R4New, vcoMs)
            emitBoth(LogLevel.TX, cMsg, null)
            itemLogs += Mt7601uCalItemLog("c", "VCO cal", "OK", vcoMs)

            // ========== d) CAL_TXDCOC(9, 0) ==========
            runCalOp("d", "CAL_TXDCOC", MCU_CAL_TXDCOC, 0)
            itemsDone++

            // ========== e) rxdc_cal SKIPPED ==========
            emitBoth(LogLevel.INFO, "[e] rxdc_cal SKIPPED (MAC_SYS_CTRL stays 0x00000000)", null)
            itemLogs += Mt7601uCalItemLog("e", "rxdc_cal", "SKIPPED")

            // ========== f) set_bw_filter(true): CAL_BW(6) TX=1, RX=0 ==========
            currentFailedItem = "[f] CAL_BW (TX=1)"
            val txBw = sendMcuCalibrateAndWait(connection, epOut, epIn, MCU_CAL_BW, "CAL_BW_TX", 1, fullLog)
            currentFailedItem = "[f] CAL_BW (RX=0)"
            val rxBw = sendMcuCalibrateAndWait(connection, epOut, epIn, MCU_CAL_BW, "CAL_BW_RX", 0, fullLog)
            itemsDone++
            val totalBwMs = txBw.elapsedMs + rxBw.elapsedMs
            val fMsg = "[f] CAL_BW (TX=1, RX=0) OK (seq ${txBw.seq}/${rxBw.seq}, $totalBwMs ms)"
            emitBoth(LogLevel.SUCCESS, fMsg, null)
            itemLogs += Mt7601uCalItemLog("f", "CAL_BW(TX=1,RX=0)", "OK", totalBwMs, rxBw.seq)

            // ========== g) CAL_LOFT(4, 0) ==========
            runCalOp("g", "CAL_LOFT", MCU_CAL_LOFT, 0)
            itemsDone++

            // ========== h) CAL_TXIQ(5, 0) ==========
            runCalOp("h", "CAL_TXIQ", MCU_CAL_TXIQ, 0)
            itemsDone++

            // ========== i) CAL_RXIQ(8, 0) ==========
            runCalOp("i", "CAL_RXIQ", MCU_CAL_RXIQ, 0)
            itemsDone++

            // ========== j) CAL_DPD(7, dpd_temp) ==========
            runCalOp("j", "CAL_DPD", MCU_CAL_DPD, dpdTemp, extraDesc = "temp=$dpdTemp")
            itemsDone++

            // ========== k) rxdc_cal SKIPPED ==========
            emitBoth(LogLevel.INFO, "[k] rxdc_cal SKIPPED (MAC_SYS_CTRL stays 0x00000000)", null)
            itemLogs += Mt7601uCalItemLog("k", "rxdc_cal", "SKIPPED")

            // ========== l) tssi_dc_gain_cal (incl. set_initial_tssi) ==========
            currentFailedItem = "[l] tssi_dc_gain_cal"
            val tssiOutcome = runTssiDcGainCal(connection, eeParams, fullLog, emitLog = emitBoth)
            itemsDone++
            val lMsg = "[l] tssi_dc_gain_cal OK (res=${tssiOutcome.res}, tssi_db=${tssiOutcome.tssiInitDb}, hvga_db=${tssiOutcome.tssiInitHvgaDb}, init_off=${tssiOutcome.initialTssiOffset})"
            emitBoth(LogLevel.RX, lMsg, null)
            itemLogs += Mt7601uCalItemLog("l", "tssi_dc_gain_cal", "OK")

            // ========== m) temp_comp(true) ==========
            currentFailedItem = "[m] temp_comp(true)"
            val tempMode = runTempComp(
                connection = connection,
                epOut = epOut,
                epIn = epIn,
                temp = currTemp,
                fullLog = fullLog,
                emitLog = emitBoth,
            )
            val tempModeLabel = tempModeName(tempMode)
            itemsDone++
            val mMsg = "[m] temp_comp(true) OK (temp=$currTemp, mode=$tempModeLabel)"
            emitBoth(LogLevel.INFO, mMsg, null)
            itemLogs += Mt7601uCalItemLog("m", "temp_comp(true)", "OK")

            // ========== n) set_rx_path(0), set_tx_dac(0), mac_set_ctrlch(false), bbp_set_ctrlch(false), bbp_set_bw(20MHz) ==========
            currentFailedItem = "[n] phy_post_config"
            runPostCalPhyConfig(connection, fullLog)
            itemsDone++
            val nMsg = "[n] rx_path=0, tx_dac=0, mac_ctrlch=0, bbp_ctrlch=0, bw=20MHz OK"
            emitBoth(LogLevel.TX, nMsg, null)
            itemLogs += Mt7601uCalItemLog("n", "rx_path/tx_dac/ctrlch/bw20", "OK")

            // Final MAC_SYS_CTRL == 0 and BBP R0 verification
            macSysCtrlFinal = verifyMacSysCtrlZero(connection, "post-calibration", fullLog)
            val postR0 = readBbpSerialFailFast(connection, 0, "BBP R0 post-check", fullLog).first
            if (Mt7601uBbpInitializer.isBbpVersionReady(postR0)) {
                bbpR0 = postR0
            }

            currentFailedItem = "none"
            val macHex = Mt7601uProtocol.formatU32Hex(macSysCtrlFinal)
            val headline = "Calibration OK ($itemsDone/$TOTAL_ACTIVE_ITEMS active; e,k skipped)"

            emitStep10Summary(
                passed = true,
                keyLine2 = "ItemsDone=$itemsDone/$TOTAL_ACTIVE_ITEMS (e,k skipped) | FailedItem=none",
                keyLine3 = "Temp(raw=$rawTemp, ref=${eeParams.refTemp}, curr=$currTemp, mode=$tempModeLabel) | TSSI_db=${tssiOutcome.tssiInitDb}",
                statusLine4 = "MAC_SYS_CTRL=$macHex | BBP_R0=0x%02X".format(bbpR0),
                errorCode = "NONE",
            )

            CalOutcome.Completed(
                Mt7601uCalResult(
                    itemsDone = itemsDone,
                    totalActiveItems = TOTAL_ACTIVE_ITEMS,
                    skippedItems = SKIPPED_ITEMS,
                    eepromParams = eeParams,
                    rawTemp = rawTemp,
                    currTemp = currTemp,
                    dpdTemp = dpdTemp,
                    tssiRes = tssiOutcome.res,
                    tssiInitDb = tssiOutcome.tssiInitDb,
                    tssiInitHvgaDb = tssiOutcome.tssiInitHvgaDb,
                    initialTssiOffset = tssiOutcome.initialTssiOffset,
                    tempModeLabel = tempModeLabel,
                    bbpVersionByte = bbpR0,
                    macSysCtrlValue = macSysCtrlFinal,
                    itemLogs = itemLogs,
                    summaryHeadline = headline,
                ),
            )
        } catch (e: Step10FailFastException) {
            val macHex = if (macSysCtrlFinal == -1) "N/A" else Mt7601uProtocol.formatU32Hex(macSysCtrlFinal)
            val r0Str = if (bbpR0 == 0) "N/A" else "0x%02X".format(bbpR0)
            emitBoth(LogLevel.ERROR, "Step 10 FAIL at ${e.failedItem}: ${e.detail}", REPLUG_AND_RELOAD_MESSAGE)
            emitStep10Summary(
                passed = false,
                keyLine2 = "ItemsDone=$itemsDone/$TOTAL_ACTIVE_ITEMS (e,k skipped) | FailedItem=${e.failedItem}",
                keyLine3 = e.detail.take(120),
                statusLine4 = "MAC_SYS_CTRL=$macHex | BBP_R0=$r0Str",
                errorCode = e.errorCode,
            )
            CalOutcome.FailFastError(e.failedItem, e.detail)
        } catch (e: Exception) {
            val detail = e.message ?: e::class.java.simpleName
            val macHex = if (macSysCtrlFinal == -1) "N/A" else Mt7601uProtocol.formatU32Hex(macSysCtrlFinal)
            val r0Str = if (bbpR0 == 0) "N/A" else "0x%02X".format(bbpR0)
            emitBoth(LogLevel.ERROR, "Step 10 exception at $currentFailedItem: $detail", REPLUG_AND_RELOAD_MESSAGE)
            emitStep10Summary(
                passed = false,
                keyLine2 = "ItemsDone=$itemsDone/$TOTAL_ACTIVE_ITEMS (e,k skipped) | FailedItem=$currentFailedItem",
                keyLine3 = detail.take(120),
                statusLine4 = "MAC_SYS_CTRL=$macHex | BBP_R0=$r0Str",
                errorCode = "EXCEPTION",
            )
            CalOutcome.FailFastError(currentFailedItem, detail)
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

    private data class McuOpResult(
        val seq: Int,
        val elapsedMs: Long,
    )

    private data class TssiCalOutcome(
        val res: List<Int>,
        val tssiInitDb: Int,
        val tssiInitHvgaDb: Int,
        val initialTssiOffset: Int,
    )

    private fun readBootupTemp(
        connection: UsbDeviceConnection,
        fullLog: (LogLevel, String, String?) -> Unit,
        emitLog: (LogLevel, String, String?) -> Unit,
    ): Int {
        val rfSet = readRegisterWithRaw(connection, "MT_RF_SETTING_0", MT_RF_SETTING_0, fullLog).first
        val rfBp = readRegisterWithRaw(connection, "MT_RF_BYPASS_0", MT_RF_BYPASS_0, fullLog).first

        writeReg32FailFast(connection, "MT_RF_BYPASS_0", MT_RF_BYPASS_0, 0, fullLog)
        writeReg32FailFast(connection, "MT_RF_SETTING_0", MT_RF_SETTING_0, 0x00000010, fullLog)
        writeReg32FailFast(connection, "MT_RF_BYPASS_0", MT_RF_BYPASS_0, 0x00000010, fullLog)

        var bbpVal = bbpRmw(connection, 47, 0x00, 0x10, "bootup_temp R47|=0x10", fullLog)
        writeBbpSerialFailFast(connection, 22, 0x40, "bootup_temp BBP R22<=0x40", fullLog)

        var polls = 0
        while (polls < 100 && (bbpVal and 0x10) != 0) {
            bbpVal = readBbpSerialFailFast(connection, 47, "bootup_temp poll R47", fullLog).first
            polls++
        }
        if ((bbpVal and 0x10) != 0) {
            emitLog(LogLevel.WARN, "[a] read_bootup_temp: BBP R47 bit4 did not clear after 100 polls (val=0x%02X)".format(bbpVal), null)
        }

        val tempU8 = readBbpR47Get(connection, bbpVal, BBP_R47_F_TEMP, fullLog)
        val rawTempS8 = tempU8.toByte().toInt()

        writeBbpSerialFailFast(connection, 22, 0x00, "bootup_temp BBP R22<=0x00", fullLog)
        var r21 = readBbpSerialFailFast(connection, 21, "bootup_temp R21", fullLog).first
        r21 = r21 or 0x02
        writeBbpSerialFailFast(connection, 21, r21, "bootup_temp BBP R21|=0x02", fullLog)
        r21 = r21 and 0x02.inv()
        writeBbpSerialFailFast(connection, 21, r21, "bootup_temp BBP R21&=~0x02", fullLog)

        writeReg32FailFast(connection, "MT_RF_BYPASS_0", MT_RF_BYPASS_0, 0, fullLog)
        writeReg32FailFast(connection, "MT_RF_SETTING_0", MT_RF_SETTING_0, rfSet, fullLog)
        writeReg32FailFast(connection, "MT_RF_BYPASS_0", MT_RF_BYPASS_0, rfBp, fullLog)

        return rawTempS8
    }

    private fun readBbpR47Get(
        connection: UsbDeviceConnection,
        cachedR47: Int,
        flag: Int,
        fullLog: (LogLevel, String, String?) -> Unit,
    ): Int {
        val r47Val = (flag and BBP_R47_FLAG_MASK) or (cachedR47 and BBP_R47_FLAG_MASK.inv())
        writeBbpSerialFailFast(connection, 47, r47Val, "bbp_r47_get R47<=0x%02X".format(r47Val), fullLog)
        Thread.sleep(1L) // Linux: usleep_range(500, 700)
        return readBbpSerialFailFast(connection, 49, "bbp_r47_get read R49", fullLog).first
    }

    private fun runTssiDcGainCal(
        connection: UsbDeviceConnection,
        eeParams: Mt7601uCalEepromParams,
        fullLog: (LogLevel, String, String?) -> Unit,
        emitLog: (LogLevel, String, String?) -> Unit,
    ): TssiCalOutcome {
        writeReg32FailFast(connection, "MT_RF_SETTING_0", MT_RF_SETTING_0, 0x00000030, fullLog)
        writeReg32FailFast(connection, "MT_RF_BYPASS_0", MT_RF_BYPASS_0, 0x000C0030, fullLog)
        verifyMacSysCtrlZero(connection, "tssi_dc_gain_cal", fullLog)

        writeBbpSerialFailFast(connection, 58, 0, "tssi BBP R58<=0", fullLog)
        writeBbpSerialFailFast(connection, 241, 0x02, "tssi BBP R241<=0x02", fullLog)
        writeBbpSerialFailFast(connection, 23, 0x08, "tssi BBP R23<=0x08", fullLog)
        val bbpR47Saved = readBbpSerialFailFast(connection, 47, "tssi save BBP R47", fullLog).first
        val rfVgaSaved = readRfCsrFailFast(connection, 5, 3, "tssi save RF B5 R3", fullLog)
        writeRfCsrFailFast(connection, 5, 3, 8, "tssi RF B5 R3<=0x08", fullLog)
        val rfMixerSaved = readRfCsrFailFast(connection, 4, 39, "tssi save RF B4 R39", fullLog)
        writeRfCsrFailFast(connection, 4, 39, 0, "tssi RF B4 R39<=0x00", fullLog)

        val res = IntArray(4)
        for (i in 0..3) {
            writeRfCsrFailFast(
                connection,
                4,
                39,
                if ((i and 1) != 0) rfMixerSaved else 0,
                "tssi[$i] RF B4 R39",
                fullLog,
            )
            writeBbpSerialFailFast(connection, 23, if (i < 2) 0x08 else 0x02, "tssi[$i] BBP R23", fullLog)
            writeRfCsrFailFast(connection, 5, 3, if (i < 2) 0x08 else 0x11, "tssi[$i] RF B5 R3", fullLog)

            writeBbpSerialFailFast(connection, 22, 0, "tssi[$i] BBP R22<=0", fullLog)
            writeBbpSerialFailFast(connection, 244, 0, "tssi[$i] BBP R244<=0", fullLog)
            writeBbpSerialFailFast(connection, 21, 1, "tssi[$i] BBP R21<=1", fullLog)
            Thread.sleep(1L) // Linux: udelay(1)
            writeBbpSerialFailFast(connection, 21, 0, "tssi[$i] BBP R21<=0", fullLog)

            writeBbpSerialFailFast(connection, 47, 0x50, "tssi[$i] BBP R47<=0x50", fullLog)
            val trigReg = if ((i and 1) != 0) 244 else 22
            val trigVal = if ((i and 1) != 0) 0x31 else 0x40
            writeBbpSerialFailFast(connection, trigReg, trigVal, "tssi[$i] BBP R$trigReg<=0x%02X".format(trigVal), fullLog)

            var cleared = false
            for (j in 20 downTo 1) {
                val r47 = readBbpSerialFailFast(connection, 47, "tssi[$i] poll R47", fullLog).first
                if ((r47 and 0x10) == 0) {
                    cleared = true
                    break
                }
            }
            if (!cleared) {
                emitLog(LogLevel.WARN, "[l] tssi_dc_gain_cal[$i]: BBP R47 bit4 did not clear in 20 polls", null)
            }
            writeBbpSerialFailFast(connection, 47, 0x40, "tssi[$i] BBP R47<=0x40", fullLog)
            res[i] = readBbpSerialFailFast(connection, 49, "tssi[$i] read BBP R49", fullLog).first.toByte().toInt()
        }

        val diff01 = (res[1] - res[0]) and 0xFFFF
        val diff23 = ((res[3] - res[2]) * 4) and 0xFFFF
        if (diff01 == 0 || diff23 == 0) {
            emitLog(
                LogLevel.WARN,
                "[l] tssi_dc_gain_cal: zero diff (res=${res.toList()}) -> lin2dBd=-10000",
                null,
            )
        }
        val tssiInitDb = lin2dBd(diff01)
        val tssiInitHvgaDb = lin2dBd(diff23)

        writeBbpSerialFailFast(connection, 22, 0, "tssi restore BBP R22<=0", fullLog)
        writeBbpSerialFailFast(connection, 244, 0, "tssi restore BBP R244<=0", fullLog)
        writeBbpSerialFailFast(connection, 21, 1, "tssi restore BBP R21<=1", fullLog)
        Thread.sleep(1L)
        writeBbpSerialFailFast(connection, 21, 0, "tssi restore BBP R21<=0", fullLog)

        writeReg32FailFast(connection, "MT_RF_BYPASS_0", MT_RF_BYPASS_0, 0, fullLog)
        writeReg32FailFast(connection, "MT_RF_SETTING_0", MT_RF_SETTING_0, 0, fullLog)

        writeRfCsrFailFast(connection, 5, 3, rfVgaSaved, "tssi restore RF B5 R3", fullLog)
        writeRfCsrFailFast(connection, 4, 39, rfMixerSaved, "tssi restore RF B4 R39", fullLog)
        writeBbpSerialFailFast(connection, 47, bbpR47Saved, "tssi restore BBP R47", fullLog)

        // mt7601u_set_initial_tssi(dev, tssi_init_db, tssi_init_hvga_db)
        val initOffset = -((tssiInitDb * eeParams.tssiSlope + eeParams.tssiOffset1) / 4096) + 10
        val alc1Old = readRegisterWithRaw(connection, "MT_TX_ALC_CFG_1", MT_TX_ALC_CFG_1, fullLog).first
        val alc1New = (alc1Old and MT_TX_ALC_CFG_1_TEMP_COMP.inv()) or
            (intToS6(initOffset) and MT_TX_ALC_CFG_1_TEMP_COMP)
        writeReg32FailFast(connection, "MT_TX_ALC_CFG_1", MT_TX_ALC_CFG_1, alc1New, fullLog)

        return TssiCalOutcome(
            res = res.toList(),
            tssiInitDb = tssiInitDb,
            tssiInitHvgaDb = tssiInitHvgaDb,
            initialTssiOffset = initOffset,
        )
    }

    private suspend fun runTempComp(
        connection: UsbDeviceConnection,
        epOut: UsbEndpoint,
        epIn: UsbEndpoint,
        temp: Int,
        fullLog: (LogLevel, String, String?) -> Unit,
        emitLog: (LogLevel, String, String?) -> Unit,
    ): Int {
        // PLL lock protect check (pll_lock_protect starts false at init_cal)
        if (temp < -50) {
            writeRfCsrFailFast(connection, 4, 4, 6, "temp_comp PLL lock protect RF B4 R4<=6", fullLog)
            val r10 = readRfCsrFailFast(connection, 4, 10, "temp_comp read RF B4 R10", fullLog)
            writeRfCsrFailFast(connection, 4, 10, r10 and 0x30.inv(), "temp_comp clear RF B4 R10 0x30", fullLog)
            emitLog(LogLevel.INFO, "[m] temp_comp: temp=$temp < -50 -> PLL lock protect ON", null)
        }

        val targetMode = determineTempMode(temp, on = true)
        if (targetMode == TEMP_MODE_NORMAL) {
            // Linux initializes dev->temp_mode = MT_TEMP_MODE_NORMAL (0), so mt7601u_bbp_temp returns 0 immediately.
            return targetMode
        }

        val (baseTable, bw20Table) = if (targetMode == TEMP_MODE_HIGH) {
            BBP_HIGH_TEMP to BBP_HIGH_TEMP_BW20
        } else {
            BBP_LOW_TEMP to BBP_LOW_TEMP_BW20
        }
        sendRandomWriteBbpAndWait(connection, epOut, epIn, "temp(${tempModeName(targetMode)})", baseTable, fullLog)
        sendRandomWriteBbpAndWait(connection, epOut, epIn, "temp(${tempModeName(targetMode)})_bw20", bw20Table, fullLog)
        return targetMode
    }

    private fun runPostCalPhyConfig(
        connection: UsbDeviceConnection,
        fullLog: (LogLevel, String, String?) -> Unit,
    ) {
        // init.c: mt7601u_set_rx_path(dev, 0) -> mt7601u_bbp_rmw(dev, 3, 0x18, 0)
        bbpRmw(connection, 3, 0x18, 0x00, "set_rx_path(0)", fullLog)
        // init.c: mt7601u_set_tx_dac(dev, 0) -> mt7601u_bbp_rmc(dev, 1, 0x18, 0)
        bbpRmc(connection, 1, 0x18, 0x00, "set_tx_dac(0)", fullLog)
        // init.c: mt7601u_mac_set_ctrlch(dev, false) -> mt7601u_rmc(dev, MT_TX_BAND_CFG, 1, 0)
        val bandCfg = readRegisterWithRaw(connection, "MT_TX_BAND_CFG", MT_TX_BAND_CFG, fullLog).first
        val newBandCfg = bandCfg and 1.inv()
        if (newBandCfg != bandCfg) {
            writeReg32FailFast(connection, "MT_TX_BAND_CFG", MT_TX_BAND_CFG, newBandCfg, fullLog)
        }
        // init.c: mt7601u_bbp_set_ctrlch(dev, false) -> mt7601u_bbp_rmc(dev, 3, 0x20, 0)
        bbpRmc(connection, 3, 0x20, 0x00, "bbp_set_ctrlch(false)", fullLog)
        // init.c: mt7601u_bbp_set_bw(dev, MT_BW_20) -> mt7601u_bbp_rmc(dev, 4, 0x18, 0)
        bbpRmc(connection, 4, 0x18, 0x00, "bbp_set_bw(MT_BW_20)", fullLog)
    }

    private suspend fun sendMcuCalibrateAndWait(
        connection: UsbDeviceConnection,
        epOut: UsbEndpoint,
        epIn: UsbEndpoint,
        calId: Int,
        calName: String,
        value: Int,
        fullLog: (LogLevel, String, String?) -> Unit,
    ): McuOpResult {
        val payload = buildCalibrationPayload(calId, value)
        return sendMcuCmdAndWait(
            connection = connection,
            epOut = epOut,
            epIn = epIn,
            cmd = CMD_CALIBRATION_OP,
            payload = payload,
            label = "$calName (cal_id=$calId, val=$value)",
            failTag = "$calName(cal_id=$calId)",
            fullLog = fullLog,
        )
    }

    private suspend fun sendRandomWriteBbpAndWait(
        connection: UsbDeviceConnection,
        epOut: UsbEndpoint,
        epIn: UsbEndpoint,
        label: String,
        entries: List<Pair<Int, Int>>,
        fullLog: (LogLevel, String, String?) -> Unit,
    ) {
        val payload = buildRandomWriteBbpPayload(entries)
        sendMcuCmdAndWait(
            connection = connection,
            epOut = epOut,
            epIn = epIn,
            cmd = CMD_RANDOM_WRITE,
            payload = payload,
            label = "CMD_RANDOM_WRITE $label (${entries.size} BBP pairs)",
            failTag = "CMD_RANDOM_WRITE($label)",
            fullLog = fullLog,
        )
    }

    private suspend fun sendMcuCmdAndWait(
        connection: UsbDeviceConnection,
        epOut: UsbEndpoint,
        epIn: UsbEndpoint,
        cmd: Int,
        payload: ByteArray,
        label: String,
        failTag: String,
        fullLog: (LogLevel, String, String?) -> Unit,
    ): McuOpResult {
        verifyMacSysCtrlZero(connection, "before $failTag", fullLog)

        val seq = Mt7601uMcuTester.nextSeqNumber()
        val txPacket = Mt7601uMcuTester.buildMcuCommandPacket(payload = payload, seq = seq, cmd = cmd)
        val txHex = ScsiBotProtocol.formatHex(txPacket)

        val tStartNs = System.nanoTime()
        val outRet = connection.bulkTransfer(epOut, txPacket, txPacket.size, MCU_CMD_SEND_TIMEOUT_MS)
        fullLog(
            if (outRet == txPacket.size) LogLevel.TX else LogLevel.ERROR,
            "MCU OUT $label seq=$seq -> $outRet/${txPacket.size}B",
            "TX Raw: $txHex",
        )
        if (outRet != txPacket.size) {
            throw Step10FailFastException(
                failTag,
                "bulkTransfer OUT returned $outRet (expected ${txPacket.size})",
                "MCU_OUT_ERR($failTag)",
            )
        }

        val rxBuffer = ByteArray(maxOf(Mt7601uMcuTester.MCU_RESP_URB_SIZE, epIn.maxPacketSize))
        var matched = false
        var lastMismatchDesc: String? = null
        for (attempt in 1..MCU_CAL_WAIT_ATTEMPTS) {
            val inRet = connection.bulkTransfer(epIn, rxBuffer, rxBuffer.size, MCU_CAL_WAIT_TIMEOUT_MS)
            if (inRet > 0) {
                val slice = rxBuffer.copyOfRange(0, inRet.coerceAtMost(rxBuffer.size))
                val header = Mt7601uMcuTester.parseResponseHeader(slice)
                val rxHex = ScsiBotProtocol.formatHex(slice)
                fullLog(
                    LogLevel.RX,
                    "MCU IN attempt $attempt/$MCU_CAL_WAIT_ATTEMPTS $failTag -> $inRet B (evt=${header?.evtType}, rx_seq=${header?.seq}, tx_seq=$seq)",
                    "RX Raw: $rxHex",
                )
                if (isCmdDoneMatchingSeq(slice, seq)) {
                    matched = true
                    break
                } else {
                    lastMismatchDesc = "evt=${header?.evtType}, rx_seq=${header?.seq} != tx_seq=$seq"
                }
            } else {
                fullLog(
                    LogLevel.WARN,
                    "MCU IN attempt $attempt/$MCU_CAL_WAIT_ATTEMPTS $failTag -> ret=$inRet",
                    null,
                )
            }
        }
        val elapsedMs = ((System.nanoTime() - tStartNs) / 1_000_000L).coerceAtLeast(0L)

        // Cleanly drain any leftover/duplicate packets on EP 0x85 after every command
        val drainedAfter = drainEp85(connection, epIn, fullLog)
        if (drainedAfter > 0) {
            fullLog(LogLevel.INFO, "Drained $drainedAfter extra packet(s) from EP 0x%02X after $failTag".format(epIn.address), null)
        }

        if (!matched) {
            val reason = if (lastMismatchDesc != null) {
                "CMD_DONE seq mismatch after ${MCU_CAL_WAIT_ATTEMPTS}x${MCU_CAL_WAIT_TIMEOUT_MS}ms ($lastMismatchDesc)"
            } else {
                "Timed out waiting for CMD_DONE seq=$seq (${MCU_CAL_WAIT_ATTEMPTS}x${MCU_CAL_WAIT_TIMEOUT_MS}ms)"
            }
            throw Step10FailFastException(failTag, reason, "MCU_TIMEOUT_OR_SEQ($failTag)")
        }

        verifyMacSysCtrlZero(connection, "after $failTag", fullLog)
        return McuOpResult(seq = seq, elapsedMs = elapsedMs)
    }

    private fun drainEp85(
        connection: UsbDeviceConnection,
        epIn: UsbEndpoint,
        fullLog: (LogLevel, String, String?) -> Unit,
    ): Int {
        val buf = ByteArray(maxOf(Mt7601uMcuTester.MCU_RESP_URB_SIZE, epIn.maxPacketSize))
        var drained = 0
        for (i in 0 until MCU_DRAIN_MAX_READS) {
            val ret = connection.bulkTransfer(epIn, buf, buf.size, MCU_DRAIN_TIMEOUT_MS)
            if (ret <= 0) break
            drained++
            val slice = buf.copyOfRange(0, ret.coerceAtMost(buf.size))
            val hdr = Mt7601uMcuTester.parseResponseHeader(slice)
            fullLog(
                LogLevel.INFO,
                "EP 0x%02X drain #$drained ($ret B): evt=${hdr?.evtType}, seq=${hdr?.seq}".format(epIn.address),
                "Raw: ${ScsiBotProtocol.formatHex(slice)}",
            )
        }
        return drained
    }

    private fun verifyMacSysCtrlZero(
        connection: UsbDeviceConnection,
        stage: String,
        fullLog: (LogLevel, String, String?) -> Unit,
    ): Int {
        val (value, raw) = readRegisterWithRaw(connection, "MT_MAC_SYS_CTRL ($stage)", MT_MAC_SYS_CTRL, fullLog)
        if (value != 0x00000000) {
            val hex = Mt7601uProtocol.formatU32Hex(value)
            fullLog(LogLevel.ERROR, "MT_MAC_SYS_CTRL 0x1004 ($stage) => $hex (!= 0x00000000)", raw)
            throw Step10FailFastException(
                "MAC_SYS_CTRL($stage)",
                "MT_MAC_SYS_CTRL became $hex (expected 0x00000000)",
                "MAC_SYS_CTRL_NONZERO($hex)",
            )
        }
        return value
    }

    private fun readFull256EepromFromEfuse(
        connection: UsbDeviceConnection,
        fullLog: (LogLevel, String, String?) -> Unit,
    ): ByteArray {
        val eeprom = ByteArray(Mt7601uEepromReader.MT7601U_EEPROM_SIZE)
        for (addr in 0 until Mt7601uEepromReader.MT7601U_EEPROM_SIZE step 16) {
            val (ctrl0, _) = readRegisterWithRaw(connection, "MT_EFUSE_CTRL", Mt7601uEepromReader.MT_EFUSE_CTRL, fullLog)
            val kick = Mt7601uEepromReader.buildEfuseCtrlKickValue(
                currentCtrl = ctrl0,
                addr = addr,
                mode = Mt7601uEepromReader.MT_EE_READ,
            )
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
            if (!kickDone) {
                throw Step10FailFastException("EFUSE_READ(0x%02X)".format(addr), "KICK timed out", "EFUSE_TIMEOUT")
            }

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
        logFullDetail: Boolean = false,
    ): Pair<Int, String> {
        waitBbpCsrNotBusy(connection, "pre-read $label", fullLog)
        val cmd = Mt7601uBbpInitializer.buildBbpSerialReadCommand(bbpReg)
        writeReg32FailFast(connection, "MT_BBP_CSR_CFG ($label)", Mt7601uBbpInitializer.MT_BBP_CSR_CFG, cmd, fullLog)
        val (csrVal, raw) = waitBbpCsrNotBusy(connection, "post-read $label", fullLog)
        val regInCsr = (csrVal ushr Mt7601uBbpInitializer.MT_BBP_CSR_CFG_REG_NUM_SHIFT) and 0xFF
        if (regInCsr != (bbpReg and 0xFF)) {
            throw Step10FailFastException(
                "BBP R$bbpReg ($label)",
                "REG_NUM mismatch: read REG_NUM=$regInCsr, expected=${bbpReg and 0xFF}",
                "BBP_REG_MISMATCH",
            )
        }
        if (logFullDetail) {
            fullLog(LogLevel.RX, "BBP R$bbpReg => 0x%02X ($label)".format(Mt7601uBbpInitializer.extractBbpValue(csrVal)), raw)
        }
        return Mt7601uBbpInitializer.extractBbpValue(csrVal) to raw
    }

    private fun waitBbpCsrNotBusy(
        connection: UsbDeviceConnection,
        label: String,
        fullLog: (LogLevel, String, String?) -> Unit,
    ): Pair<Int, String> {
        for (attempt in 1..Mt7601uBbpInitializer.BBP_CSR_BUSY_POLL_ATTEMPTS) {
            val (csrVal, raw) = readRegisterWithRaw(
                connection,
                "MT_BBP_CSR_CFG ($label)",
                Mt7601uBbpInitializer.MT_BBP_CSR_CFG,
                fullLog,
            )
            if (!Mt7601uBbpInitializer.isBbpBusy(csrVal)) {
                return csrVal to raw
            }
            if (attempt < Mt7601uBbpInitializer.BBP_CSR_BUSY_POLL_ATTEMPTS) {
                Thread.sleep(Mt7601uBbpInitializer.BBP_CSR_BUSY_POLL_DELAY_MS)
            }
        }
        throw Step10FailFastException("BBP CSR ($label)", "BUSY bit stayed set", "BBP_CSR_TIMEOUT")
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
            throw Step10FailFastException(
                "RF B$bank R$offset ($label)",
                "CSR returned B$rxBank R$rxReg != B$bank R$offset",
                "RF_CSR_ID_MISMATCH",
            )
        }
        return Mt7601uRfInitializer.extractRfData(csrVal)
    }

    private fun waitRfCsrKickClear(
        connection: UsbDeviceConnection,
        label: String,
        fullLog: (LogLevel, String, String?) -> Unit,
    ): Pair<Int, String> {
        for (attempt in 1..Mt7601uRfInitializer.RF_CSR_KICK_POLL_ATTEMPTS) {
            val (csrVal, raw) = readRegisterWithRaw(
                connection,
                "MT_RF_CSR_CFG ($label)",
                Mt7601uRfInitializer.MT_RF_CSR_CFG,
                fullLog,
            )
            if (!Mt7601uRfInitializer.isRfKickBusy(csrVal)) {
                return csrVal to raw
            }
            if (attempt < Mt7601uRfInitializer.RF_CSR_KICK_POLL_ATTEMPTS) {
                Thread.sleep(Mt7601uRfInitializer.RF_CSR_KICK_POLL_DELAY_MS)
            }
        }
        throw Step10FailFastException("RF CSR ($label)", "KICK bit stayed set", "RF_CSR_TIMEOUT")
    }

    private fun findInbandCmdOutEndpoint(intf: UsbInterface): UsbEndpoint? {
        var firstOut: UsbEndpoint? = null
        for (i in 0 until intf.endpointCount) {
            val ep = intf.getEndpoint(i)
            if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK &&
                ep.direction == UsbConstants.USB_DIR_OUT
            ) {
                if (ep.address == Mt7601uMcuTester.MT_EP_OUT_INBAND_CMD_ADDR) return ep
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
                if (ep.address == Mt7601uMcuTester.MT_EP_IN_CMD_RESP_ADDR) return ep
                bulkIns += ep
            }
        }
        return bulkIns.getOrNull(1) ?: bulkIns.firstOrNull()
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
        throw Step10FailFastException(
            "$registerName (0x%04X)".format(offset),
            "controlTransfer IN failed (last ret=$lastRet)",
            "USB_CTRL_IN_ERR",
        )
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
        throw Step10FailFastException(
            "$label (0x%04X)".format(wIndex),
            "controlTransfer OUT failed (last ret=$lastRet)",
            "USB_CTRL_OUT_ERR",
        )
    }
}
