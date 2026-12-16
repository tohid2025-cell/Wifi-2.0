package com.example.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Step 15b: WPA2-PSK (CCMP) Auth + RSN Assoc + 4-Way Handshake M1 -> M2 -> M3 MIC Verify.
 *
 * Strictly stops after verifying M3 MIC ("M3 MIC OK" / "M3 MIC FAIL"):
 *   - Does NOT send EAPOL M4
 *   - Does NOT install pairwise/group keys into MT_WCID_KEY / MT_WCID_ATTR
 *   - Sends no data traffic after M2
 *
 * Hardware values strictly match reference/linux-mt7601u/
 * (regs.h, main.c, mac.h, mac.c, tx.c, phy.c, init.c, dma.h, dma.c, usb.h, usb.c, eeprom.c).
 *
 * Security rule: Passphrase, PMK, PTK, KCK, KEK, TK, SNonce, ANonce are NEVER logged,
 * stored, exported, or surfaced in UI state; temporary buffers are zeroed after use.
 */
object Mt7601uWpa2Authenticator {

    const val MT_MAC_BSSID_DW0 = 0x1010
    const val MT_MAC_BSSID_DW1 = 0x1014

    const val MT_WCID_DROP_0 = 0x106C
    const val MT_WCID_DROP_MASK_1 = 1 shl 1

    const val MT_WCID_1_ADDR_DW0 = 0x1808
    const val MT_WCID_1_ADDR_DW1 = 0x180C
    const val MT_WCID_1_ATTR = 0xA804

    const val MT_BKOFF_SLOT_CFG = 0x1104
    const val MT_BKOFF_SLOT_CFG_SLOTTIME_MASK = 0x000000FF

    const val MT_HT_FBK_CFG0 = 0x1354
    const val MT_HT_FBK_CFG1 = 0x1358
    const val MT_LG_FBK_CFG0 = 0x135C
    const val MT_LG_FBK_CFG1 = 0x1360
    const val HT_FBK_CFG0_DEFAULT = 0x65432100
    const val HT_FBK_CFG1_DEFAULT = 0xEDCBA980.toInt()
    const val LG_FBK_CFG0_DEFAULT = 0xEDCBA988.toInt()
    const val LG_FBK_CFG1_DEFAULT = 0x00002100

    const val MT_LEGACY_BASIC_RATE = 0x1408
    const val MT_AUTO_RSP_CFG = 0x1404
    const val MT_AUTO_RSP_PREAMB_SHORT = 1 shl 4

    const val RX_FILTER_DISCOVERY = Mt7601uPassiveScanner.RX_FILTER_PASSIVE_SCAN // 0x00017F93
    const val RX_FILTER_STA = RX_FILTER_DISCOVERY or Mt7601uPassiveScanner.MT_RX_FILTR_CFG_PROMISC // 0x00017F97

    val SCAN_CHANNELS = (1..13).toList()
    const val DISCOVERY_DWELL_MS = 260L
    const val AUTH_WAIT_MS = 380L
    const val ASSOC_WAIT_MS = 450L
    const val M1_WAIT_MS = 1800L
    const val M2_RETRY_GAP_MS = 500L
    const val M3_WAIT_MAX_MS = 2000L
    const val EP84_READ_TIMEOUT_MS = 45
    const val TX_BULK_TIMEOUT_MS = 500
    const val MAX_AUTH_TRIES = 3
    const val MAX_ASSOC_TRIES = 3
    const val MAX_M2_TRIES = 3
    const val MAX_STEP15B_BUDGET_MS = 12_000L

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

    private class Step15bFailFastException(
        val stage: String,
        val detail: String,
        val errorCode: String = stage,
        val restoreFailed: Boolean = false,
    ) : Exception("$stage: $detail")

    sealed interface Wpa2HandshakeOutcome {
        data class Completed(val result: Mt7601uWpa2HandshakeResult) : Wpa2HandshakeOutcome
        data class FirmwareNotRunning(val comReg0Value: Int?) : Wpa2HandshakeOutcome
        data class FailFastError(
            val stage: String,
            val detail: String,
            val restoreFailed: Boolean = false,
            val macSysCtrlFinal: Int? = null,
            val partialResult: Mt7601uWpa2HandshakeResult? = null,
            val message: String = REPLUG_AND_RELOAD_MESSAGE,
        ) : Wpa2HandshakeOutcome
    }

    suspend fun runWpa2Handshake(
        manager: UsbManager,
        device: UsbDevice,
        eepromBytes: ByteArray?,
        targetSsid: String = Mt7601uMgmtFrames.TARGET_SSID,
        passphrase: String,
        log: (LogLevel, String, String?) -> Unit,
        fullLog: (LogLevel, String, String?) -> Unit = log,
        onMacRestoreCriticalError: ((String) -> Unit)? = null,
    ): Wpa2HandshakeOutcome = withContext(Dispatchers.IO) {
        val trimmedTargetSsid = targetSsid.trim()
        val tStartNs = System.nanoTime()
        val deadlineMs = System.currentTimeMillis() + MAX_STEP15B_BUDGET_MS

        var connection: UsbDeviceConnection? = null
        var claimedInterface: UsbInterface? = null
        var chipPoweredOn = false
        var associated = false
        var bbpR0 = 0
        var macSysCtrlFinal = -1
        var macRestoreFailed = false
        var currentStage = "init"

        // Saved registers for mandatory finally restoration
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

        // Step 15b progress state (no secrets stored here!)
        var foundAp: Mt7601uWpa2Frames.Wpa2ApCandidate? = null
        val seenByKey = LinkedHashMap<String, Mt7601uSeenAp>()
        var rsnCheckPassed = false
        var rsnSummary: String? = null
        var authTries = 0
        var authStatusCode: Int? = null
        var assocTries = 0
        var assocStatusCode: Int? = null
        var assocAid: Int? = null
        var m1Received = false
        var m1Summary: String? = null
        var m2Tries = 0
        var m2Sent = false
        var m2Acked = false
        var m3Received = false
        var m3Summary: String? = null
        var m3MicStatus = "N/A"
        var deauthSent = false
        val txStatEntries = mutableListOf<Mt7601uTxStatEntry>()
        var unexpectedHex64: String? = null
        var unexpectedLabel: String? = null

        // Sensitive key material kept strictly in memory and zeroed in finally
        var pmkBytes: ByteArray? = null
        var snonceBytes: ByteArray? = null
        var ptkKeys: Wpa2Ptk? = null
        var m1Parsed: Mt7601uWpa2Frames.ParsedEapolKey? = null
        var m3Parsed: Mt7601uWpa2Frames.ParsedEapolKey? = null

        val emitBoth: (LogLevel, String, String?) -> Unit = { lvl, title, detail ->
            log(lvl, title, detail)
            if (fullLog !== log) fullLog(lvl, title, detail)
        }

        fun elapsedMs(): Long = ((System.nanoTime() - tStartNs) / 1_000_000L).coerceAtLeast(0L)

        fun checkBudget(stageLabel: String) {
            if (System.currentTimeMillis() >= deadlineMs) {
                throw Step15bFailFastException(
                    stageLabel,
                    "Step 15b exceeded ${MAX_STEP15B_BUDGET_MS}ms budget",
                    "TIME_BUDGET_EXCEEDED",
                )
            }
        }

        fun buildResult(headline: String, failed: Boolean, failureReason: String?): Mt7601uWpa2HandshakeResult {
            return Mt7601uWpa2HandshakeResult(
                targetSsid = trimmedTargetSsid,
                apFound = foundAp != null,
                apBssid = foundAp?.bssidString,
                apChannel = foundAp?.channel,
                apRssiDbm = foundAp?.rssiDbm,
                apCapInfo = foundAp?.capInfo,
                rsnCheckPassed = rsnCheckPassed,
                rsnSummary = rsnSummary,
                authTries = authTries,
                authStatusCode = authStatusCode,
                assocTries = assocTries,
                assocStatusCode = assocStatusCode,
                assocAid = assocAid,
                m1Received = m1Received,
                m1Summary = m1Summary,
                m2Tries = m2Tries,
                m2Sent = m2Sent,
                m2Acked = m2Acked,
                m3Received = m3Received,
                m3Summary = m3Summary,
                m3MicStatus = m3MicStatus,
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

        fun emitStep15bSummary(passed: Boolean, errorCode: String) {
            val apStr = foundAp?.let { "\"${it.ssid}\" (${it.bssidString} ch${it.channel} ${it.rssiDbm}dBm)" }
                ?: "\"$trimmedTargetSsid\": NOT FOUND (seen=${seenByKey.size})"
            val rsnStr = rsnSummary ?: if (rsnCheckPassed) "OK" else "N/A"
            val authStr = authStatusCode?.toString() ?: "N/A"
            val assocStr = assocStatusCode?.toString() ?: "N/A"
            val aidStr = assocAid?.toString() ?: "N/A"
            val macHex = if (macSysCtrlFinal == -1) "N/A" else Mt7601uProtocol.formatU32Hex(macSysCtrlFinal)
            val r0Str = if (bbpR0 == 0) "N/A" else "0x%02X".format(bbpR0)
            val (sTitle, sDetail) = StepLogFormatter.formatFiveLineStepSummary(
                step = 15,
                passed = passed,
                keyLine2 = "AP=$apStr | $rsnStr | Auth=$authStr Assoc=$assocStr(AID=$aidStr)",
                keyLine3 = "M1=${if (m1Received) "yes" else "no"} | M2=${if (m2Sent) "yes" else "no"}(ack=$m2Acked,tries=$m2Tries) | M3=${if (m3Received) "yes" else "no"} | M3 MIC $m3MicStatus",
                statusLine4 = "MAC_SYS_CTRL=$macHex | BBP_R0=$r0Str | Deauth=$deauthSent | Elapsed=${elapsedMs()}ms",
                errorCode = errorCode,
            )
            emitBoth(if (passed) LogLevel.SUCCESS else LogLevel.ERROR, sTitle, sDetail)
        }

        fun drainTxStatFifo(conn: UsbDeviceConnection, tag: String): List<Mt7601uTxStatEntry> {
            val added = mutableListOf<Mt7601uTxStatEntry>()
            for (i in 0 until 8) {
                val raw = readRegisterSafe(conn, Mt7601uActiveScanner.MT_TX_STAT_FIFO) ?: break
                val st = Mt7601uMgmtFrames.decodeTxStatFifo(raw)
                if (!st.valid) break
                val entry = st.toEntry()
                txStatEntries += entry
                added += entry
                fullLog(LogLevel.INFO, "TX_STAT($tag): ${entry.formattedShort()} [raw=${Mt7601uProtocol.formatU32Hex(raw)}]", null)
            }
            return added
        }

        try {
            if (passphrase.length !in 8..63) {
                val err = "WPA2 passphrase must be 8..63 ASCII chars (got len=${passphrase.length})"
                emitStep15bSummary(false, "INVALID_PASSPHRASE_LEN")
                return@withContext Wpa2HandshakeOutcome.FailFastError(
                    stage = "PASSPHRASE",
                    detail = err,
                    partialResult = buildResult("WPA2 Handshake FAIL (PASSPHRASE)", true, err),
                )
            }

            if (device.interfaceCount == 0) {
                val err = "148F:7601 reports 0 USB interfaces"
                emitStep15bSummary(false, "NO_USB_INTERFACE")
                return@withContext Wpa2HandshakeOutcome.FailFastError("USB_INTERFACE", err)
            }

            val intf0 = device.getInterface(0)
            val epRx = findPktRxInEndpoint(intf0)
            val epCmdIn = findCmdRespInEndpoint(intf0)
            val bulkOuts = Mt7601uActiveScanner.resolveBulkOutEndpoints(intf0)
            val epCmdOut = bulkOuts.getOrNull(0)
            val epTxMgmt = bulkOuts.getOrNull(Mt7601uActiveScanner.MT_EP_OUT_AC_VO_IDX)

            if (epRx == null || epCmdIn == null || bulkOuts.size < 5 || epCmdOut == null || epTxMgmt == null) {
                val err = "Missing USB endpoints on if0"
                emitStep15bSummary(false, "MISSING_ENDPOINTS")
                return@withContext Wpa2HandshakeOutcome.FailFastError("ENDPOINTS", err)
            }
            if (epCmdOut.address != Mt7601uActiveScanner.MT_EP_OUT_INBAND_CMD) {
                val err = "Unexpected out_eps[0]=0x%02X".format(epCmdOut.address)
                emitStep15bSummary(false, "EP_ORDER_MISMATCH")
                return@withContext Wpa2HandshakeOutcome.FailFastError("EP_ORDER", err)
            }

            if (trimmedTargetSsid.isEmpty()) {
                val err = "Target SSID is empty"
                emitStep15bSummary(false, "EMPTY_TARGET_SSID")
                return@withContext Wpa2HandshakeOutcome.FailFastError(
                    stage = "TARGET_SSID",
                    detail = err,
                    partialResult = buildResult("WPA2 Handshake FAIL (EMPTY_TARGET_SSID)", true, err),
                )
            }

            emitBoth(
                LogLevel.STEP,
                "Step 15b.1: WPA2-PSK Handshake (M1->M2->M3 MIC) -> \"$trimmedTargetSsid\" (passphrase len=${passphrase.length})",
                "TX=out_eps[4](0x%02X) | RX=0x%02X | Budget=${MAX_STEP15B_BUDGET_MS}ms | No key logging".format(epTxMgmt.address, epRx.address),
            )

            connection = manager.openDevice(device)
            if (connection == null) {
                emitStep15bSummary(false, "OPEN_DEVICE_NULL")
                return@withContext Wpa2HandshakeOutcome.FailFastError("OPEN_DEVICE", "openDevice() returned null")
            }
            if (!connection.claimInterface(intf0, true)) {
                emitStep15bSummary(false, "CLAIM_INTERFACE_FALSE")
                return@withContext Wpa2HandshakeOutcome.FailFastError("CLAIM_INTERFACE", "claimInterface(0, force=true) returned false")
            }
            claimedInterface = intf0

            // 1. Verify firmware running & BBP R0 ready
            val (comReg0, comReg0Raw) = readRegisterWithRaw(connection, "MT_MCU_COM_REG0", Mt7601uProtocol.MT_MCU_COM_REG0, fullLog)
            if (comReg0 != 1) {
                val regHex = Mt7601uProtocol.formatU32Hex(comReg0)
                emitBoth(LogLevel.WARN, "MT_MCU_COM_REG0 => $regHex (!= 1)", comReg0Raw)
                emitStep15bSummary(false, "COM_REG0=$regHex")
                return@withContext Wpa2HandshakeOutcome.FirmwareNotRunning(comReg0)
            }

            bbpR0 = readBbpSerialFailFast(connection, 0, "Step 15b pre-check BBP R0", fullLog).first
            if (!Mt7601uBbpInitializer.isBbpVersionReady(bbpR0)) {
                throw Step15bFailFastException("BBP_R0", "BBP R0=0x%02X not ready (run Steps 7-8 first)".format(bbpR0), "BBP_R0_NOT_READY")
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
            val txPowerCfg = txPowerOutcome.config ?: throw Step15bFailFastException(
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
                // ---------- PHASE A: DISCOVERY SCAN (ch 1, 6, 11) ----------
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
                val matchedCandidates = mutableListOf<Mt7601uWpa2Frames.Wpa2ApCandidate>()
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
                            val parsed = Mt7601uWpa2Frames.parseBeaconOrProbeBufferForWpa2Target(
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

                // Prefer matched AP with highest RSSI (and RSN IE present if multiple beacons from same BSSID)
                val targetAp = matchedCandidates
                    .sortedWith(compareByDescending<Mt7601uWpa2Frames.Wpa2ApCandidate> { it.rsnInfo != null }.thenByDescending { it.rssiDbm })
                    .firstOrNull()
                if (targetAp == null) {
                    val seenList = seenByKey.values.sortedByDescending { it.rssiDbm }
                    val inlineSeen = if (seenList.isEmpty()) "none" else seenList.joinToString("; ") { it.formattedQuotedLine() }
                    throw Step15bFailFastException(
                        "AP_NOT_FOUND",
                        "Target AP SSID \"$trimmedTargetSsid\" not found on ch ${SCAN_CHANNELS.joinToString(",")}; seen (${seenList.size}): $inlineSeen",
                        "AP_NOT_FOUND",
                    )
                }
                foundAp = targetAp

                val rsn = targetAp.rsnInfo
                if (rsn == null) {
                    rsnCheckPassed = false
                    rsnSummary = "RSN IE missing (open or WPA1 only)"
                    throw Step15bFailFastException("RSN_CHECK", "AP \"${targetAp.ssid}\" lacks Tag 48 RSN IE", "RSN_MISSING")
                }
                rsnSummary = rsn.summaryText
                if (!rsn.isValidWpa2PskCcmp) {
                    rsnCheckPassed = false
                    throw Step15bFailFastException(
                        "RSN_CHECK",
                        "AP RSN IE unsupported (${rsn.validationError ?: rsn.summaryText})",
                        "RSN_UNSUPPORTED",
                    )
                }
                rsnCheckPassed = true
                emitBoth(
                    LogLevel.SUCCESS,
                    "Step 15b.2: Found \"${targetAp.ssid}\" BSSID=${targetAp.bssidString} ch=${targetAp.channel} RSSI=${targetAp.rssiDbm}dBm | ${rsn.summaryText} OK",
                    "ssidRawLen=${targetAp.ssidRawBytes.size}B | cap=0x%04X | privacy=${targetAp.privacyEnabled}".format(targetAp.capInfo),
                )

                // Derive PMK ahead of Auth/Assoc using exact raw SSID bytes from beacon (never trimmed!)
                currentStage = "derive_pmk"
                pmkBytes = Mt7601uWpa2Crypto.pmk(passphrase, targetAp.ssidRawBytes)
                emitBoth(
                    LogLevel.INFO,
                    "Step 15b.2b: Derived PMK OK (32B, exact beacon ssidRawLen=${targetAp.ssidRawBytes.size}B)",
                    null,
                )

                val staRsnIe = Mt7601uWpa2Frames.buildStaRsnIe(
                    groupCipherType = rsn.groupCipherType ?: Mt7601uWpa2Frames.CIPHER_CCMP,
                )

                // ---------- PHASE B: STATION MODE JOIN SETUP (PLAINTEXT WCID 1) ----------
                currentStage = "sta_join_setup"
                checkBudget(currentStage)

                writeReg32FailFast(stepConn, "MT_MAC_SYS_CTRL (pause for STA setup)", Mt7601uPassiveScanner.MT_MAC_SYS_CTRL, 0x00000000, fullLog)
                waitWpdmaIdle(stepConn, "pre-sta-setup", 50, fullLog)
                drainEp85(stepConn, epCmdIn, fullLog)
                drainEp84(stepConn, epRx, rxBuffer, fullLog)

                val chipDw0 = Mt7601uMacInitializer.buildMacAddrDw0(txPowerCfg.chipMac)
                val chipDw1 = Mt7601uMacInitializer.buildMacAddrDw1(txPowerCfg.chipMac)
                writeReg32FailFast(stepConn, "MT_MAC_ADDR_DW0", Mt7601uMacInitializer.MT_MAC_ADDR_DW0, chipDw0, fullLog)
                writeReg32FailFast(stepConn, "MT_MAC_ADDR_DW1", Mt7601uMacInitializer.MT_MAC_ADDR_DW1, chipDw1, fullLog)

                val bssidDw0 = Mt7601uMgmtFrames.macBytesToBssidDw0(targetAp.bssidBytes)
                val bssidDw1 = Mt7601uMgmtFrames.macBytesToBssidDw1(targetAp.bssidBytes) and 0xFFFF
                writeReg32FailFast(stepConn, "MT_MAC_BSSID_DW0", MT_MAC_BSSID_DW0, bssidDw0, fullLog)
                writeReg32FailFast(stepConn, "MT_MAC_BSSID_DW1", MT_MAC_BSSID_DW1, bssidDw1, fullLog)

                // WCID 1 plaintext (CIPHER_NONE, PAIRWISE=0) so M1/M2/M3 pass unencrypted
                writeReg32FailFast(stepConn, "MT_WCID_ATTR(1) (plaintext)", MT_WCID_1_ATTR, 0x00000000, fullLog)
                writeReg32FailFast(stepConn, "MT_WCID_ADDR(1)[0]", MT_WCID_1_ADDR_DW0, bssidDw0, fullLog)
                writeReg32FailFast(stepConn, "MT_WCID_ADDR(1)[1]", MT_WCID_1_ADDR_DW1, bssidDw1, fullLog)
                val wcidDropCur = savedWcidDrop0 ?: 0
                writeReg32FailFast(stepConn, "MT_WCID_DROP(1) (clear bit 1)", MT_WCID_DROP_0, wcidDropCur and MT_WCID_DROP_MASK_1.inv(), fullLog)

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

                writeReg32FailFast(stepConn, "MT_MAC_SYS_CTRL (ENABLE_TX)", Mt7601uPassiveScanner.MT_MAC_SYS_CTRL, Mt7601uActiveScanner.MT_MAC_SYS_CTRL_ENABLE_TX, fullLog)
                waitWpdmaIdle(stepConn, "sta-enable-tx", 200, fullLog)
                writeReg32FailFast(stepConn, "MT_RX_FILTR_CFG (STA)", Mt7601uPassiveScanner.MT_RX_FILTR_CFG, RX_FILTER_STA, fullLog)
                writeReg32FailFast(stepConn, "MT_MAC_SYS_CTRL (ENABLE_TX|RX)", Mt7601uPassiveScanner.MT_MAC_SYS_CTRL, Mt7601uActiveScanner.MT_MAC_SYS_CTRL_ENABLE_TX_RX, fullLog)
                waitWpdmaIdle(stepConn, "sta-enable-txrx", 50, fullLog)

                // ---------- PHASE C: OPEN AUTHENTICATION (MAX 3 TRIES) ----------
                currentStage = "auth"
                val authMpdu = Mt7601uMgmtFrames.buildAuthRequestMpdu(targetAp.bssidBytes, txPowerCfg.chipMac)
                for (attempt in 1..MAX_AUTH_TRIES) {
                    currentCoroutineContext().ensureActive()
                    checkBudget("auth_try_$attempt")
                    authTries = attempt

                    val authPkt = Mt7601uMgmtFrames.buildTxPacketWithAck(
                        mpdu = authMpdu,
                        wcid = Mt7601uMgmtFrames.STA_WCID_IDX,
                        pktId = attempt,
                    )
                    val txRet = stepConn.bulkTransfer(epTxMgmt, authPkt, authPkt.size, TX_BULK_TIMEOUT_MS)
                    if (txRet != authPkt.size) {
                        throw Step15bFailFastException("TX_AUTH", "bulkTransfer OUT returned $txRet (expected ${authPkt.size})", "TX_AUTH_ERR")
                    }
                    emitBoth(LogLevel.TX, "Step 15b.3: Auth Req #$attempt/$MAX_AUTH_TRIES sent (${authMpdu.size}B)", null)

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
                    throw Step15bFailFastException("AUTH_TIMEOUT", "No Auth Response after $authTries/$MAX_AUTH_TRIES tries", "AUTH_TIMEOUT")
                }
                if (authStatusCode != 0) {
                    throw Step15bFailFastException("AUTH_REJECTED", "AP rejected Auth with status=$authStatusCode", "AUTH_REJECTED_$authStatusCode")
                }
                emitBoth(LogLevel.SUCCESS, "Step 15b.3: Auth PASS (status=0, tries=$authTries/$MAX_AUTH_TRIES)", null)

                // ---------- PHASE D: RSN ASSOCIATION REQUEST (PRIVACY=1, ESS=1, NO HT CAPS) ----------
                currentStage = "rsn_assoc"
                val assocMpdu = Mt7601uWpa2Frames.buildWpa2AssocRequestMpdu(
                    apBssid = targetAp.bssidBytes,
                    chipMac = txPowerCfg.chipMac,
                    apCapInfo = targetAp.capInfo,
                    listenInterval = Mt7601uMgmtFrames.DEFAULT_LISTEN_INTERVAL,
                    ssidRawBytes = targetAp.ssidRawBytes,
                    supportedRates = targetAp.supportedRates,
                    extendedRates = targetAp.extendedRates,
                    rsnIe = staRsnIe,
                )

                var assocRejectedByAp = false
                for (attempt in 1..MAX_ASSOC_TRIES) {
                    currentCoroutineContext().ensureActive()
                    checkBudget("assoc_try_$attempt")
                    assocTries = attempt

                    val assocPkt = Mt7601uMgmtFrames.buildTxPacketWithAck(
                        mpdu = assocMpdu,
                        wcid = Mt7601uMgmtFrames.STA_WCID_IDX,
                        pktId = 3 + attempt,
                    )
                    val txRet = stepConn.bulkTransfer(epTxMgmt, assocPkt, assocPkt.size, TX_BULK_TIMEOUT_MS)
                    if (txRet != assocPkt.size) {
                        throw Step15bFailFastException("TX_ASSOC", "bulkTransfer OUT returned $txRet (expected ${assocPkt.size})", "TX_ASSOC_ERR")
                    }
                    emitBoth(LogLevel.TX, "Step 15b.4: RSN Assoc Req #$attempt/$MAX_ASSOC_TRIES sent (${assocMpdu.size}B, Privacy=1, RSN=22B, NO HT Caps)", null)

                    val waitEnd = minOf(System.currentTimeMillis() + ASSOC_WAIT_MS, deadlineMs)
                    while (System.currentTimeMillis() < waitEnd) {
                        currentCoroutineContext().ensureActive()
                        val rem = (waitEnd - System.currentTimeMillis()).toInt().coerceIn(10, EP84_READ_TIMEOUT_MS)
                        val ret = stepConn.bulkTransfer(epRx, rxBuffer, rxBuffer.size, rem)
                        if (ret > 0) {
                            val parsed = Mt7601uWpa2Frames.parseAssocResponseAndOptionalM1Buffer(
                                buffer = rxBuffer,
                                length = ret,
                                chipMac = txPowerCfg.chipMac,
                                apBssid = targetAp.bssidBytes,
                            )
                            if (parsed.eapolM1 != null && m1Parsed == null) {
                                m1Parsed = parsed.eapolM1
                            } else {
                                parsed.eapolM1?.zeroSensitive()
                            }
                            if (parsed.unexpectedHex64 != null && unexpectedHex64 == null) {
                                unexpectedHex64 = parsed.unexpectedHex64
                                unexpectedLabel = parsed.unexpectedLabel
                            }
                            val resp = parsed.assocResponse
                            if (resp != null) {
                                assocStatusCode = resp.statusCode
                                assocAid = resp.aid
                                if (resp.statusCode != 0) {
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
                    throw Step15bFailFastException("ASSOC_TIMEOUT", "No Assoc Response after $assocTries/$MAX_ASSOC_TRIES tries", "ASSOC_TIMEOUT")
                }
                if (assocStatusCode != 0) {
                    throw Step15bFailFastException("ASSOC_REJECTED", "AP rejected RSN Assoc Req with status=$assocStatusCode", "ASSOC_REJECTED_$assocStatusCode")
                }
                associated = true
                emitBoth(LogLevel.SUCCESS, "Step 15b.4: RSN Assoc PASS (status=0, AID=$assocAid, tries=$assocTries/$MAX_ASSOC_TRIES)", null)

                // ---------- PHASE E: CONTINUOUS RX FOR EAPOL M1 ----------
                // RX stays continuously open right after Assoc success; DO NOT pause MAC or drain EP 0x84!
                currentStage = "eapol_m1"
                if (m1Parsed == null) {
                    val m1WaitEnd = minOf(System.currentTimeMillis() + M1_WAIT_MS, deadlineMs)
                    while (System.currentTimeMillis() < m1WaitEnd && m1Parsed == null) {
                        currentCoroutineContext().ensureActive()
                        val rem = (m1WaitEnd - System.currentTimeMillis()).toInt().coerceIn(10, EP84_READ_TIMEOUT_MS)
                        val ret = stepConn.bulkTransfer(epRx, rxBuffer, rxBuffer.size, rem)
                        if (ret > 0) {
                            val parsed = Mt7601uWpa2Frames.parseEapolBuffer(
                                buffer = rxBuffer,
                                length = ret,
                                chipMac = txPowerCfg.chipMac,
                                apBssid = targetAp.bssidBytes,
                                wantM1 = true,
                                wantM3 = false,
                            )
                            if (parsed.unexpectedHex64 != null && unexpectedHex64 == null) {
                                unexpectedHex64 = parsed.unexpectedHex64
                                unexpectedLabel = parsed.unexpectedLabel
                            }
                            if (parsed.mgmtDeauthReason != null) {
                                throw Step15bFailFastException(
                                    "DEAUTH_BEFORE_M1",
                                    "AP sent Deauth/Disassoc reason=${parsed.mgmtDeauthReason} while waiting for M1",
                                    "DEAUTH_${parsed.mgmtDeauthReason}",
                                )
                            }
                            if (parsed.eapolM1 != null) {
                                m1Parsed = parsed.eapolM1
                                break
                            }
                        } else if (ret < 0) {
                            delay(2L)
                        }
                    }
                }

                val m1 = m1Parsed ?: throw Step15bFailFastException(
                    "M1_TIMEOUT",
                    "EAPOL M1 did not arrive within ${M1_WAIT_MS}ms after RSN Assoc",
                    "M1_TIMEOUT",
                )
                m1Received = true
                m1Summary = m1.metadataSummary()
                emitBoth(
                    LogLevel.RX,
                    "Step 15b.5: EAPOL M1 received (${m1.metadataSummary()}, raw=${m1.rawEapolBytes.size}B) OK",
                    null,
                )

                // ---------- PHASE F: DERIVE PTK & SEND EAPOL M2 (out_eps[4]) ----------
                currentStage = "derive_ptk_and_tx_m2"
                checkBudget(currentStage)

                val pmk = pmkBytes ?: throw Step15bFailFastException("PMK_MISSING", "PMK missing before PTK", "PMK_MISSING")
                val snonce = ByteArray(Mt7601uWpa2Frames.EAPOL_KEY_NONCE_LEN).also {
                    SecureRandom().nextBytes(it)
                }
                snonceBytes = snonce
                val ptk = Mt7601uWpa2Crypto.ptk(
                    pmk = pmk,
                    aa = targetAp.bssidBytes,
                    spa = txPowerCfg.chipMac,
                    anonce = m1.keyNonce,
                    snonce = snonce,
                )
                ptkKeys = ptk
                emitBoth(
                    LogLevel.INFO,
                    "Step 15b.5b: Generated SNonce (32B) & derived PTK OK (KCK=16B, KEK=16B, TK=16B)",
                    null,
                )

                val m2Mpdu = Mt7601uWpa2Frames.buildEapolM2Mpdu(
                    apBssid = targetAp.bssidBytes,
                    chipMac = txPowerCfg.chipMac,
                    eapolVersion = m1.eapolVersion,
                    replayCounter = m1.replayCounter,
                    snonce = snonce,
                    rsnIe = staRsnIe,
                    kck = ptk.kck,
                )

                try {
                    // Send M2 on out_eps[4] (AC_VO), up to 3 tries, while listening continuously for M3 (max 2 s)
                    val m3OverallDeadline = minOf(System.currentTimeMillis() + M3_WAIT_MAX_MS + 600L, deadlineMs)
                    for (attempt in 1..MAX_M2_TRIES) {
                        currentCoroutineContext().ensureActive()
                        checkBudget("m2_try_$attempt")
                        m2Tries = attempt
                        val pktId = 6 + attempt // 7..9

                        val m2Pkt = Mt7601uMgmtFrames.buildTxPacketWithAck(
                            mpdu = m2Mpdu,
                            hdrLen = 24,
                            rateCtl = 0x0000,
                            ackCtl = Mt7601uActiveScanner.MT_TXWI_ACK_CTL_REQ or Mt7601uActiveScanner.MT_TXWI_ACK_CTL_NSEQ,
                            wcid = Mt7601uMgmtFrames.STA_WCID_IDX,
                            pktId = pktId,
                            wiv = true,
                            qsel = Mt7601uActiveScanner.MT_QSEL_EDCA,
                        )
                        try {
                            val txRet = stepConn.bulkTransfer(epTxMgmt, m2Pkt, m2Pkt.size, TX_BULK_TIMEOUT_MS)
                            if (txRet != m2Pkt.size) {
                                throw Step15bFailFastException("TX_M2", "bulkTransfer OUT returned $txRet (expected ${m2Pkt.size})", "TX_M2_ERR")
                            }
                            m2Sent = true
                            emitBoth(
                                LogLevel.TX,
                                "Step 15b.6: EAPOL M2 #$attempt/$MAX_M2_TRIES sent on out_eps[4] (0x%02X, mpdu=${m2Mpdu.size}B, pktId=$pktId)".format(epTxMgmt.address),
                                null,
                            )
                        } finally {
                            m2Pkt.fill(0)
                        }

                        // After last try, allow up to 2000ms for M3; earlier tries check ACK/M3 within M2_RETRY_GAP_MS
                        val perTryWaitEnd = if (attempt < MAX_M2_TRIES) {
                            minOf(System.currentTimeMillis() + M2_RETRY_GAP_MS, m3OverallDeadline, deadlineMs)
                        } else {
                            minOf(System.currentTimeMillis() + M3_WAIT_MAX_MS, deadlineMs)
                        }

                        var txAckChecked = false
                        val ackCheckAt = System.currentTimeMillis() + 80L
                        while (System.currentTimeMillis() < perTryWaitEnd && m3Parsed == null) {
                            currentCoroutineContext().ensureActive()
                            if (!txAckChecked && System.currentTimeMillis() >= ackCheckAt) {
                                txAckChecked = true
                                val stats = drainTxStatFifo(stepConn, "m2#$attempt")
                                if (stats.any { it.pktId == pktId && it.success }) {
                                    m2Acked = true
                                }
                            }
                            val rem = (perTryWaitEnd - System.currentTimeMillis()).toInt().coerceIn(10, EP84_READ_TIMEOUT_MS)
                            val ret = stepConn.bulkTransfer(epRx, rxBuffer, rxBuffer.size, rem)
                            if (ret > 0) {
                                val parsed = Mt7601uWpa2Frames.parseEapolBuffer(
                                    buffer = rxBuffer,
                                    length = ret,
                                    chipMac = txPowerCfg.chipMac,
                                    apBssid = targetAp.bssidBytes,
                                    wantM1 = false,
                                    wantM3 = true,
                                )
                                if (parsed.unexpectedHex64 != null && unexpectedHex64 == null) {
                                    unexpectedHex64 = parsed.unexpectedHex64
                                    unexpectedLabel = parsed.unexpectedLabel
                                }
                                if (parsed.mgmtDeauthReason != null) {
                                    throw Step15bFailFastException(
                                        "DEAUTH_BEFORE_M3",
                                        "AP sent Deauth/Disassoc reason=${parsed.mgmtDeauthReason} after M2 (wrong passphrase or MIC mismatch?)",
                                        "DEAUTH_${parsed.mgmtDeauthReason}",
                                    )
                                }
                                if (parsed.eapolM3 != null) {
                                    m3Parsed = parsed.eapolM3
                                    m2Acked = true
                                    break
                                }
                            } else if (ret < 0) {
                                delay(2L)
                            }
                        }

                        if (!txAckChecked) {
                            val stats = drainTxStatFifo(stepConn, "m2#$attempt")
                            if (stats.any { it.pktId == pktId && it.success }) {
                                m2Acked = true
                            }
                        }
                        if (m3Parsed != null) break

                        // If AP already ACKed M2 at 802.11 MAC layer, keep listening up to 2000ms total without spamming M2 retries!
                        if (m2Acked) {
                            val m3ExtraEnd = minOf(System.currentTimeMillis() + (M3_WAIT_MAX_MS - M2_RETRY_GAP_MS), deadlineMs)
                            while (System.currentTimeMillis() < m3ExtraEnd && m3Parsed == null) {
                                currentCoroutineContext().ensureActive()
                                val rem = (m3ExtraEnd - System.currentTimeMillis()).toInt().coerceIn(10, EP84_READ_TIMEOUT_MS)
                                val ret = stepConn.bulkTransfer(epRx, rxBuffer, rxBuffer.size, rem)
                                if (ret > 0) {
                                    val parsed = Mt7601uWpa2Frames.parseEapolBuffer(
                                        buffer = rxBuffer,
                                        length = ret,
                                        chipMac = txPowerCfg.chipMac,
                                        apBssid = targetAp.bssidBytes,
                                        wantM1 = false,
                                        wantM3 = true,
                                    )
                                    if (parsed.unexpectedHex64 != null && unexpectedHex64 == null) {
                                        unexpectedHex64 = parsed.unexpectedHex64
                                        unexpectedLabel = parsed.unexpectedLabel
                                    }
                                    if (parsed.mgmtDeauthReason != null) {
                                        throw Step15bFailFastException(
                                            "DEAUTH_BEFORE_M3",
                                            "AP sent Deauth/Disassoc reason=${parsed.mgmtDeauthReason} while awaiting M3",
                                            "DEAUTH_${parsed.mgmtDeauthReason}",
                                        )
                                    }
                                    if (parsed.eapolM3 != null) {
                                        m3Parsed = parsed.eapolM3
                                        break
                                    }
                                } else if (ret < 0) {
                                    delay(2L)
                                }
                            }
                            break
                        }
                    }
                } finally {
                    m2Mpdu.fill(0)
                }

                // ---------- PHASE G: RECEIVE & VERIFY M3 MIC (NO M4, NO KEY INSTALL) ----------
                val m3 = m3Parsed ?: throw Step15bFailFastException(
                    "M3_TIMEOUT",
                    "EAPOL M3 did not arrive within ${M3_WAIT_MAX_MS}ms (m2Sent=$m2Sent m2Acked=$m2Acked)",
                    "M3_TIMEOUT",
                )
                m3Received = true
                m3Summary = m3.metadataSummary()

                val micValid = Mt7601uWpa2Frames.verifyEapolM3Mic(ptk.kck, m3)
                m3MicStatus = if (micValid) "OK" else "FAIL"
                emitBoth(
                    if (micValid) LogLevel.SUCCESS else LogLevel.ERROR,
                    "Step 15b.7: EAPOL M3 received (${m3.metadataSummary()}, raw=${m3.rawEapolBytes.size}B) -> M3 MIC $m3MicStatus",
                    null,
                )
                if (!micValid) {
                    throw Step15bFailFastException(
                        "M3_MIC_FAIL",
                        "M3 MIC FAIL (computed MIC did not match received M3 MIC)",
                        "M3_MIC_FAIL",
                    )
                }

                // ---------- PHASE H: BEST-EFFORT DEAUTH (REASON 3) & STOP ----------
                currentStage = "deauth_cleanup"
                if (associated && System.currentTimeMillis() < deadlineMs - 80L) {
                    runCatching {
                        val deauthMpdu = Mt7601uMgmtFrames.buildDeauthMpdu(
                            apBssid = targetAp.bssidBytes,
                            chipMac = txPowerCfg.chipMac,
                            reasonCode = Mt7601uMgmtFrames.WLAN_REASON_DEAUTH_LEAVING,
                        )
                        val deauthPkt = Mt7601uMgmtFrames.buildTxPacketWithAck(
                            mpdu = deauthMpdu,
                            wcid = Mt7601uMgmtFrames.STA_WCID_IDX,
                            pktId = 10,
                        )
                        val dRet = stepConn.bulkTransfer(epTxMgmt, deauthPkt, deauthPkt.size, 250)
                        deauthSent = (dRet == deauthPkt.size)
                        delay(25L)
                        drainTxStatFifo(stepConn, "deauth")
                        emitBoth(
                            LogLevel.TX,
                            "Step 15b.8: Best-effort Deauth (reason=3) -> $dRet/${deauthPkt.size}B (no M4, no HW keys installed)",
                            null,
                        )
                    }.onFailure { err ->
                        fullLog(LogLevel.WARN, "Best-effort Deauth failed (non-fatal): ${err.message}", null)
                    }
                }
            } finally {
                // Zero ALL key material immediately
                pmkBytes?.fill(0)
                snonceBytes?.fill(0)
                ptkKeys?.let {
                    it.kck.fill(0)
                    it.kek.fill(0)
                    it.tk.fill(0)
                    it.raw48.fill(0)
                }
                m1Parsed?.zeroSensitive()
                m3Parsed?.zeroSensitive()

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
                        val msg = "CRITICAL: MT_MAC_SYS_CTRL restore failed after Step 15b! Read=${Mt7601uProtocol.formatU32Hex(readBack)}"
                        emitBoth(LogLevel.ERROR, msg, raw)
                        onMacRestoreCriticalError?.invoke(msg)
                    } else {
                        fullLog(LogLevel.INFO, "Step 15b finally verified: MT_MAC_SYS_CTRL == 0x00000000", raw)
                    }
                } catch (e: Exception) {
                    macRestoreFailed = true
                    val msg = "CRITICAL: Failed to verify MT_MAC_SYS_CTRL=0x00000000 in Step 15b finally: ${e.message}"
                    emitBoth(LogLevel.ERROR, msg, null)
                    onMacRestoreCriticalError?.invoke(msg)
                }

                runCatching {
                    drainEp84(stepConn, epRx, rxBuffer, fullLog)
                    drainEp85(stepConn, epCmdIn, fullLog)
                }
                if (cleanupErrors.isNotEmpty()) {
                    fullLog(LogLevel.WARN, "Step 15b cleanup notes: ${cleanupErrors.joinToString("; ")}", null)
                }
            }

            if (macRestoreFailed) {
                val err = "MT_MAC_SYS_CTRL restore verification failed"
                val partial = buildResult("WPA2 Handshake FAIL (MAC_SYS_CTRL_RESTORE)", true, err)
                emitStep15bSummary(false, "MAC_SYS_CTRL_RESTORE_FAILED")
                return@withContext Wpa2HandshakeOutcome.FailFastError(
                    stage = "MAC_SYS_CTRL_RESTORE",
                    detail = err,
                    restoreFailed = true,
                    macSysCtrlFinal = if (macSysCtrlFinal == -1) null else macSysCtrlFinal,
                    partialResult = partial,
                )
            }

            val ap = foundAp!!
            val headline = "M3 MIC OK: ${ap.ssid} (${ap.bssidString} ch${ap.channel}) | AID=$assocAid (${elapsedMs()}ms)"
            emitStep15bSummary(true, "NONE")
            Wpa2HandshakeOutcome.Completed(buildResult(headline, false, null))
        } catch (ce: CancellationException) {
            emitStep15bSummary(false, if (macRestoreFailed) "CANCELLED_AND_MAC_RESTORE_FAILED" else "CANCELLED")
            throw ce
        } catch (e: Step15bFailFastException) {
            val partial = buildResult("WPA2 Handshake FAIL (${e.stage})", true, "${e.stage}: ${e.detail}")
            emitBoth(LogLevel.ERROR, "Step 15b FAIL at ${e.stage}: ${e.detail}", unexpectedHex64?.let { "Hex64: $it" } ?: REPLUG_AND_RELOAD_MESSAGE)
            emitStep15bSummary(false, e.errorCode)
            Wpa2HandshakeOutcome.FailFastError(
                stage = e.stage,
                detail = e.detail,
                restoreFailed = macRestoreFailed || e.restoreFailed,
                macSysCtrlFinal = if (macSysCtrlFinal == -1) null else macSysCtrlFinal,
                partialResult = partial,
            )
        } catch (e: Exception) {
            val detail = e.message ?: e::class.java.simpleName
            val partial = buildResult("WPA2 Handshake FAIL ($currentStage)", true, "$currentStage: $detail")
            emitBoth(LogLevel.ERROR, "Step 15b exception at $currentStage: $detail", REPLUG_AND_RELOAD_MESSAGE)
            emitStep15bSummary(false, if (macRestoreFailed) "MAC_RESTORE_FAILED" else "EXCEPTION")
            Wpa2HandshakeOutcome.FailFastError(
                stage = currentStage,
                detail = detail,
                restoreFailed = macRestoreFailed,
                macSysCtrlFinal = if (macSysCtrlFinal == -1) null else macSysCtrlFinal,
                partialResult = partial,
            )
        } finally {
            pmkBytes?.fill(0)
            snonceBytes?.fill(0)
            ptkKeys?.let {
                it.kck.fill(0)
                it.kek.fill(0)
                it.tk.fill(0)
                it.raw48.fill(0)
            }
            m1Parsed?.zeroSensitive()
            m3Parsed?.zeroSensitive()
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
            failTag = "BBP_GAIN(ch$channel)",
            fullLog = fullLog,
        )

        writeRfCsrFailFast(connection, 0, 4, 0x0A, "ch$channel vco_cal", fullLog)
        writeRfCsrFailFast(connection, 0, 5, 0x20, "ch$channel vco_cal", fullLog)
        val b0r4 = readRfCsrFailFast(connection, 0, 4, "ch$channel vco_cal", fullLog)
        writeRfCsrFailFast(connection, 0, 4, (b0r4 and 0xFF) or 0x80, "ch$channel vco_cal", fullLog)
        delay(2L)

        val r4Old = readBbpSerialFailFast(connection, 4, "ch$channel bw20", fullLog).first
        val r4New = r4Old and 0x18.inv()
        if (r4New != r4Old) writeBbpSerialFailFast(connection, 4, r4New, "ch$channel bw20", fullLog)

        sendMcuCmdAndWait(
            connection = connection,
            epOut = epOut,
            epIn = epIn,
            cmd = Mt7601uPassiveScanner.CMD_CALIBRATION_OP,
            payload = Mt7601uCalibrator.buildCalibrationPayload(Mt7601uPassiveScanner.MCU_CAL_BW, 0x00010001),
            failTag = "CAL_BW_TX(ch$channel)",
            fullLog = fullLog,
        )
        sendMcuCmdAndWait(
            connection = connection,
            epOut = epOut,
            epIn = epIn,
            cmd = Mt7601uPassiveScanner.CMD_CALIBRATION_OP,
            payload = Mt7601uCalibrator.buildCalibrationPayload(Mt7601uPassiveScanner.MCU_CAL_BW, 0x00010000),
            failTag = "CAL_BW_RX(ch$channel)",
            fullLog = fullLog,
        )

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
        throw Step15bFailFastException("WPDMA_IDLE($stage)", "DMA busy after $maxPolls polls", "WPDMA_BUSY")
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
                throw Step15bFailFastException(failTag, "bulkTransfer OUT returned $outRet (seq=$seq)", "MCU_OUT_ERR")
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
                throw Step15bFailFastException(failTag, "Timed out waiting for CMD_DONE (seq=$firstSeq,$seq)", "MCU_TIMEOUT($failTag)")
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
            if (!done) throw Step15bFailFastException("EFUSE_READ(0x%02X)".format(addr), "KICK timed out", "EFUSE_TIMEOUT")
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
        throw Step15bFailFastException("BBP_CSR($label)", "BUSY bit stayed set", "BBP_CSR_TIMEOUT")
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
        throw Step15bFailFastException("RF_CSR($label)", "KICK bit stayed set", "RF_CSR_TIMEOUT")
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
        throw Step15bFailFastException("$registerName (0x%04X)".format(offset), "controlTransfer IN failed (last ret=$lastRet)", "USB_CTRL_IN_ERR")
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
        throw Step15bFailFastException("$label (0x%04X)".format(wIndex), "controlTransfer OUT failed (last ret=$lastRet)", "USB_CTRL_OUT_ERR")
    }
}
