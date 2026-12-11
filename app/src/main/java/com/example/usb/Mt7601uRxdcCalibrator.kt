package com.example.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Step 11: MT7601U rxdc_cal() + full Linux mt7601u_init_cal() sequence.
 *
 * Follows mainline Linux drivers/net/wireless/mediatek/mt7601u/phy.c (mt7601u_rxdc_cal +
 * mt7601u_init_cal) and regs.h EXACTLY:
 *   - Runs a..n in exact Linux order with mt7601u_rxdc_cal() at item (e) and item (k).
 *   - Reuses Step 10 (Mt7601uCalibrator) constants, EEPROM parser, calibration payload builders,
 *     TSSI/dBd math, and BBP temperature compensation tables without modifying Step 10.
 *   - ONLY during mt7601u_rxdc_cal() intro + BBP R158/R159 poll loop does MT_MAC_SYS_CTRL (0x1004)
 *     become 0x00000008 (MT_MAC_SYS_CTRL_ENABLE_RX, BIT(3)).
 *   - A finally block unconditionally writes MT_MAC_SYS_CTRL = 0x00000000 and reads it back
 *     to verify 0x00000000 on success, failure, timeout, exception, or coroutine cancel.
 *   - Never sets TX enable, channel, radio power-on (no CMD_POWER_SAVING_OP), and never reads EP 0x84.
 */
object Mt7601uRxdcCalibrator {

    // regs.h
    const val MT_MAC_SYS_CTRL = Mt7601uCalibrator.MT_MAC_SYS_CTRL // 0x1004
    const val MT_MAC_SYS_CTRL_ENABLE_RX = 1 shl 3 // BIT(3) = 0x00000008

    // phy.c: mt7601u_rxdc_cal() BBP R158/R159 pairs & polling limit
    const val RXDC_CAL_MAX_POLLS = 20
    const val RXDC_BBP_REG_SELECT = 158
    const val RXDC_BBP_REG_VALUE = 159
    const val RXDC_BBP158_POLL_SEL = 0x8C
    const val RXDC_BBP159_DONE_VAL = 0x0C

    const val TOTAL_INIT_CAL_ITEMS = 14 // a..n with e & k active

    val RXDC_INTRO_PAIRS: List<Pair<Int, Int>> = listOf(
        158 to 0x8D,
        159 to 0xFC,
        158 to 0x8C,
        159 to 0x4C,
    )

    val RXDC_OUTRO_PAIRS: List<Pair<Int, Int>> = listOf(
        158 to 0x8D,
        159 to 0xE0,
    )

    const val REPLUG_AND_RELOAD_MESSAGE =
        "Unplug and replug the dongle, then run Steps 1..10 again."

    fun buildRxdcIntroPayload(): ByteArray =
        Mt7601uCalibrator.buildRandomWriteBbpPayload(RXDC_INTRO_PAIRS)

    fun buildRxdcOutroPayload(): ByteArray =
        Mt7601uCalibrator.buildRandomWriteBbpPayload(RXDC_OUTRO_PAIRS)

    private class Step11FailFastException(
        val failedItem: String,
        val detail: String,
        val errorCode: String = failedItem,
        val restoreFailed: Boolean = false,
    ) : Exception("$failedItem: $detail")

    sealed interface RxdcCalOutcome {
        data class Completed(val result: Mt7601uRxdcCalResult) : RxdcCalOutcome
        data class FirmwareNotRunning(val comReg0Value: Int?) : RxdcCalOutcome
        data class FailFastError(
            val failedItem: String,
            val detail: String,
            val restoreFailed: Boolean = false,
            val macSysCtrlFinal: Int? = null,
            val message: String = REPLUG_AND_RELOAD_MESSAGE,
        ) : RxdcCalOutcome
    }

    suspend fun runRxdcCalibration(
        manager: UsbManager,
        device: UsbDevice,
        eepromBytes: ByteArray?,
        log: (LogLevel, String, String?) -> Unit,
        fullLog: (LogLevel, String, String?) -> Unit = log,
        onMacRestoreCriticalError: ((String) -> Unit)? = null,
    ): RxdcCalOutcome = withContext(Dispatchers.IO) {
        var connection: UsbDeviceConnection? = null
        var claimedInterface: UsbInterface? = null
        var bbpR0 = 0
        var macSysCtrlFinal = -1
        var macRestoreFailed = false
        var itemsDone = 0
        var currentFailedItem = "none"
        var currTemp: Int? = null
        var callEResult: Mt7601uRxdcCallDetail? = null
        var callKResult: Mt7601uRxdcCallDetail? = null
        val callsRan = mutableListOf<String>()

        val emitBoth: (LogLevel, String, String?) -> Unit = { level, title, detail ->
            log(level, title, detail)
            if (fullLog !== log) fullLog(level, title, detail)
        }

        fun formatCallsRanLabel(): String =
            if (callsRan.isEmpty()) "none" else "${callsRan.joinToString(",")} (${callsRan.size}/2)"

        fun formatPollsLabel(): String =
            "Polls(e=${callEResult?.pollsUsed ?: "N/A"}/$RXDC_CAL_MAX_POLLS, k=${callKResult?.pollsUsed ?: "N/A"}/$RXDC_CAL_MAX_POLLS)"

        fun emitStep11Summary(
            passed: Boolean,
            keyLine2: String,
            keyLine3: String,
            statusLine4: String,
            errorCode: String,
        ) {
            val (sTitle, sDetail) = StepLogFormatter.formatFiveLineStepSummary(
                step = 11,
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
                emitStep11Summary(
                    passed = false,
                    keyLine2 = "CallsRan=${formatCallsRanLabel()} | Items=0/$TOTAL_INIT_CAL_ITEMS",
                    keyLine3 = "${formatPollsLabel()} | $err",
                    statusLine4 = "MAC_SYS_CTRL=N/A | BBP_R0=N/A",
                    errorCode = err,
                )
                return@withContext RxdcCalOutcome.FailFastError(currentFailedItem, err)
            }

            val intf0 = device.getInterface(0)
            val epOut = findInbandCmdOutEndpoint(intf0)
            val epIn = findCmdRespInEndpoint(intf0)
            if (epOut == null || epIn == null) {
                val err = "Missing MCU endpoints on interface 0 (OUT=$epOut, IN=$epIn)"
                currentFailedItem = "MCU_ENDPOINTS"
                emitStep11Summary(
                    passed = false,
                    keyLine2 = "CallsRan=${formatCallsRanLabel()} | Items=0/$TOTAL_INIT_CAL_ITEMS",
                    keyLine3 = "${formatPollsLabel()} | $err",
                    statusLine4 = "MAC_SYS_CTRL=N/A | BBP_R0=N/A",
                    errorCode = err,
                )
                return@withContext RxdcCalOutcome.FailFastError(currentFailedItem, err)
            }

            emitBoth(
                LogLevel.STEP,
                "Step 11.1: Open 148F:7601 & verify FW / MAC_SYS_CTRL=0 / BBP R0 (rxdc_cal e,k active)",
                "EP OUT=0x%02X | EP IN=0x%02X | MAC_SYS_CTRL_ENABLE_RX=0x00000008 only in rxdc_cal".format(
                    epOut.address,
                    epIn.address,
                ),
            )

            connection = manager.openDevice(device)
            if (connection == null) {
                currentFailedItem = "OPEN_DEVICE"
                emitStep11Summary(
                    passed = false,
                    keyLine2 = "CallsRan=none | Items=0/$TOTAL_INIT_CAL_ITEMS",
                    keyLine3 = "${formatPollsLabel()} | openDevice() returned null",
                    statusLine4 = "MAC_SYS_CTRL=N/A | BBP_R0=N/A",
                    errorCode = "OPEN_DEVICE_NULL",
                )
                return@withContext RxdcCalOutcome.FailFastError(currentFailedItem, "openDevice() returned null")
            }

            val claimed = connection.claimInterface(intf0, true)
            fullLog(LogLevel.INFO, "claimInterface(0, force=true) -> $claimed", null)
            if (!claimed) {
                currentFailedItem = "CLAIM_INTERFACE"
                emitStep11Summary(
                    passed = false,
                    keyLine2 = "CallsRan=none | Items=0/$TOTAL_INIT_CAL_ITEMS",
                    keyLine3 = "${formatPollsLabel()} | claimInterface(0, force=true) returned false",
                    statusLine4 = "MAC_SYS_CTRL=N/A | BBP_R0=N/A",
                    errorCode = "CLAIM_INTERFACE_FALSE",
                )
                return@withContext RxdcCalOutcome.FailFastError(currentFailedItem, "claimInterface(0, force=true) returned false")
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
                emitStep11Summary(
                    passed = false,
                    keyLine2 = "CallsRan=none | Items=0/$TOTAL_INIT_CAL_ITEMS",
                    keyLine3 = "${formatPollsLabel()} | Firmware not running",
                    statusLine4 = "MAC_SYS_CTRL=N/A | BBP_R0=N/A",
                    errorCode = errCode,
                )
                return@withContext RxdcCalOutcome.FirmwareNotRunning(comReg0)
            }

            // Initial MAC_SYS_CTRL == 0x00000000 and BBP R0 ready
            macSysCtrlFinal = verifyMacSysCtrlZero(connection, "pre-step11", fullLog)
            bbpR0 = readBbpSerialFailFast(connection, 0, "BBP R0 pre-check", fullLog, logFullDetail = true).first
            if (!Mt7601uBbpInitializer.isBbpVersionReady(bbpR0)) {
                val r0Hex = "0x%02X".format(bbpR0)
                throw Step11FailFastException("BBP_R0", "BBP R0=$r0Hex not ready (run Steps 7-8 first)", "BBP_R0_NOT_READY")
            }

            val initialDrained = drainEp85(connection, epIn, fullLog)
            if (initialDrained > 0) {
                log(LogLevel.INFO, "Drained $initialDrained stale packet(s) from EP 0x%02X before Step 11".format(epIn.address), null)
            }

            // Load/parse EEPROM calibration fields reusing Step 10 parser
            val resolvedEeprom = if (eepromBytes != null && eepromBytes.size >= Mt7601uEepromReader.MT7601U_EEPROM_SIZE) {
                eepromBytes
            } else {
                log(LogLevel.INFO, "Reading 256B EEPROM from eFuse for Step 11 calibration...", null)
                readFull256EepromFromEfuse(connection, fullLog)
            }
            val eeParams = Mt7601uCalibrator.parseCalibrationEeprom(resolvedEeprom)

            // ========== a) read_bootup_temp ==========
            currentFailedItem = "[a] read_bootup_temp"
            val rawTemp = readBootupTemp(connection, fullLog, emitLog = emitBoth)
            val resolvedTemp = Mt7601uCalibrator.computeBootupTemp(rawTemp, eeParams.refTemp)
            currTemp = resolvedTemp
            val dpdTemp = resolvedTemp
            itemsDone++
            emitBoth(
                LogLevel.RX,
                "[a] read_bootup_temp OK (raw=%d, ref=%d, curr=%d, dpd=%d)".format(
                    rawTemp,
                    eeParams.refTemp,
                    resolvedTemp,
                    dpdTemp,
                ),
                null,
            )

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
                emitBoth(LogLevel.SUCCESS, "[$itemTag] $opName OK (${suffix}seq ${res.seq}, ${res.elapsedMs} ms)", null)
            }

            suspend fun executeRxdcCall(itemTag: String): Mt7601uRxdcCallDetail {
                currentFailedItem = "[$itemTag] rxdc_cal"
                callsRan += itemTag
                val detail = runSingleRxdcCal(
                    itemTag = itemTag,
                    connection = connection,
                    epOut = epOut,
                    epIn = epIn,
                    fullLog = fullLog,
                    emitBoth = emitBoth,
                    onMacStateUpdate = { restoredVal, failed ->
                        if (restoredVal != null) macSysCtrlFinal = restoredVal
                        if (failed) macRestoreFailed = true
                    },
                    onMacRestoreCriticalError = onMacRestoreCriticalError,
                )
                if (itemTag == "e") callEResult = detail else callKResult = detail
                if (!detail.converged) {
                    val lastHex = detail.finalBbp159?.let { "0x%02X".format(it) } ?: "N/A"
                    throw Step11FailFastException(
                        "[$itemTag] rxdc_cal",
                        "BBP R159 did not reach 0x0C in ${detail.pollsUsed}/$RXDC_CAL_MAX_POLLS polls (last=$lastHex)",
                        "RXDC_CAL_TIMEOUT($itemTag)",
                    )
                }
                return detail
            }

            // ========== b) CAL_R(1, 0) ==========
            runCalOp("b", "CAL_R", Mt7601uCalibrator.MCU_CAL_R, 0)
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
            emitBoth(LogLevel.TX, "[c] VCO cal OK (RF B0 R4 0x%02X -> 0x%02X, %d ms)".format(rfB0R4Before, rfB0R4New, vcoMs), null)

            // ========== d) CAL_TXDCOC(9, 0) ==========
            runCalOp("d", "CAL_TXDCOC", Mt7601uCalibrator.MCU_CAL_TXDCOC, 0)
            itemsDone++

            // ========== e) mt7601u_rxdc_cal() #1 ==========
            val resE = executeRxdcCall("e")
            itemsDone++
            emitBoth(
                LogLevel.SUCCESS,
                "[e] rxdc_cal OK (R158/R159 polls=%d, MAC_SYS_CTRL=0x%08X)".format(
                    resE.pollsUsed,
                    resE.macSysCtrlRestored ?: 0,
                ),
                null,
            )

            // ========== f) set_bw_filter(true): CAL_BW(6) TX=1, RX=0 ==========
            currentFailedItem = "[f] CAL_BW (TX=1)"
            val txBw = sendMcuCalibrateAndWait(connection, epOut, epIn, Mt7601uCalibrator.MCU_CAL_BW, "CAL_BW_TX", 1, fullLog)
            currentFailedItem = "[f] CAL_BW (RX=0)"
            val rxBw = sendMcuCalibrateAndWait(connection, epOut, epIn, Mt7601uCalibrator.MCU_CAL_BW, "CAL_BW_RX", 0, fullLog)
            itemsDone++
            val totalBwMs = txBw.elapsedMs + rxBw.elapsedMs
            emitBoth(LogLevel.SUCCESS, "[f] CAL_BW (TX=1, RX=0) OK (seq ${txBw.seq}/${rxBw.seq}, $totalBwMs ms)", null)

            // ========== g) CAL_LOFT(4, 0) ==========
            runCalOp("g", "CAL_LOFT", Mt7601uCalibrator.MCU_CAL_LOFT, 0)
            itemsDone++

            // ========== h) CAL_TXIQ(5, 0) ==========
            runCalOp("h", "CAL_TXIQ", Mt7601uCalibrator.MCU_CAL_TXIQ, 0)
            itemsDone++

            // ========== i) CAL_RXIQ(8, 0) ==========
            runCalOp("i", "CAL_RXIQ", Mt7601uCalibrator.MCU_CAL_RXIQ, 0)
            itemsDone++

            // ========== j) CAL_DPD(7, dpd_temp) ==========
            runCalOp("j", "CAL_DPD", Mt7601uCalibrator.MCU_CAL_DPD, dpdTemp, extraDesc = "temp=$dpdTemp")
            itemsDone++

            // ========== k) mt7601u_rxdc_cal() #2 ==========
            val resK = executeRxdcCall("k")
            itemsDone++
            emitBoth(
                LogLevel.SUCCESS,
                "[k] rxdc_cal OK (R158/R159 polls=%d, MAC_SYS_CTRL=0x%08X)".format(
                    resK.pollsUsed,
                    resK.macSysCtrlRestored ?: 0,
                ),
                null,
            )

            // ========== l) tssi_dc_gain_cal (incl. set_initial_tssi) ==========
            currentFailedItem = "[l] tssi_dc_gain_cal"
            val tssiOutcome = runTssiDcGainCal(connection, eeParams, fullLog, emitLog = emitBoth)
            itemsDone++
            emitBoth(
                LogLevel.RX,
                "[l] tssi_dc_gain_cal OK (res=${tssiOutcome.first}, tssi_db=${tssiOutcome.second})",
                null,
            )

            // ========== m) temp_comp(true) ==========
            currentFailedItem = "[m] temp_comp(true)"
            val tempMode = runTempComp(
                connection = connection,
                epOut = epOut,
                epIn = epIn,
                temp = resolvedTemp,
                fullLog = fullLog,
                emitLog = emitBoth,
            )
            val tempModeLabel = Mt7601uCalibrator.tempModeName(tempMode)
            itemsDone++
            emitBoth(LogLevel.INFO, "[m] temp_comp(true) OK (temp=$resolvedTemp, mode=$tempModeLabel)", null)

            // ========== n) set_rx_path(0), set_tx_dac(0), mac_set_ctrlch(false), bbp_set_ctrlch(false), bbp_set_bw(20MHz) ==========
            currentFailedItem = "[n] phy_post_config"
            runPostCalPhyConfig(connection, fullLog)
            itemsDone++
            emitBoth(LogLevel.TX, "[n] rx_path=0, tx_dac=0, mac_ctrlch=0, bbp_ctrlch=0, bw=20MHz OK", null)

            // Final MAC_SYS_CTRL == 0 and BBP R0 verification
            macSysCtrlFinal = verifyMacSysCtrlZero(connection, "post-step11", fullLog)
            val postR0 = readBbpSerialFailFast(connection, 0, "BBP R0 post-check", fullLog).first
            if (Mt7601uBbpInitializer.isBbpVersionReady(postR0)) {
                bbpR0 = postR0
            }

            val macHex = Mt7601uProtocol.formatU32Hex(macSysCtrlFinal)
            val headline = "RXDC Cal OK (e=${resE.pollsUsed}p, k=${resK.pollsUsed}p)"

            emitStep11Summary(
                passed = true,
                keyLine2 = "CallsRan=${formatCallsRanLabel()} | Items=$itemsDone/$TOTAL_INIT_CAL_ITEMS",
                keyLine3 = "${formatPollsLabel()} | Temp=$resolvedTemp ($tempModeLabel)",
                statusLine4 = "MAC_SYS_CTRL=$macHex | BBP_R0=0x%02X".format(bbpR0),
                errorCode = "NONE",
            )

            RxdcCalOutcome.Completed(
                Mt7601uRxdcCalResult(
                    callsRan = callsRan.toList(),
                    callE = resE,
                    callK = resK,
                    itemsDone = itemsDone,
                    totalItems = TOTAL_INIT_CAL_ITEMS,
                    currTemp = resolvedTemp,
                    bbpVersionByte = bbpR0,
                    macSysCtrlFinal = macSysCtrlFinal,
                    summaryHeadline = headline,
                ),
            )
        } catch (ce: CancellationException) {
            val macHex = if (macSysCtrlFinal == -1) "N/A" else Mt7601uProtocol.formatU32Hex(macSysCtrlFinal)
            val r0Str = if (bbpR0 == 0) "N/A" else "0x%02X".format(bbpR0)
            emitBoth(
                LogLevel.ERROR,
                "Step 11 cancelled at $currentFailedItem (MAC_SYS_CTRL=$macHex)",
                REPLUG_AND_RELOAD_MESSAGE,
            )
            emitStep11Summary(
                passed = false,
                keyLine2 = "CallsRan=${formatCallsRanLabel()} | FailedAt=$currentFailedItem",
                keyLine3 = "${formatPollsLabel()} | Cancelled",
                statusLine4 = "MAC_SYS_CTRL=$macHex | BBP_R0=$r0Str",
                errorCode = if (macRestoreFailed) "CANCELLED_AND_MAC_RESTORE_FAILED" else "CANCELLED",
            )
            throw ce
        } catch (e: Step11FailFastException) {
            val macHex = if (macSysCtrlFinal == -1) "N/A" else Mt7601uProtocol.formatU32Hex(macSysCtrlFinal)
            val r0Str = if (bbpR0 == 0) "N/A" else "0x%02X".format(bbpR0)
            val anyRestoreFail = macRestoreFailed || e.restoreFailed
            emitBoth(LogLevel.ERROR, "Step 11 FAIL at ${e.failedItem}: ${e.detail}", REPLUG_AND_RELOAD_MESSAGE)
            emitStep11Summary(
                passed = false,
                keyLine2 = "CallsRan=${formatCallsRanLabel()} | FailedAt=${e.failedItem}",
                keyLine3 = "${formatPollsLabel()} | ${e.detail.take(80)}",
                statusLine4 = "MAC_SYS_CTRL=$macHex | BBP_R0=$r0Str",
                errorCode = e.errorCode,
            )
            RxdcCalOutcome.FailFastError(
                failedItem = e.failedItem,
                detail = e.detail,
                restoreFailed = anyRestoreFail,
                macSysCtrlFinal = if (macSysCtrlFinal == -1) null else macSysCtrlFinal,
            )
        } catch (e: Exception) {
            val detail = e.message ?: e::class.java.simpleName
            val macHex = if (macSysCtrlFinal == -1) "N/A" else Mt7601uProtocol.formatU32Hex(macSysCtrlFinal)
            val r0Str = if (bbpR0 == 0) "N/A" else "0x%02X".format(bbpR0)
            emitBoth(LogLevel.ERROR, "Step 11 exception at $currentFailedItem: $detail", REPLUG_AND_RELOAD_MESSAGE)
            emitStep11Summary(
                passed = false,
                keyLine2 = "CallsRan=${formatCallsRanLabel()} | FailedAt=$currentFailedItem",
                keyLine3 = "${formatPollsLabel()} | ${detail.take(80)}",
                statusLine4 = "MAC_SYS_CTRL=$macHex | BBP_R0=$r0Str",
                errorCode = if (macRestoreFailed) "MAC_RESTORE_FAILED" else "EXCEPTION",
            )
            RxdcCalOutcome.FailFastError(
                failedItem = currentFailedItem,
                detail = detail,
                restoreFailed = macRestoreFailed,
                macSysCtrlFinal = if (macSysCtrlFinal == -1) null else macSysCtrlFinal,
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
     * Exact Linux phy.c mt7601u_rxdc_cal(dev):
     *   1. Read mac_ctrl (must be 0x00000000).
     *   2. Write MT_MAC_SYS_CTRL = MT_MAC_SYS_CTRL_ENABLE_RX (0x00000008).
     *   3. Write BBP intro pairs via CMD_RANDOM_WRITE (12).
     *   4. Loop i = 20 downTo 1: sleep (~300-500us / 1ms), BBP R158<=0x8C, check BBP R159 == 0x0C.
     *   5. Write MT_MAC_SYS_CTRL = 0x00000000 and BBP outro pairs via CMD_RANDOM_WRITE (12).
     *   6. In finally block (ALWAYS runs on success, failure, timeout, exception, or cancel):
     *      write MT_MAC_SYS_CTRL = 0x00000000, read back MT_MAC_SYS_CTRL, verify == 0x00000000.
     */
    private suspend fun runSingleRxdcCal(
        itemTag: String,
        connection: UsbDeviceConnection,
        epOut: UsbEndpoint,
        epIn: UsbEndpoint,
        fullLog: (LogLevel, String, String?) -> Unit,
        emitBoth: (LogLevel, String, String?) -> Unit,
        onMacStateUpdate: (restoredValue: Int?, restoreFailed: Boolean) -> Unit,
        onMacRestoreCriticalError: ((String) -> Unit)?,
    ): Mt7601uRxdcCallDetail {
        val tStartNs = System.nanoTime()
        val macBefore = verifyMacSysCtrlZero(connection, "before [$itemTag] rxdc_cal", fullLog)

        var pollsUsed = 0
        var converged = false
        var lastBbp159: Int? = null
        var restoreError: Step11FailFastException? = null
        var restoredValue: Int? = null
        var bodySucceeded = false

        try {
            // Enable RX ONLY (0x00000008) briefly while polling BBP R158/R159
            writeReg32FailFast(
                connection = connection,
                registerName = "MT_MAC_SYS_CTRL ([$itemTag] ENABLE_RX)",
                offset = MT_MAC_SYS_CTRL,
                value = MT_MAC_SYS_CTRL_ENABLE_RX,
                fullLog = fullLog,
            )

            sendRandomWriteBbpAndWaitNoMacCheck(
                connection = connection,
                epOut = epOut,
                epIn = epIn,
                label = "[$itemTag] rxdc_intro",
                entries = RXDC_INTRO_PAIRS,
                fullLog = fullLog,
            )

            for (poll in 1..RXDC_CAL_MAX_POLLS) {
                currentCoroutineContext().ensureActive()
                Thread.sleep(1L) // Linux: usleep_range(300, 500)
                writeBbpSerialFailFast(
                    connection = connection,
                    bbpReg = RXDC_BBP_REG_SELECT,
                    value = RXDC_BBP158_POLL_SEL,
                    label = "[$itemTag] rxdc poll#$poll R158<=0x8C",
                    fullLog = fullLog,
                )
                val (r159, r159Raw) = readBbpSerialFailFast(
                    connection = connection,
                    bbpReg = RXDC_BBP_REG_VALUE,
                    label = "[$itemTag] rxdc poll#$poll read R159",
                    fullLog = fullLog,
                )
                pollsUsed = poll
                lastBbp159 = r159
                fullLog(
                    LogLevel.RX,
                    "[$itemTag] rxdc_cal poll $poll/$RXDC_CAL_MAX_POLLS: BBP R159=0x%02X".format(r159),
                    r159Raw,
                )
                if (r159 == RXDC_BBP159_DONE_VAL) {
                    converged = true
                    break
                }
            }

            // Write MT_MAC_SYS_CTRL = 0 before outro as Linux does
            writeReg32FailFast(
                connection = connection,
                registerName = "MT_MAC_SYS_CTRL ([$itemTag] disable RX)",
                offset = MT_MAC_SYS_CTRL,
                value = 0x00000000,
                fullLog = fullLog,
            )

            sendRandomWriteBbpAndWaitNoMacCheck(
                connection = connection,
                epOut = epOut,
                epIn = epIn,
                label = "[$itemTag] rxdc_outro",
                entries = RXDC_OUTRO_PAIRS,
                fullLog = fullLog,
            )
            bodySucceeded = true
        } finally {
            // MANDATORY SAFETY RESTORE (runs on success, failure, timeout, exception, OR cancel)
            try {
                writeReg32FailFast(
                    connection = connection,
                    registerName = "MT_MAC_SYS_CTRL ([$itemTag] finally restore 0)",
                    offset = MT_MAC_SYS_CTRL,
                    value = 0x00000000,
                    fullLog = fullLog,
                )
                val (readBack, raw) = readRegisterWithRaw(
                    connection = connection,
                    registerName = "MT_MAC_SYS_CTRL ([$itemTag] finally verify)",
                    offset = MT_MAC_SYS_CTRL,
                    fullLog = fullLog,
                )
                restoredValue = readBack
                if (readBack != 0x00000000) {
                    val hex = Mt7601uProtocol.formatU32Hex(readBack)
                    val msg = "CRITICAL: MT_MAC_SYS_CTRL restore failed in [$itemTag] rxdc_cal! Read=$hex (expected 0x00000000)"
                    emitBoth(LogLevel.ERROR, msg, raw)
                    onMacStateUpdate(readBack, true)
                    onMacRestoreCriticalError?.invoke(msg)
                    restoreError = Step11FailFastException(
                        failedItem = "MAC_SYS_CTRL_RESTORE([$itemTag])",
                        detail = msg,
                        errorCode = "MAC_SYS_CTRL_NONZERO($hex)",
                        restoreFailed = true,
                    )
                } else {
                    onMacStateUpdate(readBack, false)
                }
            } catch (e: Exception) {
                val msg = "CRITICAL: Failed to restore/verify MT_MAC_SYS_CTRL=0x00000000 in [$itemTag] finally: ${e.message ?: e::class.java.simpleName}"
                emitBoth(LogLevel.ERROR, msg, null)
                onMacStateUpdate(restoredValue, true)
                onMacRestoreCriticalError?.invoke(msg)
                restoreError = Step11FailFastException(
                    failedItem = "MAC_SYS_CTRL_RESTORE([$itemTag])",
                    detail = msg,
                    errorCode = "MAC_SYS_CTRL_RESTORE_USB_ERR",
                    restoreFailed = true,
                )
            }
        }

        if (restoreError != null && bodySucceeded) {
            throw restoreError
        }

        val elapsedMs = ((System.nanoTime() - tStartNs) / 1_000_000L).coerceAtLeast(0L)
        return Mt7601uRxdcCallDetail(
            itemTag = itemTag,
            pollsUsed = pollsUsed,
            converged = converged,
            finalBbp159 = lastBbp159,
            macSysCtrlBefore = macBefore,
            macSysCtrlRestored = restoredValue,
            elapsedMs = elapsedMs,
        )
    }

    private data class McuOpResult(
        val seq: Int,
        val elapsedMs: Long,
    )

    private fun readBootupTemp(
        connection: UsbDeviceConnection,
        fullLog: (LogLevel, String, String?) -> Unit,
        emitLog: (LogLevel, String, String?) -> Unit,
    ): Int {
        val rfSet = readRegisterWithRaw(connection, "MT_RF_SETTING_0", Mt7601uCalibrator.MT_RF_SETTING_0, fullLog).first
        val rfBp = readRegisterWithRaw(connection, "MT_RF_BYPASS_0", Mt7601uCalibrator.MT_RF_BYPASS_0, fullLog).first

        writeReg32FailFast(connection, "MT_RF_BYPASS_0", Mt7601uCalibrator.MT_RF_BYPASS_0, 0, fullLog)
        writeReg32FailFast(connection, "MT_RF_SETTING_0", Mt7601uCalibrator.MT_RF_SETTING_0, 0x00000010, fullLog)
        writeReg32FailFast(connection, "MT_RF_BYPASS_0", Mt7601uCalibrator.MT_RF_BYPASS_0, 0x00000010, fullLog)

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

        val r47Val = (Mt7601uCalibrator.BBP_R47_F_TEMP and Mt7601uCalibrator.BBP_R47_FLAG_MASK) or
            (bbpVal and Mt7601uCalibrator.BBP_R47_FLAG_MASK.inv())
        writeBbpSerialFailFast(connection, 47, r47Val, "bbp_r47_get R47<=0x%02X".format(r47Val), fullLog)
        Thread.sleep(1L)
        val tempU8 = readBbpSerialFailFast(connection, 49, "bbp_r47_get read R49", fullLog).first
        val rawTempS8 = tempU8.toByte().toInt()

        writeBbpSerialFailFast(connection, 22, 0x00, "bootup_temp BBP R22<=0x00", fullLog)
        var r21 = readBbpSerialFailFast(connection, 21, "bootup_temp R21", fullLog).first
        r21 = r21 or 0x02
        writeBbpSerialFailFast(connection, 21, r21, "bootup_temp BBP R21|=0x02", fullLog)
        r21 = r21 and 0x02.inv()
        writeBbpSerialFailFast(connection, 21, r21, "bootup_temp BBP R21&=~0x02", fullLog)

        writeReg32FailFast(connection, "MT_RF_BYPASS_0", Mt7601uCalibrator.MT_RF_BYPASS_0, 0, fullLog)
        writeReg32FailFast(connection, "MT_RF_SETTING_0", Mt7601uCalibrator.MT_RF_SETTING_0, rfSet, fullLog)
        writeReg32FailFast(connection, "MT_RF_BYPASS_0", Mt7601uCalibrator.MT_RF_BYPASS_0, rfBp, fullLog)

        return rawTempS8
    }

    private fun runTssiDcGainCal(
        connection: UsbDeviceConnection,
        eeParams: Mt7601uCalEepromParams,
        fullLog: (LogLevel, String, String?) -> Unit,
        emitLog: (LogLevel, String, String?) -> Unit,
    ): Pair<List<Int>, Int> {
        writeReg32FailFast(connection, "MT_RF_SETTING_0", Mt7601uCalibrator.MT_RF_SETTING_0, 0x00000030, fullLog)
        writeReg32FailFast(connection, "MT_RF_BYPASS_0", Mt7601uCalibrator.MT_RF_BYPASS_0, 0x000C0030, fullLog)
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
            writeRfCsrFailFast(connection, 4, 39, if ((i and 1) != 0) rfMixerSaved else 0, "tssi[$i] RF B4 R39", fullLog)
            writeBbpSerialFailFast(connection, 23, if (i < 2) 0x08 else 0x02, "tssi[$i] BBP R23", fullLog)
            writeRfCsrFailFast(connection, 5, 3, if (i < 2) 0x08 else 0x11, "tssi[$i] RF B5 R3", fullLog)

            writeBbpSerialFailFast(connection, 22, 0, "tssi[$i] BBP R22<=0", fullLog)
            writeBbpSerialFailFast(connection, 244, 0, "tssi[$i] BBP R244<=0", fullLog)
            writeBbpSerialFailFast(connection, 21, 1, "tssi[$i] BBP R21<=1", fullLog)
            Thread.sleep(1L)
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
            emitLog(LogLevel.WARN, "[l] tssi_dc_gain_cal: zero diff (res=${res.toList()}) -> lin2dBd=-10000", null)
        }
        val tssiInitDb = Mt7601uCalibrator.lin2dBd(diff01)

        writeBbpSerialFailFast(connection, 22, 0, "tssi restore BBP R22<=0", fullLog)
        writeBbpSerialFailFast(connection, 244, 0, "tssi restore BBP R244<=0", fullLog)
        writeBbpSerialFailFast(connection, 21, 1, "tssi restore BBP R21<=1", fullLog)
        Thread.sleep(1L)
        writeBbpSerialFailFast(connection, 21, 0, "tssi restore BBP R21<=0", fullLog)

        writeReg32FailFast(connection, "MT_RF_BYPASS_0", Mt7601uCalibrator.MT_RF_BYPASS_0, 0, fullLog)
        writeReg32FailFast(connection, "MT_RF_SETTING_0", Mt7601uCalibrator.MT_RF_SETTING_0, 0, fullLog)

        writeRfCsrFailFast(connection, 5, 3, rfVgaSaved, "tssi restore RF B5 R3", fullLog)
        writeRfCsrFailFast(connection, 4, 39, rfMixerSaved, "tssi restore RF B4 R39", fullLog)
        writeBbpSerialFailFast(connection, 47, bbpR47Saved, "tssi restore BBP R47", fullLog)

        val initOffset = -((tssiInitDb * eeParams.tssiSlope + eeParams.tssiOffset1) / 4096) + 10
        val alc1Old = readRegisterWithRaw(connection, "MT_TX_ALC_CFG_1", Mt7601uCalibrator.MT_TX_ALC_CFG_1, fullLog).first
        val alc1New = (alc1Old and Mt7601uCalibrator.MT_TX_ALC_CFG_1_TEMP_COMP.inv()) or
            (Mt7601uCalibrator.intToS6(initOffset) and Mt7601uCalibrator.MT_TX_ALC_CFG_1_TEMP_COMP)
        writeReg32FailFast(connection, "MT_TX_ALC_CFG_1", Mt7601uCalibrator.MT_TX_ALC_CFG_1, alc1New, fullLog)

        return res.toList() to tssiInitDb
    }

    private suspend fun runTempComp(
        connection: UsbDeviceConnection,
        epOut: UsbEndpoint,
        epIn: UsbEndpoint,
        temp: Int,
        fullLog: (LogLevel, String, String?) -> Unit,
        emitLog: (LogLevel, String, String?) -> Unit,
    ): Int {
        if (temp < -50) {
            writeRfCsrFailFast(connection, 4, 4, 6, "temp_comp PLL lock protect RF B4 R4<=6", fullLog)
            val r10 = readRfCsrFailFast(connection, 4, 10, "temp_comp read RF B4 R10", fullLog)
            writeRfCsrFailFast(connection, 4, 10, r10 and 0x30.inv(), "temp_comp clear RF B4 R10 0x30", fullLog)
            emitLog(LogLevel.INFO, "[m] temp_comp: temp=$temp < -50 -> PLL lock protect ON", null)
        }

        val targetMode = Mt7601uCalibrator.determineTempMode(temp, on = true)
        if (targetMode == Mt7601uCalibrator.TEMP_MODE_NORMAL) {
            return targetMode
        }

        val (baseTable, bw20Table) = if (targetMode == Mt7601uCalibrator.TEMP_MODE_HIGH) {
            Mt7601uCalibrator.BBP_HIGH_TEMP to Mt7601uCalibrator.BBP_HIGH_TEMP_BW20
        } else {
            Mt7601uCalibrator.BBP_LOW_TEMP to Mt7601uCalibrator.BBP_LOW_TEMP_BW20
        }
        sendRandomWriteBbpAndWait(connection, epOut, epIn, "temp(${Mt7601uCalibrator.tempModeName(targetMode)})", baseTable, fullLog)
        sendRandomWriteBbpAndWait(connection, epOut, epIn, "temp(${Mt7601uCalibrator.tempModeName(targetMode)})_bw20", bw20Table, fullLog)
        return targetMode
    }

    private fun runPostCalPhyConfig(
        connection: UsbDeviceConnection,
        fullLog: (LogLevel, String, String?) -> Unit,
    ) {
        bbpRmw(connection, 3, 0x18, 0x00, "set_rx_path(0)", fullLog)
        bbpRmc(connection, 1, 0x18, 0x00, "set_tx_dac(0)", fullLog)
        val bandCfg = readRegisterWithRaw(connection, "MT_TX_BAND_CFG", Mt7601uCalibrator.MT_TX_BAND_CFG, fullLog).first
        val newBandCfg = bandCfg and 1.inv()
        if (newBandCfg != bandCfg) {
            writeReg32FailFast(connection, "MT_TX_BAND_CFG", Mt7601uCalibrator.MT_TX_BAND_CFG, newBandCfg, fullLog)
        }
        bbpRmc(connection, 3, 0x20, 0x00, "bbp_set_ctrlch(false)", fullLog)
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
        val payload = Mt7601uCalibrator.buildCalibrationPayload(calId, value)
        return sendMcuCmdAndWait(
            connection = connection,
            epOut = epOut,
            epIn = epIn,
            cmd = Mt7601uCalibrator.CMD_CALIBRATION_OP,
            payload = payload,
            label = "$calName (cal_id=$calId, val=$value)",
            failTag = "$calName(cal_id=$calId)",
            verifyMacZeroAroundCmd = true,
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
        val payload = Mt7601uCalibrator.buildRandomWriteBbpPayload(entries)
        sendMcuCmdAndWait(
            connection = connection,
            epOut = epOut,
            epIn = epIn,
            cmd = Mt7601uCalibrator.CMD_RANDOM_WRITE,
            payload = payload,
            label = "CMD_RANDOM_WRITE $label (${entries.size} BBP pairs)",
            failTag = "CMD_RANDOM_WRITE($label)",
            verifyMacZeroAroundCmd = true,
            fullLog = fullLog,
        )
    }

    private suspend fun sendRandomWriteBbpAndWaitNoMacCheck(
        connection: UsbDeviceConnection,
        epOut: UsbEndpoint,
        epIn: UsbEndpoint,
        label: String,
        entries: List<Pair<Int, Int>>,
        fullLog: (LogLevel, String, String?) -> Unit,
    ) {
        val payload = Mt7601uCalibrator.buildRandomWriteBbpPayload(entries)
        sendMcuCmdAndWait(
            connection = connection,
            epOut = epOut,
            epIn = epIn,
            cmd = Mt7601uCalibrator.CMD_RANDOM_WRITE,
            payload = payload,
            label = "CMD_RANDOM_WRITE $label (${entries.size} BBP pairs)",
            failTag = "CMD_RANDOM_WRITE($label)",
            verifyMacZeroAroundCmd = false,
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
        verifyMacZeroAroundCmd: Boolean,
        fullLog: (LogLevel, String, String?) -> Unit,
    ): McuOpResult {
        if (verifyMacZeroAroundCmd) {
            verifyMacSysCtrlZero(connection, "before $failTag", fullLog)
        }

        val seq = Mt7601uMcuTester.nextSeqNumber()
        val txPacket = Mt7601uMcuTester.buildMcuCommandPacket(payload = payload, seq = seq, cmd = cmd)
        val txHex = ScsiBotProtocol.formatHex(txPacket)

        val tStartNs = System.nanoTime()
        val outRet = connection.bulkTransfer(
            epOut,
            txPacket,
            txPacket.size,
            Mt7601uCalibrator.MCU_CMD_SEND_TIMEOUT_MS,
        )
        fullLog(
            if (outRet == txPacket.size) LogLevel.TX else LogLevel.ERROR,
            "MCU OUT $label seq=$seq -> $outRet/${txPacket.size}B",
            "TX Raw: $txHex",
        )
        if (outRet != txPacket.size) {
            throw Step11FailFastException(
                failTag,
                "bulkTransfer OUT returned $outRet (expected ${txPacket.size})",
                "MCU_OUT_ERR($failTag)",
            )
        }

        val rxBuffer = ByteArray(maxOf(Mt7601uMcuTester.MCU_RESP_URB_SIZE, epIn.maxPacketSize))
        var matched = false
        var lastMismatchDesc: String? = null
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
                val header = Mt7601uMcuTester.parseResponseHeader(slice)
                val rxHex = ScsiBotProtocol.formatHex(slice)
                fullLog(
                    LogLevel.RX,
                    "MCU IN attempt $attempt/${Mt7601uCalibrator.MCU_CAL_WAIT_ATTEMPTS} $failTag -> $inRet B (evt=${header?.evtType}, rx_seq=${header?.seq}, tx_seq=$seq)",
                    "RX Raw: $rxHex",
                )
                if (Mt7601uCalibrator.isCmdDoneMatchingSeq(slice, seq)) {
                    matched = true
                    break
                } else {
                    lastMismatchDesc = "evt=${header?.evtType}, rx_seq=${header?.seq} != tx_seq=$seq"
                }
            } else {
                fullLog(
                    LogLevel.WARN,
                    "MCU IN attempt $attempt/${Mt7601uCalibrator.MCU_CAL_WAIT_ATTEMPTS} $failTag -> ret=$inRet",
                    null,
                )
            }
        }
        val elapsedMs = ((System.nanoTime() - tStartNs) / 1_000_000L).coerceAtLeast(0L)

        val drainedAfter = drainEp85(connection, epIn, fullLog)
        if (drainedAfter > 0) {
            fullLog(LogLevel.INFO, "Drained $drainedAfter extra packet(s) from EP 0x%02X after $failTag".format(epIn.address), null)
        }

        if (!matched) {
            val reason = if (lastMismatchDesc != null) {
                "CMD_DONE seq mismatch after ${Mt7601uCalibrator.MCU_CAL_WAIT_ATTEMPTS}x${Mt7601uCalibrator.MCU_CAL_WAIT_TIMEOUT_MS}ms ($lastMismatchDesc)"
            } else {
                "Timed out waiting for CMD_DONE seq=$seq (${Mt7601uCalibrator.MCU_CAL_WAIT_ATTEMPTS}x${Mt7601uCalibrator.MCU_CAL_WAIT_TIMEOUT_MS}ms)"
            }
            throw Step11FailFastException(failTag, reason, "MCU_TIMEOUT_OR_SEQ($failTag)")
        }

        if (verifyMacZeroAroundCmd) {
            verifyMacSysCtrlZero(connection, "after $failTag", fullLog)
        }
        return McuOpResult(seq = seq, elapsedMs = elapsedMs)
    }

    private fun drainEp85(
        connection: UsbDeviceConnection,
        epIn: UsbEndpoint,
        fullLog: (LogLevel, String, String?) -> Unit,
    ): Int {
        val buf = ByteArray(maxOf(Mt7601uMcuTester.MCU_RESP_URB_SIZE, epIn.maxPacketSize))
        var drained = 0
        for (i in 0 until Mt7601uCalibrator.MCU_DRAIN_MAX_READS) {
            val ret = connection.bulkTransfer(epIn, buf, buf.size, Mt7601uCalibrator.MCU_DRAIN_TIMEOUT_MS)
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
            throw Step11FailFastException(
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
                throw Step11FailFastException("EFUSE_READ(0x%02X)".format(addr), "KICK timed out", "EFUSE_TIMEOUT")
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
            throw Step11FailFastException(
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
        throw Step11FailFastException("BBP CSR ($label)", "BUSY bit stayed set", "BBP_CSR_TIMEOUT")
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
            throw Step11FailFastException(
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
        throw Step11FailFastException("RF CSR ($label)", "KICK bit stayed set", "RF_CSR_TIMEOUT")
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
        throw Step11FailFastException(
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
        throw Step11FailFastException(
            "$label (0x%04X)".format(wIndex),
            "controlTransfer OUT failed (last ret=$lastRet)",
            "USB_CTRL_OUT_ERR",
        )
    }
}
