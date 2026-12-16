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
 * Step 14: Open Authentication + Association with ONE AP ("Tawhid"), strictly no data frames.
 *
 * Strictly uses Linux mainline drivers/net/wireless/mediatek/mt7601u/ register values:
 *   - regs.h, main.c, mac.h, mac.c, tx.c, phy.c, init.c, dma.h, dma.c, usb.h, usb.c, eeprom.c.
 *
 * Hard Caps & Rules:
 *   - Finds AP "Tawhid" dynamically by scanning ch 1, 6, 11 (never hard-codes BSSID).
 *   - Validates EEPROM + MT_TX_ALC_CFG_0 LIMIT_0 before any TX.
 *   - Omits HT Caps IE (45) in Association Request; does NOT retry with IE variants on rejection.
 *   - Max 3 tries for Auth Req, max 3 tries for Assoc Req, whole step < 10 s, timeout on every wait.
 *   - Best-effort ONE Deauth (reason 3) at end if associated.
 *   - finally ALWAYS runs mt7601u_mac_stop_hw(), restores BSSID / WCID 1 / WCID_DROP / filter / timing /
 *     rates / TX power / AGC, powers chip off, verifies MT_MAC_SYS_CTRL == 0x00000000 by read-back,
 *     and drains EP 0x84 / 0x85.
 */
object Mt7601uOpenAuthenticator {

    // Register addresses & masks verified against reference/linux-mt7601u/regs.h & main.c
    const val MT_MAC_BSSID_DW0 = 0x1010
    const val MT_MAC_BSSID_DW1 = 0x1014

    const val MT_WCID_DROP_0 = 0x106C // MT_WCID_DROP(1) = 0x106C + ((1 >> 5) * 4)
    const val MT_WCID_DROP_MASK_1 = 1 shl 1 // MT_WCID_DROP_MASK(1) = BIT(1) = 0x00000002

    const val MT_WCID_1_ADDR_DW0 = 0x1808 // MT_WCID_ADDR(1) = 0x1800 + 1 * 8
    const val MT_WCID_1_ADDR_DW1 = 0x180C
    const val MT_WCID_1_ATTR = 0xA804     // MT_WCID_ATTR(1) = 0xA800 + 1 * 4

    const val MT_BKOFF_SLOT_CFG = 0x1104
    const val MT_BKOFF_SLOT_CFG_SLOTTIME_MASK = 0x000000FF

    const val MT_HT_FBK_CFG0 = 0x1354
    const val MT_HT_FBK_CFG1 = 0x1358
    const val MT_LG_FBK_CFG0 = 0x135C
    const val MT_LG_FBK_CFG1 = 0x1360
    const val HT_FBK_CFG0_DEFAULT = 0x65432100 // main.c:157
    const val HT_FBK_CFG1_DEFAULT = 0xEDCBA980.toInt() // main.c:158
    const val LG_FBK_CFG0_DEFAULT = 0xEDCBA988.toInt() // main.c:159
    const val LG_FBK_CFG1_DEFAULT = 0x00002100 // main.c:160

    const val MT_LEGACY_BASIC_RATE = 0x1408
    const val MT_AUTO_RSP_CFG = 0x1404
    const val MT_AUTO_RSP_PREAMB_SHORT = 1 shl 4 // BIT(4) = 0x10 (mac.c:262)

    // init.c:238-245 / main.c:114-128:
    //   RX_FILTER_DISCOVERY (0x00017F93): receives beacons across all BSSs during discovery
    //   RX_FILTER_STA       (0x00017F97): sets MT_RX_FILTR_CFG_PROMISC (BIT 2) to drop non-U2M unicast
    const val RX_FILTER_DISCOVERY = Mt7601uPassiveScanner.RX_FILTER_PASSIVE_SCAN // 0x00017F93
    const val RX_FILTER_STA = RX_FILTER_DISCOVERY or Mt7601uPassiveScanner.MT_RX_FILTR_CFG_PROMISC // 0x00017F97

    // Budgets & hard caps
    val SCAN_CHANNELS = (1..13).toList()
    const val DISCOVERY_DWELL_MS = 260L
    const val AUTH_WAIT_MS = 400L
    const val ASSOC_WAIT_MS = 450L
    const val EP84_READ_TIMEOUT_MS = 60
    const val TX_BULK_TIMEOUT_MS = 500
    const val MAX_AUTH_TRIES = 3
    const val MAX_ASSOC_TRIES = 3
    const val MAX_DEAUTH_TRIES = 1
    const val MAX_STEP14_BUDGET_MS = 10_000L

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

    private class Step14FailFastException(
        val stage: String,
        val detail: String,
        val errorCode: String = stage,
        val restoreFailed: Boolean = false,
    ) : Exception("$stage: $detail")

    sealed interface OpenAuthAssocOutcome {
        data class Completed(val result: Mt7601uOpenAuthAssocResult) : OpenAuthAssocOutcome
        data class FirmwareNotRunning(val comReg0Value: Int?) : OpenAuthAssocOutcome
        data class FailFastError(
            val stage: String,
            val detail: String,
            val restoreFailed: Boolean = false,
            val macSysCtrlFinal: Int? = null,
            val partialResult: Mt7601uOpenAuthAssocResult? = null,
            val message: String = REPLUG_AND_RELOAD_MESSAGE,
        ) : OpenAuthAssocOutcome
    }

    suspend fun runOpenAuthAndAssoc(
        manager: UsbManager,
        device: UsbDevice,
        eepromBytes: ByteArray?,
        targetSsid: String = Mt7601uMgmtFrames.TARGET_SSID,
        log: (LogLevel, String, String?) -> Unit,
        fullLog: (LogLevel, String, String?) -> Unit = log,
        onMacRestoreCriticalError: ((String) -> Unit)? = null,
    ): OpenAuthAssocOutcome = withContext(Dispatchers.IO) {
        val trimmedTargetSsid = targetSsid.trim()
        val tStartNs = System.nanoTime()
        val deadlineMs = System.currentTimeMillis() + MAX_STEP14_BUDGET_MS

        var connection: UsbDeviceConnection? = null
        var claimedInterface: UsbInterface? = null
        var chipPoweredOn = false
        var bbpR0 = 0
        var macSysCtrlFinal = -1
        var macRestoreFailed = false
        var currentStage = "init"

        // Saved hardware registers for mandatory finally restoration
        var savedRxFilter: Int? = null
        var savedAutoRspCfg: Int? = null
        var savedTxAlcCfg0: Int? = null
        var savedTxPwrCfg0to4: IntArray? = null
        var savedTxPwrCfg7: Int? = null
        var savedTxPwrCfg9: Int? = null
        var savedBssidDw0: Int? = null
        var savedBssidDw1: Int? = null
        var savedBkoffSlotCfg: Int? = null
        var savedLegacyBasicRate: Int? = null
        var savedHtFbkCfg0: Int? = null
        var savedHtFbkCfg1: Int? = null
        var savedLgFbkCfg0: Int? = null
        var savedLgFbkCfg1: Int? = null
        var savedWcidDrop0: Int? = null
        var savedWcid1AddrDw0: Int? = null
        var savedWcid1AddrDw1: Int? = null
        var savedWcid1Attr: Int? = null
        var agcSave: Int? = null

        // Step 14 progress state
        var foundAp: Mt7601uMgmtFrames.ApCandidate? = null
        val seenByKey = LinkedHashMap<String, Mt7601uSeenAp>()
        var authTries = 0
        var authStatusCode: Int? = null
        var assocTries = 0
        var assocStatusCode: Int? = null
        var assocAid: Int? = null
        var deauthSent = false
        val txStatEntries = mutableListOf<Mt7601uTxStatEntry>()
        var unexpectedHex64: String? = null
        var unexpectedLabel: String? = null

        val emitBoth: (LogLevel, String, String?) -> Unit = { lvl, title, detail ->
            log(lvl, title, detail)
            if (fullLog !== log) fullLog(lvl, title, detail)
        }

        fun elapsedMs(): Long = ((System.nanoTime() - tStartNs) / 1_000_000L).coerceAtLeast(0L)

        fun checkBudget(stageLabel: String) {
            if (System.currentTimeMillis() >= deadlineMs) {
                throw Step14FailFastException(
                    stageLabel,
                    "Step 14 exceeded ${MAX_STEP14_BUDGET_MS}ms budget",
                    "TIME_BUDGET_EXCEEDED",
                )
            }
        }

        fun buildResult(headline: String, failed: Boolean, failureReason: String?): Mt7601uOpenAuthAssocResult {
            return Mt7601uOpenAuthAssocResult(
                targetSsid = trimmedTargetSsid,
                apFound = foundAp != null,
                apBssid = foundAp?.bssidString,
                apChannel = foundAp?.channel,
                apRssiDbm = foundAp?.rssiDbm,
                apCapInfo = foundAp?.capInfo,
                authTries = authTries,
                authStatusCode = authStatusCode,
                assocTries = assocTries,
                assocStatusCode = assocStatusCode,
                assocAid = assocAid,
                deauthSent = deauthSent,
                txStatEntries = txStatEntries.toList(),
                unexpectedResponseHex64 = unexpectedHex64,
                unexpectedResponseLabel = unexpectedLabel,
                macSysCtrlFinal = macSysCtrlFinal,
                elapsedMs = elapsedMs(),
                bbpVersionByte = bbpR0,
                summaryHeadline = headline,
                failed = failed,
                failureReason = failureReason,
                seenAps = seenByKey.values.sortedByDescending { it.rssiDbm },
            )
        }

        fun emitStep14Summary(passed: Boolean, errorCode: String) {
            val apStr = foundAp?.let { "\"${it.ssid}\" (${it.bssidString} ch${it.channel} ${it.rssiDbm}dBm)" }
                ?: "\"$trimmedTargetSsid\": NOT FOUND (seen=${seenByKey.size})"
            val authStr = authStatusCode?.toString() ?: "N/A"
            val assocStr = assocStatusCode?.toString() ?: "N/A"
            val aidStr = assocAid?.toString() ?: "N/A"
            val macHex = if (macSysCtrlFinal == -1) "N/A" else Mt7601uProtocol.formatU32Hex(macSysCtrlFinal)
            val r0Str = if (bbpR0 == 0) "N/A" else "0x%02X".format(bbpR0)
            val (sTitle, sDetail) = StepLogFormatter.formatFiveLineStepSummary(
                step = 14,
                passed = passed,
                keyLine2 = "AP=$apStr | Auth=$authStr (tries=$authTries/$MAX_AUTH_TRIES)",
                keyLine3 = "Assoc=$assocStr AID=$aidStr (tries=$assocTries/$MAX_ASSOC_TRIES) | Deauth=$deauthSent | TX_STAT=${txStatEntries.size}",
                statusLine4 = "MAC_SYS_CTRL=$macHex | BBP_R0=$r0Str | Elapsed=${elapsedMs()}ms",
                errorCode = errorCode,
            )
            emitBoth(if (passed) LogLevel.SUCCESS else LogLevel.ERROR, sTitle, sDetail)
        }

        fun drainTxStatFifo(conn: UsbDeviceConnection, tag: String) {
            for (i in 0 until 8) {
                val raw = readRegisterSafe(conn, Mt7601uActiveScanner.MT_TX_STAT_FIFO) ?: break
                val st = Mt7601uMgmtFrames.decodeTxStatFifo(raw)
                if (!st.valid) break
                val entry = st.toEntry()
                txStatEntries += entry
                fullLog(LogLevel.INFO, "TX_STAT($tag): ${entry.formattedShort()} [raw=${Mt7601uProtocol.formatU32Hex(raw)}]", null)
            }
        }

        try {
            if (device.interfaceCount == 0) {
                val err = "148F:7601 reports 0 USB interfaces"
                emitStep14Summary(false, "NO_USB_INTERFACE")
                return@withContext OpenAuthAssocOutcome.FailFastError("USB_INTERFACE", err)
            }

            val intf0 = device.getInterface(0)
            val epRx = findPktRxInEndpoint(intf0)
            val epCmdIn = findCmdRespInEndpoint(intf0)
            val bulkOuts = Mt7601uActiveScanner.resolveBulkOutEndpoints(intf0)
            val epCmdOut = bulkOuts.getOrNull(0)
            val epTxMgmt = bulkOuts.getOrNull(Mt7601uActiveScanner.MT_EP_OUT_AC_VO_IDX)

            if (epRx == null || epCmdIn == null || bulkOuts.size < 5 || epCmdOut == null || epTxMgmt == null) {
                val err = "Missing USB endpoints on if0"
                emitStep14Summary(false, "MISSING_ENDPOINTS")
                return@withContext OpenAuthAssocOutcome.FailFastError("ENDPOINTS", err)
            }
            if (epCmdOut.address != Mt7601uActiveScanner.MT_EP_OUT_INBAND_CMD) {
                val err = "Unexpected out_eps[0]=0x%02X".format(epCmdOut.address)
                emitStep14Summary(false, "EP_ORDER_MISMATCH")
                return@withContext OpenAuthAssocOutcome.FailFastError("EP_ORDER", err)
            }

            if (trimmedTargetSsid.isEmpty()) {
                val err = "Target SSID is empty"
                emitStep14Summary(false, "EMPTY_TARGET_SSID")
                return@withContext OpenAuthAssocOutcome.FailFastError(
                    stage = "TARGET_SSID",
                    detail = err,
                    partialResult = buildResult("Auth+Assoc FAIL (EMPTY_TARGET_SSID)", true, err),
                )
            }

            emitBoth(
                LogLevel.STEP,
                "Step 14.1: Open Auth + Assoc -> \"$trimmedTargetSsid\" (scan ch 1,6,11; no HT Caps; max 3 tries)",
                "EP_TX_VO=0x%02X | EP_RX=0x%02X | Budget=${MAX_STEP14_BUDGET_MS}ms".format(epTxMgmt.address, epRx.address),
            )

            connection = manager.openDevice(device)
            if (connection == null) {
                emitStep14Summary(false, "OPEN_DEVICE_NULL")
                return@withContext OpenAuthAssocOutcome.FailFastError("OPEN_DEVICE", "openDevice() returned null")
            }
            if (!connection.claimInterface(intf0, true)) {
                emitStep14Summary(false, "CLAIM_INTERFACE_FALSE")
                return@withContext OpenAuthAssocOutcome.FailFastError("CLAIM_INTERFACE", "claimInterface(0, force=true) returned false")
            }
            claimedInterface = intf0

            // 1. Verify firmware running (COM_REG0 == 1) & BBP R0 ready
            val (comReg0, comReg0Raw) = readRegisterWithRaw(connection, "MT_MCU_COM_REG0", Mt7601uProtocol.MT_MCU_COM_REG0, fullLog)
            if (comReg0 != 1) {
                val regHex = Mt7601uProtocol.formatU32Hex(comReg0)
                emitBoth(LogLevel.WARN, "MT_MCU_COM_REG0 => $regHex (!= 1)", comReg0Raw)
                emitStep14Summary(false, "COM_REG0=$regHex")
                return@withContext OpenAuthAssocOutcome.FirmwareNotRunning(comReg0)
            }

            bbpR0 = readBbpSerialFailFast(connection, 0, "Step 14 pre-check BBP R0", fullLog).first
            if (!Mt7601uBbpInitializer.isBbpVersionReady(bbpR0)) {
                throw Step14FailFastException("BBP_R0", "BBP R0=0x%02X not ready (run Steps 7-8 first)".format(bbpR0), "BBP_R0_NOT_READY")
            }

            val urbReadLen = if (Build.VERSION.SDK_INT >= 28) Mt7601uPassiveScanner.MT_RX_URB_SIZE else 16384
            val rxBuffer = ByteArray(urbReadLen)
            drainEp85(connection, epCmdIn, fullLog)
            drainEp84(connection, epRx, rxBuffer, fullLog)

            // 2. Validate EEPROM + MT_TX_ALC_CFG_0 LIMIT_0 BEFORE any TX
            currentStage = "eeprom_tx_power_check"
            val resolvedEeprom = if (eepromBytes != null && eepromBytes.size >= Mt7601uEepromReader.MT7601U_EEPROM_SIZE) {
                eepromBytes
            } else {
                readFull256EepromFromEfuse(connection, fullLog)
            }
            val eeCalParams = Mt7601uCalibrator.parseCalibrationEeprom(resolvedEeprom)

            val origAlcCfg0 = readRegisterWithRaw(connection, "MT_TX_ALC_CFG_0 (save)", Mt7601uActiveScanner.MT_TX_ALC_CFG_0, fullLog).first
            val txPowerOutcome = Mt7601uActiveScanner.validateAndComputeTxPower(resolvedEeprom, origAlcCfg0)
            val txPowerCfg = txPowerOutcome.config ?: throw Step14FailFastException(
                "EEPROM_TX_POWER",
                txPowerOutcome.errorReason ?: "Invalid EEPROM TX power",
                "EEPROM_TX_POWER_INVALID",
            )

            // Save all modified registers for mandatory finally restoration
            savedTxAlcCfg0 = origAlcCfg0
            savedTxPwrCfg0to4 = IntArray(5) { idx ->
                readRegisterWithRaw(connection, "MT_TX_PWR_CFG_$idx (save)", Mt7601uActiveScanner.MT_TX_PWR_CFG_0 + idx * 4, fullLog).first
            }
            savedTxPwrCfg7 = readRegisterWithRaw(connection, "MT_TX_PWR_CFG_7 (save)", Mt7601uActiveScanner.MT_TX_PWR_CFG_7, fullLog).first
            savedTxPwrCfg9 = readRegisterWithRaw(connection, "MT_TX_PWR_CFG_9 (save)", Mt7601uActiveScanner.MT_TX_PWR_CFG_9, fullLog).first
            savedRxFilter = readRegisterWithRaw(connection, "MT_RX_FILTR_CFG (save)", Mt7601uPassiveScanner.MT_RX_FILTR_CFG, fullLog).first
            savedAutoRspCfg = readRegisterWithRaw(connection, "MT_AUTO_RSP_CFG (save)", MT_AUTO_RSP_CFG, fullLog).first
            savedBssidDw0 = readRegisterWithRaw(connection, "MT_MAC_BSSID_DW0 (save)", MT_MAC_BSSID_DW0, fullLog).first
            savedBssidDw1 = readRegisterWithRaw(connection, "MT_MAC_BSSID_DW1 (save)", MT_MAC_BSSID_DW1, fullLog).first
            savedBkoffSlotCfg = readRegisterWithRaw(connection, "MT_BKOFF_SLOT_CFG (save)", MT_BKOFF_SLOT_CFG, fullLog).first
            savedLegacyBasicRate = readRegisterWithRaw(connection, "MT_LEGACY_BASIC_RATE (save)", MT_LEGACY_BASIC_RATE, fullLog).first
            savedHtFbkCfg0 = readRegisterWithRaw(connection, "MT_HT_FBK_CFG0 (save)", MT_HT_FBK_CFG0, fullLog).first
            savedHtFbkCfg1 = readRegisterWithRaw(connection, "MT_HT_FBK_CFG1 (save)", MT_HT_FBK_CFG1, fullLog).first
            savedLgFbkCfg0 = readRegisterWithRaw(connection, "MT_LG_FBK_CFG0 (save)", MT_LG_FBK_CFG0, fullLog).first
            savedLgFbkCfg1 = readRegisterWithRaw(connection, "MT_LG_FBK_CFG1 (save)", MT_LG_FBK_CFG1, fullLog).first
            savedWcidDrop0 = readRegisterWithRaw(connection, "MT_WCID_DROP(1) (save)", MT_WCID_DROP_0, fullLog).first
            savedWcid1AddrDw0 = readRegisterWithRaw(connection, "MT_WCID_ADDR(1)[0] (save)", MT_WCID_1_ADDR_DW0, fullLog).first
            savedWcid1AddrDw1 = readRegisterWithRaw(connection, "MT_WCID_ADDR(1)[1] (save)", MT_WCID_1_ADDR_DW1, fullLog).first
            savedWcid1Attr = readRegisterWithRaw(connection, "MT_WCID_ATTR(1) (save)", MT_WCID_1_ATTR, fullLog).first
            agcSave = readBbpSerialFailFast(connection, 66, "mt7601u_agc_save (BBP R66)", fullLog).first

            val stepConn = connection
            try {
                // ---------- PHASE A: DISCOVERY SCAN FOR "Tawhid" (LISTEN ONLY) ----------
                currentStage = "usb_dma_and_chip_on"
                val dmaCfgVal = Mt7601uPassiveScanner.buildUsbDmaConfigValue(epRx.maxPacketSize)
                writeReg32FailFast(stepConn, "MT_USB_DMA_CFG (config)", Mt7601uPassiveScanner.MT_USB_DMA_CFG, dmaCfgVal, fullLog)
                writeReg32FailFast(stepConn, "MT_USB_DMA_CFG (DROP=1)", Mt7601uPassiveScanner.MT_USB_DMA_CFG, dmaCfgVal or Mt7601uPassiveScanner.MT_USB_DMA_CFG_UDMA_RX_WL_DROP, fullLog)
                writeReg32FailFast(stepConn, "MT_USB_DMA_CFG (DROP=0)", Mt7601uPassiveScanner.MT_USB_DMA_CFG, dmaCfgVal and Mt7601uPassiveScanner.MT_USB_DMA_CFG_UDMA_RX_WL_DROP.inv(), fullLog)

                chipOnOff(stepConn, enable = true, fullLog = fullLog)
                chipPoweredOn = true

                writeReg32FailFast(stepConn, "MT_RX_FILTR_CFG (discovery)", Mt7601uPassiveScanner.MT_RX_FILTR_CFG, RX_FILTER_DISCOVERY, fullLog)
                waitWpdmaIdle(stepConn, "pre-discovery", 200, fullLog)

                currentStage = "discover_target_ap"
                val matchedCandidates = mutableListOf<Mt7601uMgmtFrames.ApCandidate>()
                for (ch in SCAN_CHANNELS) {
                    currentCoroutineContext().ensureActive()
                    checkBudget("discover_ch_$ch")

                    writeReg32FailFast(stepConn, "MT_MAC_SYS_CTRL (pause before ch$ch)", Mt7601uPassiveScanner.MT_MAC_SYS_CTRL, 0x00000000, fullLog)
                    waitWpdmaIdle(stepConn, "pre-ch$ch", 20, fullLog)
                    drainEp85(stepConn, epCmdIn, fullLog)
                    drainEp84(stepConn, epRx, rxBuffer, fullLog)

                    setChannelWithTxPower(
                        connection = stepConn,
                        epOut = epCmdOut,
                        epIn = epCmdIn,
                        channel = ch,
                        lnaGain = eeCalParams.lnaGain,
                        chanPower = txPowerCfg.chanPwr[ch - 1],
                        pwrCfg0Val = txPowerCfg.ch0DynPwrCfg0,
                        fullLog = fullLog,
                    )

                    writeReg32FailFast(stepConn, "MT_MAC_SYS_CTRL (ENABLE_RX ch$ch)", Mt7601uPassiveScanner.MT_MAC_SYS_CTRL, Mt7601uPassiveScanner.MT_MAC_SYS_CTRL_ENABLE_RX, fullLog)

                    val chDeadline = minOf(System.currentTimeMillis() + DISCOVERY_DWELL_MS, deadlineMs)
                    while (System.currentTimeMillis() < chDeadline) {
                        currentCoroutineContext().ensureActive()
                        val rem = (chDeadline - System.currentTimeMillis()).toInt().coerceIn(10, EP84_READ_TIMEOUT_MS)
                        val ret = stepConn.bulkTransfer(epRx, rxBuffer, rxBuffer.size, rem)
                        if (ret > 0) {
                            val parsed = Mt7601uMgmtFrames.parseBeaconOrProbeBufferForTargetAp(
                                buffer = rxBuffer,
                                length = ret,
                                targetSsid = trimmedTargetSsid,
                                tunedChannel = ch,
                                lnaGain = eeCalParams.lnaGain,
                                rssiOffset0 = eeCalParams.rssiOffset0,
                            )
                            for (ap in parsed.seenAps) {
                                val key = "${ap.bssidString}|${ap.ssid}|${ap.channel}"
                                val prev = seenByKey[key]
                                if (prev == null || ap.rssiDbm > prev.rssiDbm) {
                                    seenByKey[key] = Mt7601uSeenAp(
                                        ssid = ap.ssid,
                                        bssid = ap.bssidString,
                                        channel = ap.channel,
                                        rssiDbm = ap.rssiDbm,
                                    )
                                }
                            }
                            if (parsed.candidates.isNotEmpty()) {
                                matchedCandidates += parsed.candidates
                            }
                        } else if (ret < 0) {
                            delay(2L)
                        }
                    }
                }

                val targetAp = matchedCandidates.maxByOrNull { it.rssiDbm }
                if (targetAp == null) {
                    val seenList = seenByKey.values.sortedByDescending { it.rssiDbm }
                    val seenDetail = if (seenList.isEmpty()) {
                        "none"
                    } else {
                        seenList.joinToString("\n") { it.formattedQuotedLine() }
                    }
                    emitBoth(LogLevel.INFO, "Step 14 seen APs (${seenList.size})", seenDetail)
                    val inlineSeen = if (seenList.isEmpty()) {
                        "none"
                    } else {
                        seenList.joinToString("; ") { it.formattedQuotedLine() }
                    }
                    throw Step14FailFastException(
                        "AP_NOT_FOUND",
                        "Target AP SSID \"$trimmedTargetSsid\" not found on channels ${SCAN_CHANNELS.joinToString(",")}; seen (${seenList.size}): $inlineSeen",
                        "AP_NOT_FOUND",
                    )
                }
                foundAp = targetAp
                emitBoth(
                    LogLevel.SUCCESS,
                    "Step 14.2: Found \"${targetAp.ssid}\" BSSID=${targetAp.bssidString} ch=${targetAp.channel} RSSI=${targetAp.rssiDbm}dBm cap=0x%04X (matches=${matchedCandidates.size})".format(targetAp.capInfo),
                    "shortPreamble=${targetAp.shortPreamble}, shortSlot=${targetAp.shortSlot}, privacy=${targetAp.privacyEnabled}, basicRates=0x%03X".format(targetAp.basicRatesMask),
                )

                // ---------- PHASE B: STATION MODE JOIN SETUP ----------
                currentStage = "sta_join_setup"
                checkBudget(currentStage)

                writeReg32FailFast(stepConn, "MT_MAC_SYS_CTRL (pause for STA setup)", Mt7601uPassiveScanner.MT_MAC_SYS_CTRL, 0x00000000, fullLog)
                waitWpdmaIdle(stepConn, "pre-sta-setup", 50, fullLog)
                drainEp85(stepConn, epCmdIn, fullLog)
                drainEp84(stepConn, epRx, rxBuffer, fullLog)

                // Program chip own MAC (MT_MAC_ADDR_DW0 / DW1 with U2ME_MASK=0xFF)
                val chipDw0 = Mt7601uMacInitializer.buildMacAddrDw0(txPowerCfg.chipMac)
                val chipDw1 = Mt7601uMacInitializer.buildMacAddrDw1(txPowerCfg.chipMac)
                writeReg32FailFast(stepConn, "MT_MAC_ADDR_DW0", Mt7601uMacInitializer.MT_MAC_ADDR_DW0, chipDw0, fullLog)
                writeReg32FailFast(stepConn, "MT_MAC_ADDR_DW1", Mt7601uMacInitializer.MT_MAC_ADDR_DW1, chipDw1, fullLog)

                // Write AP BSSID to MT_MAC_BSSID_DW0 (0x1010) / DW1 (0x1014) (main.c:145)
                val bssidDw0 = Mt7601uMgmtFrames.macBytesToBssidDw0(targetAp.bssidBytes)
                val bssidDw1 = Mt7601uMgmtFrames.macBytesToBssidDw1(targetAp.bssidBytes) and 0xFFFF
                writeReg32FailFast(stepConn, "MT_MAC_BSSID_DW0", MT_MAC_BSSID_DW0, bssidDw0, fullLog)
                writeReg32FailFast(stepConn, "MT_MAC_BSSID_DW1", MT_MAC_BSSID_DW1, bssidDw1, fullLog)

                // Configure WCID 1 for AP (mac.c:355-369 mt7601u_mac_wcid_setup + main.c:228-229)
                writeReg32FailFast(stepConn, "MT_WCID_ATTR(1) (open vif=0)", MT_WCID_1_ATTR, 0x00000000, fullLog)
                writeReg32FailFast(stepConn, "MT_WCID_ADDR(1)[0]", MT_WCID_1_ADDR_DW0, bssidDw0, fullLog)
                writeReg32FailFast(stepConn, "MT_WCID_ADDR(1)[1]", MT_WCID_1_ADDR_DW1, bssidDw1, fullLog)
                val wcidDropCur = savedWcidDrop0 ?: 0
                writeReg32FailFast(stepConn, "MT_WCID_DROP(1) (clear bit 1)", MT_WCID_DROP_0, wcidDropCur and MT_WCID_DROP_MASK_1.inv(), fullLog)

                // Program EEPROM per-rate TX power (eeprom.c:237-327)
                for (i in 0 until 5) {
                    val w = txPowerCfg.byRateWords[i]
                    if (w != -1) {
                        writeReg32FailFast(stepConn, "MT_TX_PWR_CFG_$i", Mt7601uActiveScanner.MT_TX_PWR_CFG_0 + i * 4, w, fullLog)
                    }
                }
                val pwr1 = readRegisterWithRaw(stepConn, "MT_TX_PWR_CFG_1 (extra)", Mt7601uActiveScanner.MT_TX_PWR_CFG_1, fullLog).first
                val pwr2 = readRegisterWithRaw(stepConn, "MT_TX_PWR_CFG_2 (extra)", Mt7601uActiveScanner.MT_TX_PWR_CFG_2, fullLog).first
                val pwr4 = readRegisterWithRaw(stepConn, "MT_TX_PWR_CFG_4 (extra)", Mt7601uActiveScanner.MT_TX_PWR_CFG_4, fullLog).first
                writeReg32FailFast(stepConn, "MT_TX_PWR_CFG_7 (extra)", Mt7601uActiveScanner.MT_TX_PWR_CFG_7, ((pwr1 and 0xFF00) ushr 8) or ((pwr2 and 0xFF00) shl 8), fullLog)
                writeReg32FailFast(stepConn, "MT_TX_PWR_CFG_9 (extra)", Mt7601uActiveScanner.MT_TX_PWR_CFG_9, (pwr4 and 0xFF00) ushr 8, fullLog)

                // Tune AP channel with EEPROM TX power
                setChannelWithTxPower(
                    connection = stepConn,
                    epOut = epCmdOut,
                    epIn = epCmdIn,
                    channel = targetAp.channel,
                    lnaGain = eeCalParams.lnaGain,
                    chanPower = txPowerCfg.chanPwr[(targetAp.channel - 1).coerceIn(0, 13)],
                    pwrCfg0Val = txPowerCfg.ch0DynPwrCfg0,
                    fullLog = fullLog,
                )

                // Program basic rates, fallback rates, slot time, short preamble, and STA RX filter (main.c:155-178)
                writeReg32FailFast(stepConn, "MT_LEGACY_BASIC_RATE", MT_LEGACY_BASIC_RATE, targetAp.basicRatesMask, fullLog)
                writeReg32FailFast(stepConn, "MT_HT_FBK_CFG0", MT_HT_FBK_CFG0, HT_FBK_CFG0_DEFAULT, fullLog)
                writeReg32FailFast(stepConn, "MT_HT_FBK_CFG1", MT_HT_FBK_CFG1, HT_FBK_CFG1_DEFAULT, fullLog)
                writeReg32FailFast(stepConn, "MT_LG_FBK_CFG0", MT_LG_FBK_CFG0, LG_FBK_CFG0_DEFAULT, fullLog)
                writeReg32FailFast(stepConn, "MT_LG_FBK_CFG1", MT_LG_FBK_CFG1, LG_FBK_CFG1_DEFAULT, fullLog)

                val slotTime = if (targetAp.shortSlot) 9 else 20
                val newBkoff = ((savedBkoffSlotCfg ?: 0x00000209) and MT_BKOFF_SLOT_CFG_SLOTTIME_MASK.inv()) or slotTime
                writeReg32FailFast(stepConn, "MT_BKOFF_SLOT_CFG (slot=$slotTime)", MT_BKOFF_SLOT_CFG, newBkoff, fullLog)

                val baseAutoRsp = savedAutoRspCfg ?: Mt7601uActiveScanner.MT_AUTO_RSP_CFG_DEFAULT
                val newAutoRsp = if (targetAp.shortPreamble) {
                    baseAutoRsp or MT_AUTO_RSP_PREAMB_SHORT
                } else {
                    baseAutoRsp and MT_AUTO_RSP_PREAMB_SHORT.inv()
                }
                writeReg32FailFast(stepConn, "MT_AUTO_RSP_CFG", MT_AUTO_RSP_CFG, newAutoRsp, fullLog)

                // Start MAC TX + RX (init.c:230-255 mt7601u_mac_start) with STA RX filter
                writeReg32FailFast(stepConn, "MT_MAC_SYS_CTRL (ENABLE_TX)", Mt7601uPassiveScanner.MT_MAC_SYS_CTRL, Mt7601uActiveScanner.MT_MAC_SYS_CTRL_ENABLE_TX, fullLog)
                waitWpdmaIdle(stepConn, "sta-enable-tx", 200, fullLog)
                writeReg32FailFast(stepConn, "MT_RX_FILTR_CFG (STA)", Mt7601uPassiveScanner.MT_RX_FILTR_CFG, RX_FILTER_STA, fullLog)
                writeReg32FailFast(stepConn, "MT_MAC_SYS_CTRL (ENABLE_TX|RX)", Mt7601uPassiveScanner.MT_MAC_SYS_CTRL, Mt7601uActiveScanner.MT_MAC_SYS_CTRL_ENABLE_TX_RX, fullLog)
                waitWpdmaIdle(stepConn, "sta-enable-txrx", 50, fullLog)

                // ---------- PHASE C: AUTHENTICATION (OPEN SYSTEM, MAX 3 TRIES) ----------
                currentStage = "open_auth"
                val authMpdu = Mt7601uMgmtFrames.buildAuthRequestMpdu(targetAp.bssidBytes, txPowerCfg.chipMac)
                for (attempt in 1..MAX_AUTH_TRIES) {
                    currentCoroutineContext().ensureActive()
                    checkBudget("auth_try_$attempt")
                    authTries = attempt

                    val authPkt = Mt7601uMgmtFrames.buildTxPacketWithAck(
                        mpdu = authMpdu,
                        wcid = Mt7601uMgmtFrames.STA_WCID_IDX,
                        pktId = attempt, // 1..3
                    )
                    val txRet = stepConn.bulkTransfer(epTxMgmt, authPkt, authPkt.size, TX_BULK_TIMEOUT_MS)
                    if (txRet != authPkt.size) {
                        throw Step14FailFastException("TX_AUTH", "bulkTransfer OUT returned $txRet (expected ${authPkt.size})", "TX_AUTH_ERR")
                    }
                    emitBoth(LogLevel.TX, "Step 14.3: Auth Req #$attempt/$MAX_AUTH_TRIES sent (${authMpdu.size}B -> ${authPkt.size}B, wcid=1, ack_ctl=0x03)", null)

                    val waitEnd = minOf(System.currentTimeMillis() + AUTH_WAIT_MS, deadlineMs)
                    while (System.currentTimeMillis() < waitEnd) {
                        currentCoroutineContext().ensureActive()
                        val rem = (waitEnd - System.currentTimeMillis()).toInt().coerceIn(10, EP84_READ_TIMEOUT_MS)
                        val ret = stepConn.bulkTransfer(epRx, rxBuffer, rxBuffer.size, rem)
                        if (ret > 0) {
                            val parsed = Mt7601uMgmtFrames.parseAuthResponseBuffer(
                                buffer = rxBuffer,
                                length = ret,
                                chipMac = txPowerCfg.chipMac,
                                apBssid = targetAp.bssidBytes,
                            )
                            if (parsed.unexpectedHex64 != null && unexpectedHex64 == null) {
                                unexpectedHex64 = parsed.unexpectedHex64
                                unexpectedLabel = parsed.unexpectedDetail
                            }
                            if (parsed.authResponse != null) {
                                authStatusCode = parsed.authResponse.statusCode
                                if (parsed.authResponse.statusCode != 0) {
                                    unexpectedHex64 = parsed.authResponse.rawHex64
                                    unexpectedLabel = "Auth Resp status=${parsed.authResponse.statusCode}"
                                }
                                break
                            }
                        } else if (ret < 0) {
                            delay(2L)
                        }
                    }
                    drainTxStatFifo(stepConn, "auth#$attempt")
                    if (authStatusCode != null) break
                }

                if (authStatusCode == null) {
                    throw Step14FailFastException(
                        "AUTH_TIMEOUT",
                        "No Open Auth Response (alg=0, seq=2) after $authTries/$MAX_AUTH_TRIES tries",
                        "AUTH_TIMEOUT",
                    )
                }
                if (authStatusCode != 0) {
                    throw Step14FailFastException(
                        "AUTH_REJECTED",
                        "AP rejected Open Auth with status=$authStatusCode",
                        "AUTH_REJECTED_$authStatusCode",
                    )
                }
                emitBoth(LogLevel.SUCCESS, "Step 14.3: Open Auth PASS (status=0, tries=$authTries/$MAX_AUTH_TRIES)", null)

                // ---------- PHASE D: ASSOCIATION REQUEST (OMIT HT CAPS IE, MAX 3 TRIES ON TIMEOUT ONLY) ----------
                currentStage = "association"
                val assocMpdu = Mt7601uMgmtFrames.buildAssocRequestMpdu(
                    apBssid = targetAp.bssidBytes,
                    chipMac = txPowerCfg.chipMac,
                    apCapInfo = targetAp.capInfo,
                    listenInterval = Mt7601uMgmtFrames.DEFAULT_LISTEN_INTERVAL,
                    ssid = targetAp.ssid,
                    supportedRates = targetAp.supportedRates,
                    extendedRates = targetAp.extendedRates,
                )

                var assocRejectedByAp = false
                for (attempt in 1..MAX_ASSOC_TRIES) {
                    currentCoroutineContext().ensureActive()
                    checkBudget("assoc_try_$attempt")
                    assocTries = attempt

                    val assocPkt = Mt7601uMgmtFrames.buildTxPacketWithAck(
                        mpdu = assocMpdu,
                        wcid = Mt7601uMgmtFrames.STA_WCID_IDX,
                        pktId = 3 + attempt, // 4..6
                    )
                    val txRet = stepConn.bulkTransfer(epTxMgmt, assocPkt, assocPkt.size, TX_BULK_TIMEOUT_MS)
                    if (txRet != assocPkt.size) {
                        throw Step14FailFastException("TX_ASSOC", "bulkTransfer OUT returned $txRet (expected ${assocPkt.size})", "TX_ASSOC_ERR")
                    }
                    emitBoth(LogLevel.TX, "Step 14.4: Assoc Req #$attempt/$MAX_ASSOC_TRIES sent (${assocMpdu.size}B, NO HT Caps IE)", null)

                    val waitEnd = minOf(System.currentTimeMillis() + ASSOC_WAIT_MS, deadlineMs)
                    while (System.currentTimeMillis() < waitEnd) {
                        currentCoroutineContext().ensureActive()
                        val rem = (waitEnd - System.currentTimeMillis()).toInt().coerceIn(10, EP84_READ_TIMEOUT_MS)
                        val ret = stepConn.bulkTransfer(epRx, rxBuffer, rxBuffer.size, rem)
                        if (ret > 0) {
                            val parsed = Mt7601uMgmtFrames.parseAssocResponseBuffer(
                                buffer = rxBuffer,
                                length = ret,
                                chipMac = txPowerCfg.chipMac,
                                apBssid = targetAp.bssidBytes,
                            )
                            if (parsed.unexpectedHex64 != null && unexpectedHex64 == null) {
                                unexpectedHex64 = parsed.unexpectedHex64
                                unexpectedLabel = parsed.unexpectedDetail
                            }
                            val resp = parsed.assocResponse
                            if (resp != null) {
                                assocStatusCode = resp.statusCode
                                assocAid = resp.aid
                                if (resp.statusCode != 0) {
                                    // Rule: if AP rejects, show status + raw hex; do NOT retry with other variants.
                                    assocRejectedByAp = true
                                    unexpectedHex64 = resp.rawHex64
                                    unexpectedLabel = "Assoc Resp rejected status=${resp.statusCode} aid=${resp.aid}"
                                }
                                break
                            }
                        } else if (ret < 0) {
                            delay(2L)
                        }
                    }
                    drainTxStatFifo(stepConn, "assoc#$attempt")
                    if (assocStatusCode != null || assocRejectedByAp) break
                }

                if (assocStatusCode == null) {
                    throw Step14FailFastException(
                        "ASSOC_TIMEOUT",
                        "No Assoc Response after $assocTries/$MAX_ASSOC_TRIES tries",
                        "ASSOC_TIMEOUT",
                    )
                }
                if (assocStatusCode != 0) {
                    throw Step14FailFastException(
                        "ASSOC_REJECTED",
                        "AP rejected Assoc Req with status=$assocStatusCode (no variant retry)",
                        "ASSOC_REJECTED_$assocStatusCode",
                    )
                }

                emitBoth(
                    LogLevel.SUCCESS,
                    "Step 14.4: Association PASS (status=0, AID=$assocAid, tries=$assocTries/$MAX_ASSOC_TRIES)",
                    null,
                )

                // ---------- PHASE E: BEST-EFFORT SINGLE DEAUTH (REASON 3, LEAVING) ----------
                currentStage = "deauth_cleanup"
                if (System.currentTimeMillis() < deadlineMs - 100L) {
                    runCatching {
                        val deauthMpdu = Mt7601uMgmtFrames.buildDeauthMpdu(
                            apBssid = targetAp.bssidBytes,
                            chipMac = txPowerCfg.chipMac,
                            reasonCode = Mt7601uMgmtFrames.WLAN_REASON_DEAUTH_LEAVING,
                        )
                        val deauthPkt = Mt7601uMgmtFrames.buildTxPacketWithAck(
                            mpdu = deauthMpdu,
                            wcid = Mt7601uMgmtFrames.STA_WCID_IDX,
                            pktId = 7,
                        )
                        val dRet = stepConn.bulkTransfer(epTxMgmt, deauthPkt, deauthPkt.size, 300)
                        deauthSent = (dRet == deauthPkt.size)
                        delay(30L)
                        drainTxStatFifo(stepConn, "deauth")
                        emitBoth(
                            LogLevel.TX,
                            "Step 14.5: Deauth (reason=3) best-effort sent -> $dRet/${deauthPkt.size}B",
                            null,
                        )
                    }.onFailure { err ->
                        fullLog(LogLevel.WARN, "Best-effort Deauth failed (non-fatal): ${err.message}", null)
                    }
                }
            } finally {
                // MANDATORY FINALLY: mt7601u_mac_stop_hw + restore ALL modified registers + chip off + read-back verify
                val cleanupErrors = mutableListOf<String>()

                runCatching {
                    val bcnCfg = readRegisterWithRaw(stepConn, "MT_BEACON_TIME_CFG (stop)", Mt7601uPassiveScanner.MT_BEACON_TIME_CFG, fullLog).first
                    writeReg32FailFast(
                        stepConn,
                        "MT_BEACON_TIME_CFG (clear)",
                        Mt7601uPassiveScanner.MT_BEACON_TIME_CFG,
                        bcnCfg and Mt7601uPassiveScanner.MT_BEACON_TIME_CFG_STOP_MASK.inv(),
                        fullLog,
                    )
                }.onFailure { cleanupErrors += "bcn_cfg: ${it.message}" }

                runCatching {
                    pollRegClear(stepConn, "MT_USB_DMA_CFG TX_BUSY", Mt7601uPassiveScanner.MT_USB_DMA_CFG, Mt7601uPassiveScanner.MT_USB_DMA_CFG_TX_BUSY, 50, 2L, fullLog)
                    var qPoll = 0
                    while (qPoll < 40) {
                        val r438 = readRegisterSafe(stepConn, 0x0438) ?: break
                        val rA30 = (readRegisterSafe(stepConn, 0x0A30) ?: break) and 0xFF
                        val rA34 = (readRegisterSafe(stepConn, 0x0A34) ?: break) and 0x00FF00FF
                        if (r438 == 0 && rA30 == 0 && rA34 == 0) break
                        qPoll++
                        Thread.sleep(2L)
                    }
                    pollRegClear(stepConn, "MT_MAC_STATUS TX", Mt7601uPassiveScanner.MT_MAC_STATUS, Mt7601uPassiveScanner.MT_MAC_STATUS_TX, 50, 2L, fullLog)
                }.onFailure { cleanupErrors += "tx_stop_wait: ${it.message}" }

                runCatching {
                    writeReg32FailFast(stepConn, "MT_MAC_SYS_CTRL (finally=0)", Mt7601uPassiveScanner.MT_MAC_SYS_CTRL, 0x00000000, fullLog)
                }.onFailure { cleanupErrors += "mac_sys_ctrl_0: ${it.message}" }

                runCatching {
                    var okCount = 0
                    for (i in 0 until 30) {
                        val rxq = readRegisterSafe(stepConn, Mt7601uPassiveScanner.MT_RXQ_STA) ?: break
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
                    pollRegClear(stepConn, "MT_MAC_STATUS RX", Mt7601uPassiveScanner.MT_MAC_STATUS, Mt7601uPassiveScanner.MT_MAC_STATUS_RX, 50, 2L, fullLog)
                    pollRegClear(stepConn, "MT_USB_DMA_CFG RX_BUSY", Mt7601uPassiveScanner.MT_USB_DMA_CFG, Mt7601uPassiveScanner.MT_USB_DMA_CFG_RX_BUSY, 50, 2L, fullLog)
                }.onFailure { cleanupErrors += "rx_stop_wait: ${it.message}" }

                runCatching { drainTxStatFifo(stepConn, "finally") }

                // Restore WCID 1 & WCID_DROP(1), BSSID, timing, rates, filter, auto_rsp, TX power, AGC
                fun restoreReg(label: String, addr: Int, value: Int?) {
                    if (value == null) return
                    runCatching { writeReg32FailFast(stepConn, "$label (restore)", addr, value, fullLog) }
                        .onFailure { cleanupErrors += "$label: ${it.message}" }
                }

                restoreReg("MT_WCID_DROP(1)", MT_WCID_DROP_0, savedWcidDrop0)
                restoreReg("MT_WCID_ATTR(1)", MT_WCID_1_ATTR, savedWcid1Attr)
                restoreReg("MT_WCID_ADDR(1)[0]", MT_WCID_1_ADDR_DW0, savedWcid1AddrDw0)
                restoreReg("MT_WCID_ADDR(1)[1]", MT_WCID_1_ADDR_DW1, savedWcid1AddrDw1)
                restoreReg("MT_MAC_BSSID_DW0", MT_MAC_BSSID_DW0, savedBssidDw0)
                restoreReg("MT_MAC_BSSID_DW1", MT_MAC_BSSID_DW1, savedBssidDw1)
                restoreReg("MT_BKOFF_SLOT_CFG", MT_BKOFF_SLOT_CFG, savedBkoffSlotCfg)
                restoreReg("MT_LEGACY_BASIC_RATE", MT_LEGACY_BASIC_RATE, savedLegacyBasicRate)
                restoreReg("MT_HT_FBK_CFG0", MT_HT_FBK_CFG0, savedHtFbkCfg0)
                restoreReg("MT_HT_FBK_CFG1", MT_HT_FBK_CFG1, savedHtFbkCfg1)
                restoreReg("MT_LG_FBK_CFG0", MT_LG_FBK_CFG0, savedLgFbkCfg0)
                restoreReg("MT_LG_FBK_CFG1", MT_LG_FBK_CFG1, savedLgFbkCfg1)
                restoreReg("MT_TX_ALC_CFG_0", Mt7601uActiveScanner.MT_TX_ALC_CFG_0, savedTxAlcCfg0)
                savedTxPwrCfg0to4?.let { arr ->
                    for (i in arr.indices) restoreReg("MT_TX_PWR_CFG_$i", Mt7601uActiveScanner.MT_TX_PWR_CFG_0 + i * 4, arr[i])
                }
                restoreReg("MT_TX_PWR_CFG_7", Mt7601uActiveScanner.MT_TX_PWR_CFG_7, savedTxPwrCfg7)
                restoreReg("MT_TX_PWR_CFG_9", Mt7601uActiveScanner.MT_TX_PWR_CFG_9, savedTxPwrCfg9)
                restoreReg("MT_AUTO_RSP_CFG", MT_AUTO_RSP_CFG, savedAutoRspCfg)
                restoreReg("MT_RX_FILTR_CFG", Mt7601uPassiveScanner.MT_RX_FILTR_CFG, savedRxFilter)
                agcSave?.let { origAgc ->
                    runCatching { writeBbpSerialFailFast(stepConn, 66, origAgc, "mt7601u_agc_restore (BBP R66)", fullLog) }
                        .onFailure { cleanupErrors += "agc_restore: ${it.message}" }
                }

                if (chipPoweredOn) {
                    runCatching { chipOnOff(stepConn, enable = false, fullLog = fullLog) }
                        .onFailure { cleanupErrors += "chip_off: ${it.message}" }
                }

                try {
                    var (readBack, raw) = readRegisterWithRaw(stepConn, "MT_MAC_SYS_CTRL (finally verify)", Mt7601uPassiveScanner.MT_MAC_SYS_CTRL, fullLog)
                    if (readBack != 0x00000000) {
                        writeReg32FailFast(stepConn, "MT_MAC_SYS_CTRL (retry restore=0)", Mt7601uPassiveScanner.MT_MAC_SYS_CTRL, 0x00000000, fullLog)
                        val recheck = readRegisterWithRaw(stepConn, "MT_MAC_SYS_CTRL (re-verify)", Mt7601uPassiveScanner.MT_MAC_SYS_CTRL, fullLog)
                        readBack = recheck.first
                        raw = recheck.second
                    }
                    macSysCtrlFinal = readBack
                    if (readBack != 0x00000000) {
                        macRestoreFailed = true
                        val msg = "CRITICAL: MT_MAC_SYS_CTRL restore failed after Step 14! Read=${Mt7601uProtocol.formatU32Hex(readBack)}"
                        emitBoth(LogLevel.ERROR, msg, raw)
                        onMacRestoreCriticalError?.invoke(msg)
                    } else {
                        fullLog(LogLevel.INFO, "Step 14 finally verified: MT_MAC_SYS_CTRL == 0x00000000", raw)
                    }
                } catch (e: Exception) {
                    macRestoreFailed = true
                    val msg = "CRITICAL: Failed to verify MT_MAC_SYS_CTRL=0x00000000 in Step 14 finally: ${e.message}"
                    emitBoth(LogLevel.ERROR, msg, null)
                    onMacRestoreCriticalError?.invoke(msg)
                }

                runCatching {
                    drainEp84(stepConn, epRx, rxBuffer, fullLog)
                    drainEp85(stepConn, epCmdIn, fullLog)
                }
                if (cleanupErrors.isNotEmpty()) {
                    fullLog(LogLevel.WARN, "Step 14 cleanup notes: ${cleanupErrors.joinToString("; ")}", null)
                }
            }

            if (macRestoreFailed) {
                val err = "MT_MAC_SYS_CTRL restore verification failed"
                val partial = buildResult("Auth+Assoc FAIL (MAC_SYS_CTRL_RESTORE)", true, err)
                emitStep14Summary(false, "MAC_SYS_CTRL_RESTORE_FAILED")
                return@withContext OpenAuthAssocOutcome.FailFastError(
                    stage = "MAC_SYS_CTRL_RESTORE",
                    detail = err,
                    restoreFailed = true,
                    macSysCtrlFinal = if (macSysCtrlFinal == -1) null else macSysCtrlFinal,
                    partialResult = partial,
                )
            }

            val ap = foundAp!!
            val headline = "Auth+Assoc OK: ${ap.ssid} (${ap.bssidString} ch${ap.channel}) | AID=$assocAid (${elapsedMs()}ms)"
            emitStep14Summary(true, "NONE")
            OpenAuthAssocOutcome.Completed(buildResult(headline, false, null))
        } catch (ce: CancellationException) {
            emitStep14Summary(false, if (macRestoreFailed) "CANCELLED_AND_MAC_RESTORE_FAILED" else "CANCELLED")
            throw ce
        } catch (e: Step14FailFastException) {
            val partial = buildResult("Auth+Assoc FAIL (${e.stage})", true, "${e.stage}: ${e.detail}")
            emitBoth(LogLevel.ERROR, "Step 14 FAIL at ${e.stage}: ${e.detail}", unexpectedHex64?.let { "Hex64: $it" } ?: REPLUG_AND_RELOAD_MESSAGE)
            emitStep14Summary(false, e.errorCode)
            OpenAuthAssocOutcome.FailFastError(
                stage = e.stage,
                detail = e.detail,
                restoreFailed = macRestoreFailed || e.restoreFailed,
                macSysCtrlFinal = if (macSysCtrlFinal == -1) null else macSysCtrlFinal,
                partialResult = partial,
            )
        } catch (e: Exception) {
            val detail = e.message ?: e::class.java.simpleName
            val partial = buildResult("Auth+Assoc FAIL ($currentStage)", true, "$currentStage: $detail")
            emitBoth(LogLevel.ERROR, "Step 14 exception at $currentStage: $detail", REPLUG_AND_RELOAD_MESSAGE)
            emitStep14Summary(false, if (macRestoreFailed) "MAC_RESTORE_FAILED" else "EXCEPTION")
            OpenAuthAssocOutcome.FailFastError(
                stage = currentStage,
                detail = detail,
                restoreFailed = macRestoreFailed,
                macSysCtrlFinal = if (macSysCtrlFinal == -1) null else macSysCtrlFinal,
                partialResult = partial,
            )
        } finally {
            if (connection != null && claimedInterface != null) {
                runCatching { connection.releaseInterface(claimedInterface) }
            }
            if (connection != null) {
                runCatching { connection.close() }
            }
        }
    }

    private suspend fun setChannelWithTxPower(
        connection: UsbDeviceConnection,
        epOut: UsbEndpoint,
        epIn: UsbEndpoint,
        channel: Int,
        lnaGain: Int,
        chanPower: Int,
        pwrCfg0Val: Int,
        fullLog: (LogLevel, String, String?) -> Unit,
    ) {
        sendMcuCmdAndWait(
            connection = connection,
            epOut = epOut,
            epIn = epIn,
            cmd = Mt7601uPassiveScanner.CMD_RANDOM_WRITE,
            payload = Mt7601uPassiveScanner.buildRandomWriteRfPayload(Mt7601uPassiveScanner.buildFreqPlanRfPairs(channel)),
            label = "ch$channel RF freq_plan",
            failTag = "RF_FREQ_PLAN(ch$channel)",
            fullLog = fullLog,
        )

        val alcCur = readRegisterWithRaw(connection, "MT_TX_ALC_CFG_0 (ch$channel)", Mt7601uActiveScanner.MT_TX_ALC_CFG_0, fullLog).first
        writeReg32FailFast(connection, "MT_TX_ALC_CFG_0 (ch$channel)", Mt7601uActiveScanner.MT_TX_ALC_CFG_0, (alcCur and 0x3F3F.inv()) or (chanPower and 0x3F), fullLog)

        sendMcuCmdAndWait(
            connection = connection,
            epOut = epOut,
            epIn = epIn,
            cmd = Mt7601uPassiveScanner.CMD_RANDOM_WRITE,
            payload = Mt7601uCalibrator.buildRandomWriteBbpPayload(Mt7601uPassiveScanner.buildChannelBbpGainPairs(lnaGain)),
            label = "ch$channel BBP gain",
            failTag = "BBP_GAIN(ch$channel)",
            fullLog = fullLog,
        )

        // mt7601u_vco_cal()
        writeRfCsrFailFast(connection, 0, 4, 0x0A, "ch$channel vco_cal", fullLog)
        writeRfCsrFailFast(connection, 0, 5, 0x20, "ch$channel vco_cal", fullLog)
        val b0r4 = readRfCsrFailFast(connection, 0, 4, "ch$channel vco_cal", fullLog)
        writeRfCsrFailFast(connection, 0, 4, (b0r4 and 0xFF) or 0x80, "ch$channel vco_cal", fullLog)
        delay(2L)

        // mt7601u_bbp_set_bw(20)
        val r4Old = readBbpSerialFailFast(connection, 4, "ch$channel bw20", fullLog).first
        val r4New = r4Old and 0x18.inv()
        if (r4New != r4Old) writeBbpSerialFailFast(connection, 4, r4New, "ch$channel bw20", fullLog)

        sendMcuCmdAndWait(
            connection = connection,
            epOut = epOut,
            epIn = epIn,
            cmd = Mt7601uPassiveScanner.CMD_CALIBRATION_OP,
            payload = Mt7601uCalibrator.buildCalibrationPayload(Mt7601uPassiveScanner.MCU_CAL_BW, 0x00010001),
            label = "ch$channel CAL_BW TX",
            failTag = "CAL_BW_TX(ch$channel)",
            fullLog = fullLog,
        )
        sendMcuCmdAndWait(
            connection = connection,
            epOut = epOut,
            epIn = epIn,
            cmd = Mt7601uPassiveScanner.CMD_CALIBRATION_OP,
            payload = Mt7601uCalibrator.buildCalibrationPayload(Mt7601uPassiveScanner.MCU_CAL_BW, 0x00010000),
            label = "ch$channel CAL_BW RX",
            failTag = "CAL_BW_RX(ch$channel)",
            fullLog = fullLog,
        )

        // mt7601u_apply_ch14_fixup(ch)
        if (channel != 14) {
            val cur = readBbpSerialFailFast(connection, 4, "ch$channel fixup", fullLog).first
            writeBbpSerialFailFast(connection, 4, cur and 0x20.inv(), "ch$channel fixup", fullLog)
            writeBbpSerialFailFast(connection, 178, 0xFF, "ch$channel fixup", fullLog)
        } else {
            writeBbpSerialFailFast(connection, 4, 0x60, "ch14 fixup", fullLog)
            writeBbpSerialFailFast(connection, 178, 0x00, "ch14 fixup", fullLog)
        }

        writeReg32FailFast(connection, "MT_TX_PWR_CFG_0 (ch$channel)", Mt7601uActiveScanner.MT_TX_PWR_CFG_0, pwrCfg0Val, fullLog)
        val agcVal = Mt7601uPassiveScanner.computeAgcDefault(lnaGain)
        writeBbpSerialFailFast(connection, 66, agcVal, "ch$channel agc_reset", fullLog)
    }

    private fun chipOnOff(connection: UsbDeviceConnection, enable: Boolean, fullLog: (LogLevel, String, String?) -> Unit) {
        val cur = readRegisterWithRaw(connection, "MT_WLAN_FUN_CTRL", Mt7601uPassiveScanner.MT_WLAN_FUN_CTRL, fullLog).first
        writeReg32FailFast(connection, "MT_WLAN_FUN_CTRL (sync)", Mt7601uPassiveScanner.MT_WLAN_FUN_CTRL, cur, fullLog)
        Thread.sleep(1L)
        val next = if (enable) {
            cur or Mt7601uPassiveScanner.MT_WLAN_FUN_CTRL_WLAN_EN or Mt7601uPassiveScanner.MT_WLAN_FUN_CTRL_WLAN_CLK_EN
        } else {
            cur and Mt7601uPassiveScanner.MT_WLAN_FUN_CTRL_WLAN_EN.inv()
        }
        writeReg32FailFast(connection, "MT_WLAN_FUN_CTRL", Mt7601uPassiveScanner.MT_WLAN_FUN_CTRL, next, fullLog)
        Thread.sleep(1L)
        if (enable) {
            for (poll in 1..200) {
                val cmb = readRegisterWithRaw(connection, "MT_CMB_CTRL", Mt7601uPassiveScanner.MT_CMB_CTRL, fullLog).first
                if ((cmb and Mt7601uPassiveScanner.MT_CMB_CTRL_XTAL_RDY) != 0 &&
                    (cmb and Mt7601uPassiveScanner.MT_CMB_CTRL_PLL_LD) != 0
                ) {
                    return
                }
                Thread.sleep(1L)
            }
        }
    }

    private fun waitWpdmaIdle(connection: UsbDeviceConnection, stage: String, maxPolls: Int, fullLog: (LogLevel, String, String?) -> Unit) {
        val mask = Mt7601uPassiveScanner.MT_WPDMA_GLO_CFG_TX_DMA_BUSY or Mt7601uPassiveScanner.MT_WPDMA_GLO_CFG_RX_DMA_BUSY
        for (poll in 1..maxPolls) {
            val v = readRegisterWithRaw(connection, "MT_WPDMA_GLO_CFG ($stage)", Mt7601uPassiveScanner.MT_WPDMA_GLO_CFG, fullLog).first
            if ((v and mask) == 0) return
            Thread.sleep(1L)
        }
        throw Step14FailFastException("WPDMA_IDLE($stage)", "DMA busy after $maxPolls polls", "WPDMA_BUSY")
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
        fullLog: (LogLevel, String, String?) -> Unit,
    ) {
        val rxBuffer = ByteArray(maxOf(Mt7601uMcuTester.MCU_RESP_URB_SIZE, epIn.maxPacketSize))
        var firstSeq = 0
        for (retryAttempt in 0..1) {
            val seq = acquireNextMcuSeq()
            if (retryAttempt == 0) firstSeq = seq
            val txPacket = Mt7601uMcuTester.buildMcuCommandPacket(payload = payload, seq = seq, cmd = cmd)
            val outRet = connection.bulkTransfer(epOut, txPacket, txPacket.size, Mt7601uCalibrator.MCU_CMD_SEND_TIMEOUT_MS)
            if (outRet != txPacket.size) {
                throw Step14FailFastException(failTag, "bulkTransfer OUT returned $outRet (seq=$seq)", "MCU_OUT_ERR")
            }
            for (attempt in 1..Mt7601uCalibrator.MCU_CAL_WAIT_ATTEMPTS) {
                currentCoroutineContext().ensureActive()
                val inRet = connection.bulkTransfer(epIn, rxBuffer, rxBuffer.size, Mt7601uCalibrator.MCU_CAL_WAIT_TIMEOUT_MS)
                if (inRet > 0) {
                    val slice = rxBuffer.copyOfRange(0, inRet.coerceAtMost(rxBuffer.size))
                    val hdr = Mt7601uMcuTester.parseResponseHeader(slice)
                    if (hdr != null && hdr.isCmdDone && hdr.seq == seq) return
                }
            }
            drainEp85(connection, epIn, fullLog)
            if (retryAttempt == 1) {
                throw Step14FailFastException(failTag, "Timed out waiting for CMD_DONE (seq=$firstSeq,$seq)", "MCU_TIMEOUT($failTag)")
            }
        }
    }

    private fun drainEp85(connection: UsbDeviceConnection, epIn: UsbEndpoint, fullLog: (LogLevel, String, String?) -> Unit): Int {
        val buf = ByteArray(maxOf(Mt7601uMcuTester.MCU_RESP_URB_SIZE, epIn.maxPacketSize))
        var total = 0
        for (i in 0 until Mt7601uActiveScanner.MAX_EP_DRAIN_READS) {
            val ret = connection.bulkTransfer(epIn, buf, buf.size, Mt7601uActiveScanner.MCU_DRAIN_TIMEOUT_MS)
            if (ret <= 0) break
            total += ret
        }
        if (total > 0) fullLog(LogLevel.INFO, "Drained $total B from EP 0x%02X".format(epIn.address), null)
        return total
    }

    private fun drainEp84(connection: UsbDeviceConnection, epRx: UsbEndpoint, rxBuffer: ByteArray, fullLog: (LogLevel, String, String?) -> Unit): Int {
        var total = 0
        for (i in 0 until Mt7601uActiveScanner.MAX_EP_DRAIN_READS) {
            val ret = connection.bulkTransfer(epRx, rxBuffer, rxBuffer.size, Mt7601uActiveScanner.MCU_DRAIN_TIMEOUT_MS)
            if (ret <= 0) break
            total += ret
        }
        if (total > 0) fullLog(LogLevel.INFO, "Drained $total B from EP 0x%02X".format(epRx.address), null)
        return total
    }

    private fun readFull256EepromFromEfuse(connection: UsbDeviceConnection, fullLog: (LogLevel, String, String?) -> Unit): ByteArray {
        val eeprom = ByteArray(Mt7601uEepromReader.MT7601U_EEPROM_SIZE)
        for (addr in 0 until Mt7601uEepromReader.MT7601U_EEPROM_SIZE step 16) {
            val (ctrl0, _) = readRegisterWithRaw(connection, "MT_EFUSE_CTRL", Mt7601uEepromReader.MT_EFUSE_CTRL, fullLog)
            val kick = Mt7601uEepromReader.buildEfuseCtrlKickValue(ctrl0, addr, Mt7601uEepromReader.MT_EE_READ)
            writeReg32FailFast(connection, "MT_EFUSE_CTRL", Mt7601uEepromReader.MT_EFUSE_CTRL, kick, fullLog)
            var done = false
            var ctrlAfter = 0
            for (poll in 1..100) {
                ctrlAfter = readRegisterWithRaw(connection, "MT_EFUSE_CTRL", Mt7601uEepromReader.MT_EFUSE_CTRL, fullLog).first
                if ((ctrlAfter and Mt7601uEepromReader.MT_EFUSE_CTRL_KICK) == 0) {
                    done = true
                    break
                }
                Thread.sleep(1L)
            }
            if (!done) throw Step14FailFastException("EFUSE_READ(0x%02X)".format(addr), "KICK timed out", "EFUSE_TIMEOUT")
            if ((ctrlAfter and Mt7601uEepromReader.MT_EFUSE_CTRL_AOUT_MASK) == Mt7601uEepromReader.MT_EFUSE_CTRL_AOUT_MASK) {
                for (b in 0 until 16) eeprom[addr + b] = 0xFF.toByte()
            } else {
                for (w in 0 until 4) {
                    val word = readRegisterWithRaw(connection, "MT_EFUSE_DATA$w", Mt7601uEepromReader.MT_EFUSE_DATA_BASE + (w shl 2), fullLog).first
                    Mt7601uProtocol.writeLe32(eeprom, addr + w * 4, word)
                }
            }
        }
        return eeprom
    }

    private fun writeBbpSerialFailFast(connection: UsbDeviceConnection, bbpReg: Int, value: Int, label: String, fullLog: (LogLevel, String, String?) -> Unit) {
        waitBbpCsrNotBusy(connection, "pre-write $label", fullLog)
        writeReg32FailFast(connection, "MT_BBP_CSR_CFG ($label)", Mt7601uBbpInitializer.MT_BBP_CSR_CFG, Mt7601uBbpInitializer.buildBbpSerialWriteCommand(bbpReg, value), fullLog)
        waitBbpCsrNotBusy(connection, "post-write $label", fullLog)
    }

    private fun readBbpSerialFailFast(connection: UsbDeviceConnection, bbpReg: Int, label: String, fullLog: (LogLevel, String, String?) -> Unit): Pair<Int, String> {
        waitBbpCsrNotBusy(connection, "pre-read $label", fullLog)
        writeReg32FailFast(connection, "MT_BBP_CSR_CFG ($label)", Mt7601uBbpInitializer.MT_BBP_CSR_CFG, Mt7601uBbpInitializer.buildBbpSerialReadCommand(bbpReg), fullLog)
        val (csrVal, raw) = waitBbpCsrNotBusy(connection, "post-read $label", fullLog)
        return Mt7601uBbpInitializer.extractBbpValue(csrVal) to raw
    }

    private fun waitBbpCsrNotBusy(connection: UsbDeviceConnection, label: String, fullLog: (LogLevel, String, String?) -> Unit): Pair<Int, String> {
        for (attempt in 1..Mt7601uBbpInitializer.BBP_CSR_BUSY_POLL_ATTEMPTS) {
            val (v, raw) = readRegisterWithRaw(connection, "MT_BBP_CSR_CFG ($label)", Mt7601uBbpInitializer.MT_BBP_CSR_CFG, fullLog)
            if (!Mt7601uBbpInitializer.isBbpBusy(v)) return v to raw
            if (attempt < Mt7601uBbpInitializer.BBP_CSR_BUSY_POLL_ATTEMPTS) Thread.sleep(Mt7601uBbpInitializer.BBP_CSR_BUSY_POLL_DELAY_MS)
        }
        throw Step14FailFastException("BBP_CSR($label)", "BUSY bit stayed set", "BBP_CSR_TIMEOUT")
    }

    private fun writeRfCsrFailFast(connection: UsbDeviceConnection, bank: Int, offset: Int, value: Int, label: String, fullLog: (LogLevel, String, String?) -> Unit) {
        waitRfCsrKickClear(connection, "pre-write $label", fullLog)
        writeReg32FailFast(connection, "MT_RF_CSR_CFG ($label)", Mt7601uRfInitializer.MT_RF_CSR_CFG, Mt7601uRfInitializer.buildRfCsrWriteCommand(bank, offset, value), fullLog)
    }

    private fun readRfCsrFailFast(connection: UsbDeviceConnection, bank: Int, offset: Int, label: String, fullLog: (LogLevel, String, String?) -> Unit): Int {
        waitRfCsrKickClear(connection, "pre-read $label", fullLog)
        writeReg32FailFast(connection, "MT_RF_CSR_CFG ($label)", Mt7601uRfInitializer.MT_RF_CSR_CFG, Mt7601uRfInitializer.buildRfCsrReadCommand(bank, offset), fullLog)
        val (csrVal, _) = waitRfCsrKickClear(connection, "post-read $label", fullLog)
        return Mt7601uRfInitializer.extractRfData(csrVal)
    }

    private fun waitRfCsrKickClear(connection: UsbDeviceConnection, label: String, fullLog: (LogLevel, String, String?) -> Unit): Pair<Int, String> {
        for (attempt in 1..Mt7601uRfInitializer.RF_CSR_KICK_POLL_ATTEMPTS) {
            val (v, raw) = readRegisterWithRaw(connection, "MT_RF_CSR_CFG ($label)", Mt7601uRfInitializer.MT_RF_CSR_CFG, fullLog)
            if (!Mt7601uRfInitializer.isRfKickBusy(v)) return v to raw
            if (attempt < Mt7601uRfInitializer.RF_CSR_KICK_POLL_ATTEMPTS) Thread.sleep(Mt7601uRfInitializer.RF_CSR_KICK_POLL_DELAY_MS)
        }
        throw Step14FailFastException("RF_CSR($label)", "KICK bit stayed set", "RF_CSR_TIMEOUT")
    }

    private fun findPktRxInEndpoint(intf: UsbInterface): UsbEndpoint? {
        var firstIn: UsbEndpoint? = null
        for (i in 0 until intf.endpointCount) {
            val ep = intf.getEndpoint(i)
            if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK && ep.direction == UsbConstants.USB_DIR_IN) {
                if (ep.address == Mt7601uActiveScanner.MT_EP_IN_PKT_RX) return ep
                if (firstIn == null) firstIn = ep
            }
        }
        return firstIn
    }

    private fun findCmdRespInEndpoint(intf: UsbInterface): UsbEndpoint? {
        val bulkIns = mutableListOf<UsbEndpoint>()
        for (i in 0 until intf.endpointCount) {
            val ep = intf.getEndpoint(i)
            if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK && ep.direction == UsbConstants.USB_DIR_IN) {
                if (ep.address == Mt7601uActiveScanner.MT_EP_IN_CMD_RESP) return ep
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

    private fun readRegisterWithRaw(connection: UsbDeviceConnection, registerName: String, offset: Int, fullLog: (LogLevel, String, String?) -> Unit): Pair<Int, String> {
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
                return value to "0x%04X => %s | LE: %s".format(offset, Mt7601uProtocol.formatU32Hex(value), ScsiBotProtocol.formatHex(rawSlice))
            }
            fullLog(LogLevel.WARN, "controlTransfer IN: $registerName (0x%04X) attempt $attempt -> ret=$ret".format(offset), null)
            if (attempt < Mt7601uProtocol.MT_VEND_REQ_MAX_RETRY) Thread.sleep(Mt7601uProtocol.MT_VEND_RETRY_DELAY_MS)
        }
        throw Step14FailFastException("$registerName (0x%04X)".format(offset), "controlTransfer IN failed (last ret=$lastRet)", "USB_CTRL_IN_ERR")
    }

    private fun writeReg32FailFast(connection: UsbDeviceConnection, registerName: String, offset: Int, value: Int, fullLog: (LogLevel, String, String?) -> Unit) {
        writeVendorSingleFailFast(connection, "$registerName[lo]", value and 0xFFFF, offset, fullLog)
        writeVendorSingleFailFast(connection, "$registerName[hi]", (value ushr 16) and 0xFFFF, offset + 2, fullLog)
    }

    private fun writeVendorSingleFailFast(connection: UsbDeviceConnection, label: String, wValue: Int, wIndex: Int, fullLog: (LogLevel, String, String?) -> Unit) {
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
            fullLog(LogLevel.WARN, "WRITE $label (addr=0x%04X) attempt #$attempt -> ret=$ret".format(wIndex), null)
            if (attempt < Mt7601uProtocol.MT_VEND_REQ_MAX_RETRY) Thread.sleep(Mt7601uProtocol.MT_VEND_RETRY_DELAY_MS)
        }
        throw Step14FailFastException("$label (0x%04X)".format(wIndex), "controlTransfer OUT failed (last ret=$lastRet)", "USB_CTRL_OUT_ERR")
    }
}
