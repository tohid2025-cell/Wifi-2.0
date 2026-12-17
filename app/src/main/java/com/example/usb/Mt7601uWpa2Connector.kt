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
 * Step 15c: Full WPA2-PSK 4-Way Handshake (M1->M2->M3->M4) + HW PTK/GTK Install +
 * Optional Group M1/M2 + Protected ARP Probe Verification.
 *
 * Strictly matches reference/linux-mt7601u/
 * (regs.h, main.c, mac.h, mac.c, tx.c, phy.c, init.c, dma.h, dma.c, usb.c).
 *
 * Q1 Decision:
 *   - Hardware inserts 8B CCMP IV/EIV (from MT_WCID_IV) and 8B MIC when WIV=0 and a key is installed.
 *   - Protected MPDUs sent in this step carry NO 8-byte IV slot.
 *
 * Cleanup rule (finally):
 *   - Stop TX and RX, wipe ONLY the keys installed in this step, restore ONLY modified registers,
 *     and verify MT_MAC_SYS_CTRL == 0x00000000.
 *   - Do NOT power the chip off (do NOT call chipOnOff(false)).
 *
 * Security rule: NEVER log passphrase, PMK, PTK, KCK, KEK, TK, GTK, Nonces, or Packet Numbers.
 */
object Mt7601uWpa2Connector {

    const val STA_WCID = 1
    const val GROUP_WCID_0 = 126 // mt7601u.h: GROUP_WCID(0) = N_WCIDS(128) - 2 - 0 = 126
    const val VIF_IDX_0 = 0

    const val MT_CIPHER_NONE = 0
    const val MT_CIPHER_TKIP = 3
    const val MT_CIPHER_AES_CCMP = 4

    const val MT_WCID_KEY_BASE = 0x8000
    const val MT_WCID_IV_BASE = 0xA000
    const val MT_WCID_ATTR_BASE = 0xA800
    const val MT_SKEY_BASE_0 = 0xAC00
    const val MT_SKEY_MODE_BASE_0 = 0xB000

    const val MT_WCID_ATTR_PAIRWISE = 1 shl 0
    const val MT_WCID_ATTR_PKEY_MODE_MASK = 0x000E // GENMASK(3, 1)
    const val MT_WCID_ATTR_PKEY_MODE_EXT = 1 shl 10
    const val MT_WCID_ATTR_CIPHER_CLEAR_MASK =
        MT_WCID_ATTR_PAIRWISE or MT_WCID_ATTR_PKEY_MODE_MASK or MT_WCID_ATTR_PKEY_MODE_EXT // 0x040F

    fun wcidKeyAddr(wcid: Int): Int = MT_WCID_KEY_BASE + wcid * 32
    fun wcidIvAddr(wcid: Int): Int = MT_WCID_IV_BASE + wcid * 8
    fun wcidAttrAddr(wcid: Int): Int = MT_WCID_ATTR_BASE + wcid * 4
    fun skeyAddr(vifIdx: Int, keyIdx: Int): Int = MT_SKEY_BASE_0 + (4 * vifIdx + keyIdx) * 32
    fun skeyModeAddr(vifIdx: Int): Int = MT_SKEY_MODE_BASE_0 + ((vifIdx / 2) shl 2)

    fun cipherModeName(cipher: Int): String = when (cipher) {
        0 -> "NONE"
        1 -> "WEP40"
        2 -> "WEP104"
        3 -> "TKIP"
        4 -> "AES_CCMP"
        5 -> "CKIP40"
        6 -> "CKIP104"
        7 -> "CKIP128"
        8 -> "WAPI"
        else -> "UNKNOWN"
    }

    fun decodeWcidAttrCipher(attr: Int): Pair<Int, Boolean> {
        val cipher = ((attr ushr 1) and 0x07) or (((attr ushr 10) and 0x01) shl 3)
        val pairwise = (attr and MT_WCID_ATTR_PAIRWISE) != 0
        return cipher to pairwise
    }

    fun decodeSkeyModeCipher(skeyModeVal: Int, vifIdx: Int, keyIdx: Int): Int {
        val shift = 4 * ((keyIdx and 0x03) + 4 * (vifIdx and 0x01))
        return (skeyModeVal ushr shift) and 0x0F
    }

    val SCAN_CHANNELS = (1..13).toList()
    const val DISCOVERY_DWELL_MS = 260L
    const val AUTH_WAIT_MS = 380L
    const val ASSOC_WAIT_MS = 450L
    const val M1_WAIT_MS = 1800L
    const val M2_RETRY_GAP_MS = 500L
    const val M3_WAIT_MAX_MS = 2000L
    const val M4_ACK_WAIT_MS = 250L
    const val GROUP_M1_WAIT_MS = 250L
    const val ARP_REPLY_WAIT_MS = 1000L
    const val EP84_READ_TIMEOUT_MS = 45
    const val TX_BULK_TIMEOUT_MS = 500
    const val MAX_AUTH_TRIES = 3
    const val MAX_ASSOC_TRIES = 3
    const val MAX_M2_TRIES = 3
    const val MAX_M4_TRIES = 2
    const val MAX_ARP_TRIES = 3
    const val MAX_STEP15C_BUDGET_MS = 24_000L
    const val MAX_STORED_RX_FLAG_LOGS = 40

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

    private class Step15cFailFastException(
        val stage: String,
        val detail: String,
        val errorCode: String = stage,
        val restoreFailed: Boolean = false,
    ) : Exception("$stage: $detail")

    sealed interface Wpa2CompleteOutcome {
        data class Completed(val result: Mt7601uWpa2CompleteResult) : Wpa2CompleteOutcome
        data class FirmwareNotRunning(val comReg0Value: Int?) : Wpa2CompleteOutcome
        data class FailFastError(
            val stage: String,
            val detail: String,
            val restoreFailed: Boolean = false,
            val macSysCtrlFinal: Int? = null,
            val partialResult: Mt7601uWpa2CompleteResult? = null,
            val message: String = REPLUG_AND_RELOAD_MESSAGE,
        ) : Wpa2CompleteOutcome
    }

    suspend fun runWpa2Complete(
        manager: UsbManager,
        device: UsbDevice,
        eepromBytes: ByteArray?,
        targetSsid: String = Mt7601uMgmtFrames.TARGET_SSID,
        passphrase: String,
        routerIp: String,
        clientIp: String,
        log: (LogLevel, String, String?) -> Unit,
        fullLog: (LogLevel, String, String?) -> Unit = log,
        onMacRestoreCriticalError: ((String) -> Unit)? = null,
    ): Wpa2CompleteOutcome = withContext(Dispatchers.IO) {
        val trimmedTargetSsid = targetSsid.trim()
        val trimmedRouterIp = routerIp.trim()
        val trimmedClientIp = clientIp.trim()
        val tStartNs = System.nanoTime()
        val deadlineMs = System.currentTimeMillis() + MAX_STEP15C_BUDGET_MS

        var connection: UsbDeviceConnection? = null
        var claimedInterface: UsbInterface? = null
        var associated = false
        var bbpR0 = 0
        var macSysCtrlFinal = -1
        var macRestoreFailed = false
        var currentStage = "init"

        // Saved registers that Step 15c modifies (only these are restored in finally)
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
        var savedWcid126Attr: Int? = null
        var savedSkeyMode0: Int? = null
        var agcSave: Int? = null

        // Progress tracking (NO keys, passphrases, or PNs!)
        var foundAp: Mt7601uWpa2Frames.Wpa2ApCandidate? = null
        val seenByKey = LinkedHashMap<String, Mt7601uSeenAp>()
        var authStatusCode: Int? = null
        var assocStatusCode: Int? = null
        var assocAid: Int? = null
        var m3MicOk = false
        var m4Sent = false
        var m4Acked = false
        var ptkInstalled = false
        var gtkInstalled = false
        var installedGtkKeyId: Int? = null
        val installedGtkKeyIds = linkedSetOf<Int>()
        var gtkCipherLabel: String? = null
        var wcidAttr1ReadBack: String? = null
        var skeyModeReadBack: String? = null
        var groupM1Received = false
        var groupM2Sent = false
        var arpSentCount = 0
        var arpReplied = false
        var arpReplyType: String? = null
        var firstArpTxDump: String? = null
        var arpPhaseTotalRxFrames = 0
        var arpPhaseDataFrames = 0
        var arpPhaseProtectedDataFrames = 0
        val arpDataHeaderHexList = mutableListOf<String>()
        val rxFlagLogs = mutableListOf<String>()
        var keysWiped = false
        var deauthSent = false
        val txStatEntries = mutableListOf<Mt7601uTxStatEntry>()

        // Sensitive key material strictly in memory and zeroed in finally
        var pmkBytes: ByteArray? = null
        var snonceBytes: ByteArray? = null
        var ptkKeys: Wpa2Ptk? = null
        var m1Parsed: Mt7601uWpa2Frames.ParsedEapolKey? = null
        var m3Parsed: Mt7601uWpa2Frames.ParsedEapolKey? = null
        var extractedGtk: Mt7601uWpa2CompleteFrames.ExtractedGtk? = null
        var groupM1Parsed: Mt7601uWpa2Frames.ParsedEapolKey? = null
        var rotatedGtk: Mt7601uWpa2CompleteFrames.ExtractedGtk? = null

        val emitBoth: (LogLevel, String, String?) -> Unit = { lvl, title, detail ->
            log(lvl, title, detail)
            if (fullLog !== log) fullLog(lvl, title, detail)
        }

        fun elapsedMs(): Long = ((System.nanoTime() - tStartNs) / 1_000_000L).coerceAtLeast(0L)

        fun checkBudget(stageLabel: String) {
            if (System.currentTimeMillis() >= deadlineMs) {
                throw Step15cFailFastException(
                    stageLabel,
                    "Step 15c exceeded ${MAX_STEP15C_BUDGET_MS}ms budget",
                    "TIME_BUDGET_EXCEEDED",
                )
            }
        }

        fun recordRxFlags(flagsList: List<Mt7601uWpa2CompleteFrames.RxFrameFlags>) {
            for (flags in flagsList) {
                val line = flags.formatLogLine()
                emitBoth(LogLevel.RX, line, null)
                if (rxFlagLogs.size < MAX_STORED_RX_FLAG_LOGS) {
                    rxFlagLogs += line
                }
            }
        }

        fun resolveArpOutcomeCategory(): String = when {
            arpReplied -> "decrypted reply OK"
            arpPhaseDataFrames == 0 -> "no RX data frames at all"
            arpPhaseProtectedDataFrames > 0 -> "protected frames received but not decrypted"
            else -> "unprotected RX data frames only (no decrypted reply)"
        }

        fun buildResult(headline: String, failed: Boolean, failureReason: String?): Mt7601uWpa2CompleteResult {
            return Mt7601uWpa2CompleteResult(
                targetSsid = trimmedTargetSsid,
                routerIp = trimmedRouterIp,
                clientIp = trimmedClientIp,
                apFound = foundAp != null,
                apBssid = foundAp?.bssidString,
                apChannel = foundAp?.channel,
                apRssiDbm = foundAp?.rssiDbm,
                authStatusCode = authStatusCode,
                assocStatusCode = assocStatusCode,
                assocAid = assocAid,
                m3MicOk = m3MicOk,
                m4Sent = m4Sent,
                m4Acked = m4Acked,
                ptkInstalled = ptkInstalled,
                gtkInstalled = gtkInstalled,
                gtkKeyId = installedGtkKeyId,
                gtkCipherLabel = gtkCipherLabel,
                wcidAttr1ReadBack = wcidAttr1ReadBack,
                skeyModeReadBack = skeyModeReadBack,
                groupM1Received = groupM1Received,
                groupM2Sent = groupM2Sent,
                arpSentCount = arpSentCount,
                arpReplied = arpReplied,
                arpReplyType = arpReplyType,
                arpOutcomeCategory = resolveArpOutcomeCategory(),
                firstArpTxDump = firstArpTxDump,
                arpPhaseTotalRxFrames = arpPhaseTotalRxFrames,
                arpPhaseDataFrames = arpPhaseDataFrames,
                arpPhaseProtectedDataFrames = arpPhaseProtectedDataFrames,
                arpDataHeaderHexList = arpDataHeaderHexList.toList(),
                rxFlagLogs = rxFlagLogs.toList(),
                keysWiped = keysWiped,
                deauthSent = deauthSent,
                txStatEntries = txStatEntries.toList(),
                macSysCtrlFinal = macSysCtrlFinal,
                elapsedMs = elapsedMs(),
                bbpVersionByte = bbpR0,
                summaryHeadline = headline,
                failed = failed,
                failureReason = failureReason,
                seenAps = seenByKey.values.sortedByDescending { it.rssiDbm },
            )
        }

        fun emitStep15cSummary(passed: Boolean, errorCode: String) {
            val apStr = foundAp?.let { "\"${it.ssid}\" (${it.bssidString} ch${it.channel})" }
                ?: "\"$trimmedTargetSsid\": NOT FOUND"
            val m4Str = "M4=${if (m4Sent) "yes" else "no"}(ack=$m4Acked)"
            val keyStr = "PTK=${if (ptkInstalled) "yes" else "no"} GTK=${if (gtkInstalled) "yes" else "no"}(id=${installedGtkKeyId ?: "?"})"
            val arpOutcome = resolveArpOutcomeCategory()
            val arpStr = "Outcome=$arpOutcome | sent=$arpSentCount | rx=$arpPhaseTotalRxFrames,data=$arpPhaseDataFrames,prot=$arpPhaseProtectedDataFrames"
            val macHex = if (macSysCtrlFinal == -1) "N/A" else Mt7601uProtocol.formatU32Hex(macSysCtrlFinal)
            val (sTitle, sDetail) = StepLogFormatter.formatFiveLineStepSummary(
                step = 16, // internal log marker; Copy Summary handles Step 15c explicitly
                passed = passed,
                keyLine2 = "AP=$apStr | $m4Str | $keyStr",
                keyLine3 = "$arpStr | SPA=$trimmedClientIp -> TPA=$trimmedRouterIp | KeysWiped=$keysWiped",
                statusLine4 = "MAC_SYS_CTRL=$macHex | Deauth=$deauthSent | RxHandled=${rxFlagLogs.size} | Elapsed=${elapsedMs()}ms",
                errorCode = errorCode,
            )
            // Keep clean label without confusion: replace "STEP 16 SUMMARY" with "STEP 15c SUMMARY"
            val fixedTitle = sTitle.replace("STEP 16 SUMMARY", "STEP 15c SUMMARY")
            emitBoth(if (passed) LogLevel.SUCCESS else LogLevel.ERROR, fixedTitle, sDetail)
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
            val targetIpBytes = Mt7601uWpa2CompleteFrames.parseIpv4Address(trimmedRouterIp)
            if (targetIpBytes == null) {
                val err = "Invalid router IPv4 address: \"$trimmedRouterIp\""
                emitStep15cSummary(false, "INVALID_ROUTER_IP")
                return@withContext Wpa2CompleteOutcome.FailFastError(
                    stage = "ROUTER_IP",
                    detail = err,
                    partialResult = buildResult("Step 15c FAIL (INVALID_ROUTER_IP)", true, err),
                )
            }

            val clientIpBytes = Mt7601uWpa2CompleteFrames.parseIpv4Address(trimmedClientIp)
            if (clientIpBytes == null || Mt7601uWpa2CompleteFrames.isAllZeroIpv4(clientIpBytes)) {
                val err = "Invalid or 0.0.0.0 unused client IPv4 address: \"$trimmedClientIp\""
                emitStep15cSummary(false, "INVALID_CLIENT_IP")
                return@withContext Wpa2CompleteOutcome.FailFastError(
                    stage = "CLIENT_IP",
                    detail = err,
                    partialResult = buildResult("Step 15c FAIL (INVALID_CLIENT_IP)", true, err),
                )
            }

            if (passphrase.length !in 8..63) {
                val err = "WPA2 passphrase must be 8..63 ASCII chars (got len=${passphrase.length})"
                emitStep15cSummary(false, "INVALID_PASSPHRASE_LEN")
                return@withContext Wpa2CompleteOutcome.FailFastError(
                    stage = "PASSPHRASE",
                    detail = err,
                    partialResult = buildResult("Step 15c FAIL (PASSPHRASE)", true, err),
                )
            }

            if (trimmedTargetSsid.isEmpty()) {
                val err = "Target SSID is empty"
                emitStep15cSummary(false, "EMPTY_TARGET_SSID")
                return@withContext Wpa2CompleteOutcome.FailFastError(
                    stage = "TARGET_SSID",
                    detail = err,
                    partialResult = buildResult("Step 15c FAIL (EMPTY_TARGET_SSID)", true, err),
                )
            }

            if (device.interfaceCount == 0) {
                val err = "148F:7601 reports 0 USB interfaces"
                emitStep15cSummary(false, "NO_USB_INTERFACE")
                return@withContext Wpa2CompleteOutcome.FailFastError("USB_INTERFACE", err)
            }

            val intf0 = device.getInterface(0)
            val epRx = findPktRxInEndpoint(intf0)
            val epCmdIn = findCmdRespInEndpoint(intf0)
            val bulkOuts = Mt7601uActiveScanner.resolveBulkOutEndpoints(intf0)
            val epCmdOut = bulkOuts.getOrNull(0)
            val epTxMgmt = bulkOuts.getOrNull(Mt7601uActiveScanner.MT_EP_OUT_AC_VO_IDX)

            if (epRx == null || epCmdIn == null || bulkOuts.size < 5 || epCmdOut == null || epTxMgmt == null) {
                val err = "Missing USB endpoints on if0"
                emitStep15cSummary(false, "MISSING_ENDPOINTS")
                return@withContext Wpa2CompleteOutcome.FailFastError("ENDPOINTS", err)
            }
            if (epCmdOut.address != Mt7601uActiveScanner.MT_EP_OUT_INBAND_CMD) {
                val err = "Unexpected out_eps[0]=0x%02X".format(epCmdOut.address)
                emitStep15cSummary(false, "EP_ORDER_MISMATCH")
                return@withContext Wpa2CompleteOutcome.FailFastError("EP_ORDER", err)
            }

            emitBoth(
                LogLevel.STEP,
                "Step 15c.1: WPA2 Full Connect (M4 + PTK/GTK + ARP $trimmedClientIp -> $trimmedRouterIp) -> \"$trimmedTargetSsid\"",
                "WIV=0 (HW inserts CCMP IV+MIC) | Max $MAX_ARP_TRIES ARP requests (SPA=$trimmedClientIp, 1000ms wait) | No keys/PN logged",
            )

            connection = manager.openDevice(device)
            if (connection == null) {
                emitStep15cSummary(false, "OPEN_DEVICE_NULL")
                return@withContext Wpa2CompleteOutcome.FailFastError("OPEN_DEVICE", "openDevice() returned null")
            }
            if (!connection.claimInterface(intf0, true)) {
                emitStep15cSummary(false, "CLAIM_INTERFACE_FALSE")
                return@withContext Wpa2CompleteOutcome.FailFastError("CLAIM_INTERFACE", "claimInterface(0, force=true) returned false")
            }
            claimedInterface = intf0

            val (comReg0, comReg0Raw) = readRegisterWithRaw(connection, "MT_MCU_COM_REG0", Mt7601uProtocol.MT_MCU_COM_REG0, fullLog)
            if (comReg0 != 1) {
                val regHex = Mt7601uProtocol.formatU32Hex(comReg0)
                emitBoth(LogLevel.WARN, "MT_MCU_COM_REG0 => $regHex (!= 1)", comReg0Raw)
                emitStep15cSummary(false, "COM_REG0=$regHex")
                return@withContext Wpa2CompleteOutcome.FirmwareNotRunning(comReg0)
            }

            bbpR0 = readBbpSerialFailFast(connection, 0, "Step 15c pre-check BBP R0", fullLog).first
            if (!Mt7601uBbpInitializer.isBbpVersionReady(bbpR0)) {
                throw Step15cFailFastException("BBP_R0", "BBP R0=0x%02X not ready (run Steps 7-8 first)".format(bbpR0), "BBP_R0_NOT_READY")
            }

            val urbReadLen = if (Build.VERSION.SDK_INT >= 28) Mt7601uPassiveScanner.MT_RX_URB_SIZE else 16384
            val rxBuffer = ByteArray(urbReadLen)
            drainEp85(connection, epCmdIn, fullLog)
            drainEp84(connection, epRx, rxBuffer, fullLog)

            currentStage = "eeprom_tx_power_check"
            val resolvedEeprom = if (eepromBytes != null && eepromBytes.size >= Mt7601uEepromReader.MT7601U_EEPROM_SIZE) {
                eepromBytes
            } else {
                readFull256EepromFromEfuse(connection, fullLog)
            }
            val eeCalParams = Mt7601uCalibrator.parseCalibrationEeprom(resolvedEeprom)

            val origAlcCfg0 = readRegisterWithRaw(connection, "MT_TX_ALC_CFG_0 (save)", Mt7601uActiveScanner.MT_TX_ALC_CFG_0, fullLog).first
            val txPowerOutcome = Mt7601uActiveScanner.validateAndComputeTxPower(resolvedEeprom, origAlcCfg0)
            val txPowerCfg = txPowerOutcome.config ?: throw Step15cFailFastException(
                "EEPROM_TX_POWER",
                txPowerOutcome.errorReason ?: "Invalid EEPROM TX power",
                "EEPROM_TX_POWER_INVALID",
            )

            // Save only registers modified by Step 15c
            savedTxAlcCfg0 = origAlcCfg0
            savedTxPwrCfg0to4 = IntArray(5) { idx ->
                readRegisterWithRaw(connection, "MT_TX_PWR_CFG_$idx (save)", Mt7601uActiveScanner.MT_TX_PWR_CFG_0 + idx * 4, fullLog).first
            }
            savedTxPwrCfg7 = readRegisterWithRaw(connection, "MT_TX_PWR_CFG_7 (save)", Mt7601uActiveScanner.MT_TX_PWR_CFG_7, fullLog).first
            savedTxPwrCfg9 = readRegisterWithRaw(connection, "MT_TX_PWR_CFG_9 (save)", Mt7601uActiveScanner.MT_TX_PWR_CFG_9, fullLog).first
            savedRxFilter = readRegisterWithRaw(connection, "MT_RX_FILTR_CFG (save)", Mt7601uPassiveScanner.MT_RX_FILTR_CFG, fullLog).first
            savedAutoRspCfg = readRegisterWithRaw(connection, "MT_AUTO_RSP_CFG (save)", Mt7601uWpa2Authenticator.MT_AUTO_RSP_CFG, fullLog).first
            savedBssidDw0 = readRegisterWithRaw(connection, "MT_MAC_BSSID_DW0 (save)", Mt7601uWpa2Authenticator.MT_MAC_BSSID_DW0, fullLog).first
            savedBssidDw1 = readRegisterWithRaw(connection, "MT_MAC_BSSID_DW1 (save)", Mt7601uWpa2Authenticator.MT_MAC_BSSID_DW1, fullLog).first
            savedBkoffSlotCfg = readRegisterWithRaw(connection, "MT_BKOFF_SLOT_CFG (save)", Mt7601uWpa2Authenticator.MT_BKOFF_SLOT_CFG, fullLog).first
            savedLegacyBasicRate = readRegisterWithRaw(connection, "MT_LEGACY_BASIC_RATE (save)", Mt7601uWpa2Authenticator.MT_LEGACY_BASIC_RATE, fullLog).first
            savedHtFbkCfg0 = readRegisterWithRaw(connection, "MT_HT_FBK_CFG0 (save)", Mt7601uWpa2Authenticator.MT_HT_FBK_CFG0, fullLog).first
            savedHtFbkCfg1 = readRegisterWithRaw(connection, "MT_HT_FBK_CFG1 (save)", Mt7601uWpa2Authenticator.MT_HT_FBK_CFG1, fullLog).first
            savedLgFbkCfg0 = readRegisterWithRaw(connection, "MT_LG_FBK_CFG0 (save)", Mt7601uWpa2Authenticator.MT_LG_FBK_CFG0, fullLog).first
            savedLgFbkCfg1 = readRegisterWithRaw(connection, "MT_LG_FBK_CFG1 (save)", Mt7601uWpa2Authenticator.MT_LG_FBK_CFG1, fullLog).first
            savedWcidDrop0 = readRegisterWithRaw(connection, "MT_WCID_DROP(1) (save)", Mt7601uWpa2Authenticator.MT_WCID_DROP_0, fullLog).first
            savedWcid1AddrDw0 = readRegisterWithRaw(connection, "MT_WCID_ADDR(1)[0] (save)", Mt7601uWpa2Authenticator.MT_WCID_1_ADDR_DW0, fullLog).first
            savedWcid1AddrDw1 = readRegisterWithRaw(connection, "MT_WCID_ADDR(1)[1] (save)", Mt7601uWpa2Authenticator.MT_WCID_1_ADDR_DW1, fullLog).first
            savedWcid1Attr = readRegisterWithRaw(connection, "MT_WCID_ATTR(1) (save)", wcidAttrAddr(STA_WCID), fullLog).first
            savedWcid126Attr = readRegisterWithRaw(connection, "MT_WCID_ATTR(126) (save)", wcidAttrAddr(GROUP_WCID_0), fullLog).first
            savedSkeyMode0 = readRegisterWithRaw(connection, "MT_SKEY_MODE(0) (save)", skeyModeAddr(VIF_IDX_0), fullLog).first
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

                writeReg32FailFast(stepConn, "MT_RX_FILTR_CFG (discovery)", Mt7601uPassiveScanner.MT_RX_FILTR_CFG, Mt7601uWpa2Authenticator.RX_FILTER_DISCOVERY, fullLog)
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

                val targetAp = matchedCandidates
                    .sortedWith(compareByDescending<Mt7601uWpa2Frames.Wpa2ApCandidate> { it.rsnInfo != null }.thenByDescending { it.rssiDbm })
                    .firstOrNull()
                if (targetAp == null) {
                    val seenList = seenByKey.values.sortedByDescending { it.rssiDbm }
                    val inlineSeen = if (seenList.isEmpty()) "none" else seenList.joinToString("; ") { it.formattedQuotedLine() }
                    throw Step15cFailFastException(
                        "AP_NOT_FOUND",
                        "Target AP SSID \"$trimmedTargetSsid\" not found on ch ${SCAN_CHANNELS.joinToString(",")}; seen (${seenList.size}): $inlineSeen",
                        "AP_NOT_FOUND",
                    )
                }
                foundAp = targetAp

                val rsn = targetAp.rsnInfo ?: throw Step15cFailFastException(
                    "RSN_CHECK",
                    "AP \"${targetAp.ssid}\" lacks Tag 48 RSN IE",
                    "RSN_MISSING",
                )
                if (!rsn.isValidWpa2PskCcmp) {
                    throw Step15cFailFastException(
                        "RSN_CHECK",
                        "AP RSN IE unsupported (${rsn.validationError ?: rsn.summaryText})",
                        "RSN_UNSUPPORTED",
                    )
                }

                emitBoth(
                    LogLevel.SUCCESS,
                    "Step 15c.2: Found \"${targetAp.ssid}\" BSSID=${targetAp.bssidString} ch=${targetAp.channel} RSSI=${targetAp.rssiDbm}dBm | ${rsn.summaryText}",
                    null,
                )

                currentStage = "derive_pmk"
                pmkBytes = Mt7601uWpa2Crypto.pmk(passphrase, targetAp.ssidRawBytes)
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
                writeReg32FailFast(stepConn, "MT_MAC_BSSID_DW0", Mt7601uWpa2Authenticator.MT_MAC_BSSID_DW0, bssidDw0, fullLog)
                writeReg32FailFast(stepConn, "MT_MAC_BSSID_DW1", Mt7601uWpa2Authenticator.MT_MAC_BSSID_DW1, bssidDw1, fullLog)

                // WCID 1 plaintext during Auth/Assoc/M1-M4
                writeReg32FailFast(stepConn, "MT_WCID_ATTR(1) (plaintext)", wcidAttrAddr(STA_WCID), 0x00000000, fullLog)
                writeReg32FailFast(stepConn, "MT_WCID_ADDR(1)[0]", Mt7601uWpa2Authenticator.MT_WCID_1_ADDR_DW0, bssidDw0, fullLog)
                writeReg32FailFast(stepConn, "MT_WCID_ADDR(1)[1]", Mt7601uWpa2Authenticator.MT_WCID_1_ADDR_DW1, bssidDw1, fullLog)
                val wcidDropCur = savedWcidDrop0 ?: 0
                writeReg32FailFast(stepConn, "MT_WCID_DROP(1) (clear bit 1)", Mt7601uWpa2Authenticator.MT_WCID_DROP_0, wcidDropCur and Mt7601uWpa2Authenticator.MT_WCID_DROP_MASK_1.inv(), fullLog)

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

                writeReg32FailFast(stepConn, "MT_LEGACY_BASIC_RATE", Mt7601uWpa2Authenticator.MT_LEGACY_BASIC_RATE, targetAp.basicRatesMask, fullLog)
                writeReg32FailFast(stepConn, "MT_HT_FBK_CFG0", Mt7601uWpa2Authenticator.MT_HT_FBK_CFG0, Mt7601uWpa2Authenticator.HT_FBK_CFG0_DEFAULT, fullLog)
                writeReg32FailFast(stepConn, "MT_HT_FBK_CFG1", Mt7601uWpa2Authenticator.MT_HT_FBK_CFG1, Mt7601uWpa2Authenticator.HT_FBK_CFG1_DEFAULT, fullLog)
                writeReg32FailFast(stepConn, "MT_LG_FBK_CFG0", Mt7601uWpa2Authenticator.MT_LG_FBK_CFG0, Mt7601uWpa2Authenticator.LG_FBK_CFG0_DEFAULT, fullLog)
                writeReg32FailFast(stepConn, "MT_LG_FBK_CFG1", Mt7601uWpa2Authenticator.MT_LG_FBK_CFG1, Mt7601uWpa2Authenticator.LG_FBK_CFG1_DEFAULT, fullLog)

                val slotTime = if (targetAp.shortSlot) 9 else 20
                val newBkoff = ((savedBkoffSlotCfg ?: 0x00000209) and Mt7601uWpa2Authenticator.MT_BKOFF_SLOT_CFG_SLOTTIME_MASK.inv()) or slotTime
                writeReg32FailFast(stepConn, "MT_BKOFF_SLOT_CFG (slot=$slotTime)", Mt7601uWpa2Authenticator.MT_BKOFF_SLOT_CFG, newBkoff, fullLog)

                val baseAutoRsp = savedAutoRspCfg ?: Mt7601uActiveScanner.MT_AUTO_RSP_CFG_DEFAULT
                val newAutoRsp = if (targetAp.shortPreamble) {
                    baseAutoRsp or Mt7601uWpa2Authenticator.MT_AUTO_RSP_PREAMB_SHORT
                } else {
                    baseAutoRsp and Mt7601uWpa2Authenticator.MT_AUTO_RSP_PREAMB_SHORT.inv()
                }
                writeReg32FailFast(stepConn, "MT_AUTO_RSP_CFG", Mt7601uWpa2Authenticator.MT_AUTO_RSP_CFG, newAutoRsp, fullLog)

                writeReg32FailFast(stepConn, "MT_MAC_SYS_CTRL (ENABLE_TX)", Mt7601uPassiveScanner.MT_MAC_SYS_CTRL, Mt7601uActiveScanner.MT_MAC_SYS_CTRL_ENABLE_TX, fullLog)
                waitWpdmaIdle(stepConn, "sta-enable-tx", 200, fullLog)
                writeReg32FailFast(stepConn, "MT_RX_FILTR_CFG (STA)", Mt7601uPassiveScanner.MT_RX_FILTR_CFG, Mt7601uWpa2Authenticator.RX_FILTER_STA, fullLog)
                writeReg32FailFast(stepConn, "MT_MAC_SYS_CTRL (ENABLE_TX|RX)", Mt7601uPassiveScanner.MT_MAC_SYS_CTRL, Mt7601uActiveScanner.MT_MAC_SYS_CTRL_ENABLE_TX_RX, fullLog)
                waitWpdmaIdle(stepConn, "sta-enable-txrx", 50, fullLog)

                // ---------- PHASE C: OPEN AUTHENTICATION ----------
                currentStage = "auth"
                val authMpdu = Mt7601uMgmtFrames.buildAuthRequestMpdu(targetAp.bssidBytes, txPowerCfg.chipMac)
                for (attempt in 1..MAX_AUTH_TRIES) {
                    currentCoroutineContext().ensureActive()
                    checkBudget("auth_try_$attempt")
                    val authPkt = Mt7601uMgmtFrames.buildTxPacketWithAck(
                        mpdu = authMpdu,
                        wcid = STA_WCID,
                        pktId = attempt,
                    )
                    val txRet = stepConn.bulkTransfer(epTxMgmt, authPkt, authPkt.size, TX_BULK_TIMEOUT_MS)
                    if (txRet != authPkt.size) {
                        throw Step15cFailFastException("TX_AUTH", "bulkTransfer OUT returned $txRet", "TX_AUTH_ERR")
                    }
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
                            if (parsed.authResponse != null) {
                                authStatusCode = parsed.authResponse.statusCode
                                break
                            }
                        } else if (ret < 0) {
                            delay(2L)
                        }
                    }
                    drainTxStatFifo(stepConn, "auth#$attempt")
                    if (authStatusCode != null) break
                }
                if (authStatusCode != 0) {
                    throw Step15cFailFastException(
                        if (authStatusCode == null) "AUTH_TIMEOUT" else "AUTH_REJECTED",
                        if (authStatusCode == null) "No Auth Response" else "Auth rejected status=$authStatusCode",
                        if (authStatusCode == null) "AUTH_TIMEOUT" else "AUTH_REJECTED_$authStatusCode",
                    )
                }
                emitBoth(LogLevel.SUCCESS, "Step 15c.3: Auth PASS (status=0)", null)

                // ---------- PHASE D: RSN ASSOCIATION ----------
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
                for (attempt in 1..MAX_ASSOC_TRIES) {
                    currentCoroutineContext().ensureActive()
                    checkBudget("assoc_try_$attempt")
                    val assocPkt = Mt7601uMgmtFrames.buildTxPacketWithAck(
                        mpdu = assocMpdu,
                        wcid = STA_WCID,
                        pktId = 3 + attempt,
                    )
                    val txRet = stepConn.bulkTransfer(epTxMgmt, assocPkt, assocPkt.size, TX_BULK_TIMEOUT_MS)
                    if (txRet != assocPkt.size) {
                        throw Step15cFailFastException("TX_ASSOC", "bulkTransfer OUT returned $txRet", "TX_ASSOC_ERR")
                    }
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
                            val resp = parsed.assocResponse
                            if (resp != null) {
                                assocStatusCode = resp.statusCode
                                assocAid = resp.aid
                                break
                            }
                        } else if (ret < 0) {
                            delay(2L)
                        }
                    }
                    drainTxStatFifo(stepConn, "assoc#$attempt")
                    if (assocStatusCode != null) break
                }
                if (assocStatusCode != 0) {
                    throw Step15cFailFastException(
                        if (assocStatusCode == null) "ASSOC_TIMEOUT" else "ASSOC_REJECTED",
                        if (assocStatusCode == null) "No Assoc Response" else "Assoc rejected status=$assocStatusCode",
                        if (assocStatusCode == null) "ASSOC_TIMEOUT" else "ASSOC_REJECTED_$assocStatusCode",
                    )
                }
                associated = true
                emitBoth(LogLevel.SUCCESS, "Step 15c.4: RSN Assoc PASS (status=0, AID=$assocAid)", null)

                // ---------- PHASE E: EAPOL M1 ----------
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
                            if (parsed.mgmtDeauthReason != null) {
                                throw Step15cFailFastException("DEAUTH_BEFORE_M1", "Deauth reason=${parsed.mgmtDeauthReason}", "DEAUTH_${parsed.mgmtDeauthReason}")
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
                val m1 = m1Parsed ?: throw Step15cFailFastException("M1_TIMEOUT", "EAPOL M1 timed out", "M1_TIMEOUT")
                emitBoth(LogLevel.RX, "Step 15c.5: EAPOL M1 received (${m1.metadataSummary()})", null)

                // ---------- PHASE F: DERIVE PTK & SEND M2 ----------
                currentStage = "tx_m2_rx_m3"
                checkBudget(currentStage)
                val pmk = pmkBytes ?: throw Step15cFailFastException("PMK_MISSING", "PMK missing", "PMK_MISSING")
                val snonce = ByteArray(Mt7601uWpa2Frames.EAPOL_KEY_NONCE_LEN).also { SecureRandom().nextBytes(it) }
                snonceBytes = snonce
                val ptk = Mt7601uWpa2Crypto.ptk(
                    pmk = pmk,
                    aa = targetAp.bssidBytes,
                    spa = txPowerCfg.chipMac,
                    anonce = m1.keyNonce,
                    snonce = snonce,
                )
                ptkKeys = ptk

                val m2Mpdu = Mt7601uWpa2Frames.buildEapolM2Mpdu(
                    apBssid = targetAp.bssidBytes,
                    chipMac = txPowerCfg.chipMac,
                    eapolVersion = m1.eapolVersion,
                    replayCounter = m1.replayCounter,
                    snonce = snonce,
                    rsnIe = staRsnIe,
                    kck = ptk.kck,
                )
                var m2Acked = false
                try {
                    val m3OverallDeadline = minOf(System.currentTimeMillis() + M3_WAIT_MAX_MS + 600L, deadlineMs)
                    for (attempt in 1..MAX_M2_TRIES) {
                        currentCoroutineContext().ensureActive()
                        checkBudget("m2_try_$attempt")
                        val pktId = 6 + attempt
                        val m2Pkt = Mt7601uMgmtFrames.buildTxPacketWithAck(
                            mpdu = m2Mpdu,
                            hdrLen = 24,
                            rateCtl = 0x0000,
                            ackCtl = Mt7601uActiveScanner.MT_TXWI_ACK_CTL_REQ or Mt7601uActiveScanner.MT_TXWI_ACK_CTL_NSEQ,
                            wcid = STA_WCID,
                            pktId = pktId,
                            wiv = true,
                            qsel = Mt7601uActiveScanner.MT_QSEL_EDCA,
                        )
                        try {
                            val txRet = stepConn.bulkTransfer(epTxMgmt, m2Pkt, m2Pkt.size, TX_BULK_TIMEOUT_MS)
                            if (txRet != m2Pkt.size) {
                                throw Step15cFailFastException("TX_M2", "bulkTransfer OUT returned $txRet", "TX_M2_ERR")
                            }
                            emitBoth(LogLevel.TX, "Step 15c.6: EAPOL M2 #$attempt/$MAX_M2_TRIES sent (pktId=$pktId)", null)
                        } finally {
                            m2Pkt.fill(0)
                        }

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
                                if (stats.any { it.pktId == pktId && it.success }) m2Acked = true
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
                                if (parsed.mgmtDeauthReason != null) {
                                    throw Step15cFailFastException("DEAUTH_BEFORE_M3", "Deauth reason=${parsed.mgmtDeauthReason}", "DEAUTH_${parsed.mgmtDeauthReason}")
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
                            if (stats.any { it.pktId == pktId && it.success }) m2Acked = true
                        }
                        if (m3Parsed != null) break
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
                                    if (parsed.mgmtDeauthReason != null) {
                                        throw Step15cFailFastException("DEAUTH_BEFORE_M3", "Deauth reason=${parsed.mgmtDeauthReason}", "DEAUTH_${parsed.mgmtDeauthReason}")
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

                // ---------- PHASE G: VERIFY M3 MIC & UNWRAP GTK ----------
                val m3 = m3Parsed ?: throw Step15cFailFastException("M3_TIMEOUT", "EAPOL M3 timed out", "M3_TIMEOUT")
                if (!Mt7601uWpa2Frames.verifyEapolM3Mic(ptk.kck, m3)) {
                    throw Step15cFailFastException("M3_MIC_FAIL", "M3 MIC verification failed", "M3_MIC_FAIL")
                }
                m3MicOk = true
                emitBoth(LogLevel.SUCCESS, "Step 15c.7: EAPOL M3 MIC OK (${m3.metadataSummary()})", null)

                val gtkFromM3 = Mt7601uWpa2CompleteFrames.extractGtkFromEncryptedKeyData(ptk.kek, m3)
                    ?: throw Step15cFailFastException("GTK_UNWRAP_FAIL", "Failed to AES-unwrap or locate GTK KDE in M3 KeyData", "GTK_UNWRAP_FAIL")
                extractedGtk = gtkFromM3
                val m3GtkCipher = if (gtkFromM3.gtkBytes.size == 32) MT_CIPHER_TKIP else MT_CIPHER_AES_CCMP
                gtkCipherLabel = if (m3GtkCipher == MT_CIPHER_TKIP) "TKIP" else "CCMP"

                // ---------- PHASE H: SEND M4 UNENCRYPTED & WAIT TX_STAT ACK BEFORE KEY INSTALL ----------
                currentStage = "tx_m4_wait_ack"
                checkBudget(currentStage)

                val m4Mpdu = Mt7601uWpa2CompleteFrames.buildEapolM4Mpdu(
                    apBssid = targetAp.bssidBytes,
                    chipMac = txPowerCfg.chipMac,
                    eapolVersion = m3.eapolVersion,
                    replayCounter = m3.replayCounter,
                    kck = ptk.kck,
                )
                try {
                    for (attempt in 1..MAX_M4_TRIES) {
                        currentCoroutineContext().ensureActive()
                        checkBudget("m4_try_$attempt")
                        val pktId = 10
                        val m4Pkt = Mt7601uMgmtFrames.buildTxPacketWithAck(
                            mpdu = m4Mpdu,
                            hdrLen = 24,
                            rateCtl = 0x0000,
                            ackCtl = Mt7601uActiveScanner.MT_TXWI_ACK_CTL_REQ or Mt7601uActiveScanner.MT_TXWI_ACK_CTL_NSEQ,
                            wcid = STA_WCID,
                            pktId = pktId,
                            wiv = true,
                            qsel = Mt7601uActiveScanner.MT_QSEL_EDCA,
                        )
                        try {
                            val txRet = stepConn.bulkTransfer(epTxMgmt, m4Pkt, m4Pkt.size, TX_BULK_TIMEOUT_MS)
                            if (txRet != m4Pkt.size) {
                                throw Step15cFailFastException("TX_M4", "bulkTransfer OUT returned $txRet (expected ${m4Pkt.size})", "TX_M4_ERR")
                            }
                            m4Sent = true
                            emitBoth(LogLevel.TX, "Step 15c.8: EAPOL M4 #$attempt/$MAX_M4_TRIES sent unencrypted (WIV=1, pktId=$pktId)", null)
                        } finally {
                            m4Pkt.fill(0)
                        }

                        // Wait explicitly for TX_STAT_FIFO ACK (pktId=10) before installing ANY hardware keys
                        val ackWaitEnd = minOf(System.currentTimeMillis() + M4_ACK_WAIT_MS, deadlineMs)
                        while (System.currentTimeMillis() < ackWaitEnd && !m4Acked) {
                            currentCoroutineContext().ensureActive()
                            delay(12L)
                            val stats = drainTxStatFifo(stepConn, "m4#$attempt")
                            val m4Stat = stats.firstOrNull { it.pktId == pktId }
                            if (m4Stat != null) {
                                if (m4Stat.success) {
                                    m4Acked = true
                                } else {
                                    fullLog(LogLevel.WARN, "M4 TX_STAT reported NACK (ok=0, retry next)", null)
                                    break
                                }
                            }
                        }
                        if (m4Acked) break
                    }
                } finally {
                    m4Mpdu.fill(0)
                }

                if (!m4Acked) {
                    throw Step15cFailFastException(
                        "M4_NO_ACK",
                        "EAPOL M4 was not ACKed in MT_TX_STAT_FIFO; aborted BEFORE installing keys",
                        "M4_NO_ACK",
                    )
                }
                emitBoth(LogLevel.SUCCESS, "Step 15c.8: EAPOL M4 ACKed (TX_STAT ok=1) -> installing HW keys", null)

                // ---------- PHASE I: INSTALL PTK (WCID 1) AND GTK (WCID 126 + SKEY) ----------
                currentStage = "install_hw_keys"
                checkBudget(currentStage)

                // 1. Pairwise TK on WCID 1 (CCMP=4, PAIRWISE=1)
                installWcidKey(
                    connection = stepConn,
                    wcid = STA_WCID,
                    keyBytes = ptk.tk,
                    keyIdx = 0,
                    cipher = MT_CIPHER_AES_CCMP,
                    pairwise = true,
                    fullLog = fullLog,
                )
                ptkInstalled = true

                // 2. Group GTK on GROUP_WCID(0)=126 + SKEY(0, keyId) + SKEY_MODE(0)
                installGroupKey(
                    connection = stepConn,
                    vifIdx = VIF_IDX_0,
                    groupWcid = GROUP_WCID_0,
                    keyBytes = gtkFromM3.gtkBytes,
                    keyIdx = gtkFromM3.keyId,
                    cipher = m3GtkCipher,
                    fullLog = fullLog,
                )
                gtkInstalled = true
                installedGtkKeyId = gtkFromM3.keyId
                installedGtkKeyIds += gtkFromM3.keyId
                emitBoth(
                    LogLevel.SUCCESS,
                    "Step 15c.8b: Installed PTK (WCID=$STA_WCID CCMP) & GTK (WCID=$GROUP_WCID_0 keyId=${gtkFromM3.keyId} $gtkCipherLabel) OK",
                    null,
                )

                // Read back MT_WCID_ATTR(1) and MT_SKEY_MODE(0) (cipher mode only, never keys or IV/PN)
                val wcidAttrReadVal = readRegisterWithRaw(stepConn, "MT_WCID_ATTR(1) (read-back)", wcidAttrAddr(STA_WCID), fullLog).first
                val (attrCipher, attrPw) = decodeWcidAttrCipher(wcidAttrReadVal)
                wcidAttr1ReadBack = "cipher=${cipherModeName(attrCipher)}($attrCipher), pairwise=${if (attrPw) 1 else 0}"

                val skeyModeReadVal = readRegisterWithRaw(stepConn, "MT_SKEY_MODE(0) (read-back)", skeyModeAddr(VIF_IDX_0), fullLog).first
                val skeyCipher = decodeSkeyModeCipher(skeyModeReadVal, VIF_IDX_0, gtkFromM3.keyId)
                skeyModeReadBack = "keyId=${gtkFromM3.keyId}, cipher=${cipherModeName(skeyCipher)}($skeyCipher)"

                emitBoth(
                    LogLevel.INFO,
                    "Step 15c.8b read-back: MT_WCID_ATTR(1)=[$wcidAttr1ReadBack] | MT_SKEY_MODE(0)=[$skeyModeReadBack]",
                    null,
                )

                // ---------- PHASE J: SHORT WAIT FOR OPTIONAL GROUP M1 -> M2 ----------
                currentStage = "group_m1_optional"
                val groupWaitEnd = minOf(System.currentTimeMillis() + GROUP_M1_WAIT_MS, deadlineMs)
                while (System.currentTimeMillis() < groupWaitEnd && !groupM1Received) {
                    currentCoroutineContext().ensureActive()
                    val rem = (groupWaitEnd - System.currentTimeMillis()).toInt().coerceIn(10, EP84_READ_TIMEOUT_MS)
                    val ret = stepConn.bulkTransfer(epRx, rxBuffer, rxBuffer.size, rem)
                    if (ret > 0) {
                        val rxOutcome = Mt7601uWpa2CompleteFrames.parsePostM4RxBuffer(
                            buffer = rxBuffer,
                            length = ret,
                            chipMac = txPowerCfg.chipMac,
                            apBssid = targetAp.bssidBytes,
                            targetIpBytes = targetIpBytes,
                            wantGroupM1 = true,
                            wantArpReply = false,
                        )
                        recordRxFlags(rxOutcome.handledRxFlags)
                        if (rxOutcome.mgmtDeauthReason != null) {
                            throw Step15cFailFastException("DEAUTH_POST_M4", "AP sent Deauth/Disassoc reason=${rxOutcome.mgmtDeauthReason}", "DEAUTH_${rxOutcome.mgmtDeauthReason}")
                        }
                        val gm1 = rxOutcome.groupM1
                        if (gm1 != null) {
                            groupM1Parsed = gm1
                            handleGroupM1(
                                connection = stepConn,
                                epTxMgmt = epTxMgmt,
                                apBssid = targetAp.bssidBytes,
                                chipMac = txPowerCfg.chipMac,
                                ptk = ptk,
                                groupM1 = gm1,
                                installedGtkKeyIds = installedGtkKeyIds,
                                onGtkUpdated = { newKeyId, newCipherLabel, newGtk ->
                                    rotatedGtk?.zeroSensitive()
                                    rotatedGtk = newGtk
                                    installedGtkKeyId = newKeyId
                                    gtkCipherLabel = newCipherLabel
                                    val updSkeyMode = readRegisterWithRaw(stepConn, "MT_SKEY_MODE(0) (post-gm1)", skeyModeAddr(VIF_IDX_0), fullLog).first
                                    val updCipher = decodeSkeyModeCipher(updSkeyMode, VIF_IDX_0, newKeyId)
                                    skeyModeReadBack = "keyId=$newKeyId, cipher=${cipherModeName(updCipher)}($updCipher)"
                                },
                                emitBoth = emitBoth,
                                fullLog = fullLog,
                                drainTxStat = { drainTxStatFifo(stepConn, "group_m2") },
                            )
                            groupM1Received = true
                            groupM2Sent = true
                        }
                    } else if (ret < 0) {
                        delay(2L)
                    }
                }

                // ---------- PHASE K: PROTECTED ARP VERIFICATION (MAX 3 REQUESTS, 1000ms WAIT EACH) ----------
                currentStage = "arp_verify"
                val arpMpdu = Mt7601uWpa2CompleteFrames.buildProtectedArpProbeMpdu(
                    apBssid = targetAp.bssidBytes,
                    chipMac = txPowerCfg.chipMac,
                    targetIpBytes = targetIpBytes,
                    clientIpBytes = clientIpBytes,
                )

                for (attempt in 1..MAX_ARP_TRIES) {
                    currentCoroutineContext().ensureActive()
                    checkBudget("arp_try_$attempt")
                    val pktId = 11 + attempt // 12..14
                    val arpPkt = Mt7601uWpa2CompleteFrames.buildProtectedTxPacketWithAck(
                        mpdu = arpMpdu,
                        wcid = STA_WCID,
                        pktId = pktId,
                    )
                    val txRet = stepConn.bulkTransfer(epTxMgmt, arpPkt, arpPkt.size, TX_BULK_TIMEOUT_MS)
                    if (txRet != arpPkt.size) {
                        throw Step15cFailFastException("TX_ARP", "bulkTransfer OUT returned $txRet (expected ${arpPkt.size})", "TX_ARP_ERR")
                    }
                    arpSentCount = attempt
                    emitBoth(
                        LogLevel.TX,
                        "Step 15c.9: ARP #$attempt/$MAX_ARP_TRIES sent (60B Protected MPDU, WIV=0, SPA=$trimmedClientIp -> TPA=$trimmedRouterIp, pktId=$pktId)",
                        null,
                    )
                    if (attempt == 1) {
                        val txInfoHex = Mt7601uWpa2CompleteFrames.formatHexBytes(arpPkt, 0, 4)
                        val txWiHex = Mt7601uWpa2CompleteFrames.formatHexBytes(arpPkt, 4, 24)
                        val hdr80211Hex = Mt7601uWpa2CompleteFrames.formatHexBytes(arpPkt, 24, 48)
                        firstArpTxDump = "TXINFO(4B)=$txInfoHex | TXWI(20B)=$txWiHex | HDR(24B)=$hdr80211Hex"
                        emitBoth(
                            LogLevel.TX,
                            "Step 15c.9 TX#1 dump: TXINFO=$txInfoHex",
                            "TXWI(20B)=$txWiHex\n802.11_HDR(24B)=$hdr80211Hex",
                        )
                    }

                    val arpWaitEnd = minOf(System.currentTimeMillis() + ARP_REPLY_WAIT_MS, deadlineMs)
                    while (System.currentTimeMillis() < arpWaitEnd && !arpReplied) {
                        currentCoroutineContext().ensureActive()
                        val rem = (arpWaitEnd - System.currentTimeMillis()).toInt().coerceIn(10, EP84_READ_TIMEOUT_MS)
                        val ret = stepConn.bulkTransfer(epRx, rxBuffer, rxBuffer.size, rem)
                        if (ret > 0) {
                            val rxOutcome = Mt7601uWpa2CompleteFrames.parsePostM4RxBuffer(
                                buffer = rxBuffer,
                                length = ret,
                                chipMac = txPowerCfg.chipMac,
                                apBssid = targetAp.bssidBytes,
                                targetIpBytes = targetIpBytes,
                                wantGroupM1 = !groupM1Received,
                                wantArpReply = true,
                            )
                            arpPhaseTotalRxFrames += rxOutcome.framesInUrb
                            for (diag in rxOutcome.dataFrameDiags) {
                                arpPhaseDataFrames++
                                if (diag.isProtected) arpPhaseProtectedDataFrames++
                                val flagLine = "${diag.flags.formatLogLine()} prot=${if (diag.isProtected) 1 else 0}"
                                emitBoth(
                                    LogLevel.RX,
                                    "Step 15c.9 Data#$arpPhaseDataFrames: $flagLine",
                                    "HDR24=${diag.header24Hex}",
                                )
                                if (rxFlagLogs.size < MAX_STORED_RX_FLAG_LOGS) {
                                    rxFlagLogs += flagLine
                                }
                                if (arpDataHeaderHexList.size < MAX_STORED_RX_FLAG_LOGS) {
                                    arpDataHeaderHexList += "Data#$arpPhaseDataFrames: ${diag.header24Hex}"
                                }
                            }
                            if (rxOutcome.mgmtDeauthReason != null) {
                                rxOutcome.groupM1?.zeroSensitive()
                                throw Step15cFailFastException("DEAUTH_DURING_ARP", "AP sent Deauth/Disassoc reason=${rxOutcome.mgmtDeauthReason}", "DEAUTH_${rxOutcome.mgmtDeauthReason}")
                            }
                            val lateGm1 = rxOutcome.groupM1
                            if (lateGm1 != null && !groupM1Received) {
                                groupM1Parsed = lateGm1
                                handleGroupM1(
                                    connection = stepConn,
                                    epTxMgmt = epTxMgmt,
                                    apBssid = targetAp.bssidBytes,
                                    chipMac = txPowerCfg.chipMac,
                                    ptk = ptk,
                                    groupM1 = lateGm1,
                                    installedGtkKeyIds = installedGtkKeyIds,
                                    onGtkUpdated = { newKeyId, newCipherLabel, newGtk ->
                                        rotatedGtk?.zeroSensitive()
                                        rotatedGtk = newGtk
                                        installedGtkKeyId = newKeyId
                                        gtkCipherLabel = newCipherLabel
                                        val updSkeyMode = readRegisterWithRaw(stepConn, "MT_SKEY_MODE(0) (post-gm1)", skeyModeAddr(VIF_IDX_0), fullLog).first
                                        val updCipher = decodeSkeyModeCipher(updSkeyMode, VIF_IDX_0, newKeyId)
                                        skeyModeReadBack = "keyId=$newKeyId, cipher=${cipherModeName(updCipher)}($updCipher)"
                                    },
                                    emitBoth = emitBoth,
                                    fullLog = fullLog,
                                    drainTxStat = { drainTxStatFifo(stepConn, "group_m2_late") },
                                )
                                groupM1Received = true
                                groupM2Sent = true
                            } else {
                                lateGm1?.zeroSensitive()
                            }

                            val reply = rxOutcome.arpReply
                            if (reply != null) {
                                arpReplied = true
                                arpReplyType = if (reply.isBroadcast) "broadcast (group key)" else "unicast (pairwise key)"
                                emitBoth(
                                    LogLevel.SUCCESS,
                                    "Step 15c.9: ARP Reply proven ($arpReplyType) | ${reply.flags.formatLogLine()}",
                                    null,
                                )
                                break
                            }
                        } else if (ret < 0) {
                            delay(2L)
                        }
                    }
                    drainTxStatFifo(stepConn, "arp#$attempt")
                    if (arpReplied) break
                }

                val arpOutcome = resolveArpOutcomeCategory()
                emitBoth(
                    if (arpReplied) LogLevel.SUCCESS else LogLevel.WARN,
                    "Step 15c.9 Outcome: $arpOutcome (totalRx=$arpPhaseTotalRxFrames, data=$arpPhaseDataFrames, protected=$arpPhaseProtectedDataFrames, sent=$arpSentCount/$MAX_ARP_TRIES)",
                    null,
                )

                // ---------- PHASE L: BEST-EFFORT DEAUTH ----------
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
                            wcid = STA_WCID,
                            pktId = 15,
                        )
                        val dRet = stepConn.bulkTransfer(epTxMgmt, deauthPkt, deauthPkt.size, 250)
                        deauthSent = (dRet == deauthPkt.size)
                        delay(20L)
                        drainTxStatFifo(stepConn, "deauth")
                        emitBoth(LogLevel.TX, "Step 15c.10: Best-effort Deauth (reason=3) -> $dRet/${deauthPkt.size}B", null)
                    }.onFailure { err ->
                        fullLog(LogLevel.WARN, "Best-effort Deauth failed (non-fatal): ${err.message}", null)
                    }
                }
            } finally {
                // Zero ALL sensitive buffers immediately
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
                extractedGtk?.zeroSensitive()
                groupM1Parsed?.zeroSensitive()
                rotatedGtk?.zeroSensitive()

                val cleanupErrors = mutableListOf<String>()

                // 1. Stop TX/RX cleanly (do NOT call chipOnOff(false) per spec!)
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

                // 2. Wipe ONLY keys installed in this step
                runCatching {
                    var wipedAny = false
                    if (ptkInstalled) {
                        wipeWcidKey(stepConn, STA_WCID, savedWcid1Attr, fullLog)
                        wipedAny = true
                    }
                    if (gtkInstalled || installedGtkKeyIds.isNotEmpty()) {
                        wipeWcidKey(stepConn, GROUP_WCID_0, savedWcid126Attr, fullLog)
                        for (kid in installedGtkKeyIds) {
                            wipeSharedKey(stepConn, VIF_IDX_0, kid, fullLog)
                        }
                        savedSkeyMode0?.let { origMode ->
                            writeReg32FailFast(stepConn, "MT_SKEY_MODE(0) (restore)", skeyModeAddr(VIF_IDX_0), origMode, fullLog)
                        }
                        wipedAny = true
                    }
                    keysWiped = wipedAny
                }.onFailure { cleanupErrors += "key_wipe: ${it.message}" }

                // 3. Restore ONLY registers modified by Step 15c
                fun restoreReg(label: String, addr: Int, value: Int?) {
                    if (value == null) return
                    runCatching { writeReg32FailFast(stepConn, "$label (restore)", addr, value, fullLog) }
                        .onFailure { cleanupErrors += "$label: ${it.message}" }
                }

                restoreReg("MT_WCID_DROP(1)", Mt7601uWpa2Authenticator.MT_WCID_DROP_0, savedWcidDrop0)
                if (!ptkInstalled) restoreReg("MT_WCID_ATTR(1)", wcidAttrAddr(STA_WCID), savedWcid1Attr)
                restoreReg("MT_WCID_ADDR(1)[0]", Mt7601uWpa2Authenticator.MT_WCID_1_ADDR_DW0, savedWcid1AddrDw0)
                restoreReg("MT_WCID_ADDR(1)[1]", Mt7601uWpa2Authenticator.MT_WCID_1_ADDR_DW1, savedWcid1AddrDw1)
                restoreReg("MT_MAC_BSSID_DW0", Mt7601uWpa2Authenticator.MT_MAC_BSSID_DW0, savedBssidDw0)
                restoreReg("MT_MAC_BSSID_DW1", Mt7601uWpa2Authenticator.MT_MAC_BSSID_DW1, savedBssidDw1)
                restoreReg("MT_BKOFF_SLOT_CFG", Mt7601uWpa2Authenticator.MT_BKOFF_SLOT_CFG, savedBkoffSlotCfg)
                restoreReg("MT_LEGACY_BASIC_RATE", Mt7601uWpa2Authenticator.MT_LEGACY_BASIC_RATE, savedLegacyBasicRate)
                restoreReg("MT_HT_FBK_CFG0", Mt7601uWpa2Authenticator.MT_HT_FBK_CFG0, savedHtFbkCfg0)
                restoreReg("MT_HT_FBK_CFG1", Mt7601uWpa2Authenticator.MT_HT_FBK_CFG1, savedHtFbkCfg1)
                restoreReg("MT_LG_FBK_CFG0", Mt7601uWpa2Authenticator.MT_LG_FBK_CFG0, savedLgFbkCfg0)
                restoreReg("MT_LG_FBK_CFG1", Mt7601uWpa2Authenticator.MT_LG_FBK_CFG1, savedLgFbkCfg1)
                restoreReg("MT_TX_ALC_CFG_0", Mt7601uActiveScanner.MT_TX_ALC_CFG_0, savedTxAlcCfg0)
                savedTxPwrCfg0to4?.let { arr ->
                    for (i in arr.indices) restoreReg("MT_TX_PWR_CFG_$i", Mt7601uActiveScanner.MT_TX_PWR_CFG_0 + i * 4, arr[i])
                }
                restoreReg("MT_TX_PWR_CFG_7", Mt7601uActiveScanner.MT_TX_PWR_CFG_7, savedTxPwrCfg7)
                restoreReg("MT_TX_PWR_CFG_9", Mt7601uActiveScanner.MT_TX_PWR_CFG_9, savedTxPwrCfg9)
                restoreReg("MT_AUTO_RSP_CFG", Mt7601uWpa2Authenticator.MT_AUTO_RSP_CFG, savedAutoRspCfg)
                restoreReg("MT_RX_FILTR_CFG", Mt7601uPassiveScanner.MT_RX_FILTR_CFG, savedRxFilter)
                agcSave?.let { origAgc ->
                    runCatching { writeBbpSerialFailFast(stepConn, 66, origAgc, "mt7601u_agc_restore (BBP R66)", fullLog) }
                        .onFailure { cleanupErrors += "agc_restore: ${it.message}" }
                }

                // Do NOT call chipOnOff(false) in Step 15c finally (user instruction: "do not power off the chip").

                // 4. Verify MT_MAC_SYS_CTRL == 0x00000000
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
                        val msg = "CRITICAL: MT_MAC_SYS_CTRL restore failed after Step 15c! Read=${Mt7601uProtocol.formatU32Hex(readBack)}"
                        emitBoth(LogLevel.ERROR, msg, raw)
                        onMacRestoreCriticalError?.invoke(msg)
                    } else {
                        fullLog(LogLevel.INFO, "Step 15c finally verified: MT_MAC_SYS_CTRL == 0x00000000 (chip left powered on)", raw)
                    }
                } catch (e: Exception) {
                    macRestoreFailed = true
                    val msg = "CRITICAL: Failed to verify MT_MAC_SYS_CTRL=0x00000000 in Step 15c finally: ${e.message}"
                    emitBoth(LogLevel.ERROR, msg, null)
                    onMacRestoreCriticalError?.invoke(msg)
                }

                runCatching {
                    drainEp84(stepConn, epRx, rxBuffer, fullLog)
                    drainEp85(stepConn, epCmdIn, fullLog)
                }
                if (cleanupErrors.isNotEmpty()) {
                    fullLog(LogLevel.WARN, "Step 15c cleanup notes: ${cleanupErrors.joinToString("; ")}", null)
                }
            }

            if (macRestoreFailed) {
                val err = "MT_MAC_SYS_CTRL restore verification failed"
                val partial = buildResult("Step 15c FAIL (MAC_SYS_CTRL_RESTORE)", true, err)
                emitStep15cSummary(false, "MAC_SYS_CTRL_RESTORE_FAILED")
                return@withContext Wpa2CompleteOutcome.FailFastError(
                    stage = "MAC_SYS_CTRL_RESTORE",
                    detail = err,
                    restoreFailed = true,
                    macSysCtrlFinal = if (macSysCtrlFinal == -1) null else macSysCtrlFinal,
                    partialResult = partial,
                )
            }

            val ap = foundAp!!
            val arpTag = resolveArpOutcomeCategory()
            val headline = "M4+Keys OK ($arpTag): ${ap.ssid} (${ap.bssidString} ch${ap.channel}) (${elapsedMs()}ms)"
            emitStep15cSummary(true, "NONE")
            Wpa2CompleteOutcome.Completed(buildResult(headline, false, null))
        } catch (ce: CancellationException) {
            emitStep15cSummary(false, if (macRestoreFailed) "CANCELLED_AND_MAC_RESTORE_FAILED" else "CANCELLED")
            throw ce
        } catch (e: Step15cFailFastException) {
            val partial = buildResult("Step 15c FAIL (${e.stage})", true, "${e.stage}: ${e.detail}")
            emitBoth(LogLevel.ERROR, "Step 15c FAIL at ${e.stage}: ${e.detail}", REPLUG_AND_RELOAD_MESSAGE)
            emitStep15cSummary(false, e.errorCode)
            Wpa2CompleteOutcome.FailFastError(
                stage = e.stage,
                detail = e.detail,
                restoreFailed = macRestoreFailed || e.restoreFailed,
                macSysCtrlFinal = if (macSysCtrlFinal == -1) null else macSysCtrlFinal,
                partialResult = partial,
            )
        } catch (e: Exception) {
            val detail = e.message ?: e::class.java.simpleName
            val partial = buildResult("Step 15c FAIL ($currentStage)", true, "$currentStage: $detail")
            emitBoth(LogLevel.ERROR, "Step 15c exception at $currentStage: $detail", REPLUG_AND_RELOAD_MESSAGE)
            emitStep15cSummary(false, if (macRestoreFailed) "MAC_RESTORE_FAILED" else "EXCEPTION")
            Wpa2CompleteOutcome.FailFastError(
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
            extractedGtk?.zeroSensitive()
            groupM1Parsed?.zeroSensitive()
            rotatedGtk?.zeroSensitive()
            if (connection != null && claimedInterface != null) {
                runCatching { connection.releaseInterface(claimedInterface) }
            }
            if (connection != null) {
                runCatching { connection.close() }
            }
        }
    }

    private suspend fun handleGroupM1(
        connection: UsbDeviceConnection,
        epTxMgmt: UsbEndpoint,
        apBssid: ByteArray,
        chipMac: ByteArray,
        ptk: Wpa2Ptk,
        groupM1: Mt7601uWpa2Frames.ParsedEapolKey,
        installedGtkKeyIds: MutableSet<Int>,
        onGtkUpdated: (Int, String, Mt7601uWpa2CompleteFrames.ExtractedGtk) -> Unit,
        emitBoth: (LogLevel, String, String?) -> Unit,
        fullLog: (LogLevel, String, String?) -> Unit,
        drainTxStat: () -> List<Mt7601uTxStatEntry>,
    ) {
        if (!Mt7601uWpa2CompleteFrames.verifyEapolMic(ptk.kck, groupM1)) {
            throw Step15cFailFastException("GROUP_M1_MIC_FAIL", "Group M1 MIC verification failed", "GROUP_M1_MIC_FAIL")
        }
        emitBoth(LogLevel.RX, "Step 15c.8c: Group M1 received (${groupM1.metadataSummary()}) -> MIC OK", null)

        val newGtk = Mt7601uWpa2CompleteFrames.extractGtkFromEncryptedKeyData(ptk.kek, groupM1)
        if (newGtk != null) {
            val cipher = if (newGtk.gtkBytes.size == 32) MT_CIPHER_TKIP else MT_CIPHER_AES_CCMP
            val cipherLabel = if (cipher == MT_CIPHER_TKIP) "TKIP" else "CCMP"
            installGroupKey(
                connection = connection,
                vifIdx = VIF_IDX_0,
                groupWcid = GROUP_WCID_0,
                keyBytes = newGtk.gtkBytes,
                keyIdx = newGtk.keyId,
                cipher = cipher,
                fullLog = fullLog,
            )
            installedGtkKeyIds += newGtk.keyId
            onGtkUpdated(newGtk.keyId, cipherLabel, newGtk)
            emitBoth(LogLevel.INFO, "Step 15c.8c: Updated GTK from Group M1 (keyId=${newGtk.keyId} $cipherLabel)", null)
        }

        val gm2Mpdu = Mt7601uWpa2CompleteFrames.buildEapolGroupM2Mpdu(
            apBssid = apBssid,
            chipMac = chipMac,
            eapolVersion = groupM1.eapolVersion,
            replayCounter = groupM1.replayCounter,
            kck = ptk.kck,
            protectedBit = true,
        )
        val gm2Pkt = Mt7601uWpa2CompleteFrames.buildProtectedTxPacketWithAck(
            mpdu = gm2Mpdu,
            wcid = STA_WCID,
            pktId = 11,
        )
        try {
            val txRet = connection.bulkTransfer(epTxMgmt, gm2Pkt, gm2Pkt.size, TX_BULK_TIMEOUT_MS)
            if (txRet != gm2Pkt.size) {
                throw Step15cFailFastException("TX_GROUP_M2", "bulkTransfer OUT returned $txRet", "TX_GROUP_M2_ERR")
            }
            emitBoth(LogLevel.TX, "Step 15c.8c: Group M2 sent (Protected WIV=0, pktId=11)", null)
            delay(25L)
            drainTxStat()
        } finally {
            gm2Mpdu.fill(0)
            gm2Pkt.fill(0)
        }
    }

    /**
     * Installs key material into MT_WCID_KEY(wcid), MT_WCID_IV(wcid), and MT_WCID_ATTR(wcid)
     * matching reference/linux-mt7601u/mac.c:530-569 without ever logging key or IV bytes.
     */
    private fun installWcidKey(
        connection: UsbDeviceConnection,
        wcid: Int,
        keyBytes: ByteArray,
        keyIdx: Int,
        cipher: Int,
        pairwise: Boolean,
        fullLog: (LogLevel, String, String?) -> Unit,
    ) {
        val paddedKey = ByteArray(32)
        try {
            keyBytes.copyInto(paddedKey, destinationOffset = 0, endIndex = minOf(keyBytes.size, 32))
            val keyBase = wcidKeyAddr(wcid)
            for (w in 0 until 8) {
                val word = Mt7601uProtocol.decodeLe32(paddedKey, w * 4)
                writeReg32SecretSafe(connection, "MT_WCID_KEY($wcid)[$w]", keyBase + w * 4, word, fullLog)
            }
        } finally {
            paddedKey.fill(0)
        }

        // mac.c:546-557: iv_data[0] |= 1; iv_data[3] = (keyIdx << 6) | 0x20
        val ivWord0 = 0x20000001 or ((keyIdx and 0x03) shl 30)
        val ivBase = wcidIvAddr(wcid)
        writeReg32SecretSafe(connection, "MT_WCID_IV($wcid)[0]", ivBase, ivWord0, fullLog)
        writeReg32SecretSafe(connection, "MT_WCID_IV($wcid)[1]", ivBase + 4, 0x00000000, fullLog)

        val attrAddr = wcidAttrAddr(wcid)
        val curAttr = readRegisterWithRaw(connection, "MT_WCID_ATTR($wcid) (rmw)", attrAddr, fullLog).first
        var nextAttr = curAttr and MT_WCID_ATTR_CIPHER_CLEAR_MASK.inv()
        nextAttr = nextAttr or ((cipher and 0x07) shl 1) or (((cipher ushr 3) and 0x01) shl 10)
        if (pairwise) {
            nextAttr = nextAttr or MT_WCID_ATTR_PAIRWISE
        }
        writeReg32FailFast(connection, "MT_WCID_ATTR($wcid) (cipher=$cipher pw=$pairwise)", attrAddr, nextAttr, fullLog)
    }

    /**
     * Installs group key into GROUP_WCID(0)=126 + MT_SKEY(vifIdx, keyIdx) + MT_SKEY_MODE(vifIdx)
     * matching reference/linux-mt7601u/main.c:324-332 and mac.c:571-593 without logging key bytes.
     */
    private fun installGroupKey(
        connection: UsbDeviceConnection,
        vifIdx: Int,
        groupWcid: Int,
        keyBytes: ByteArray,
        keyIdx: Int,
        cipher: Int,
        fullLog: (LogLevel, String, String?) -> Unit,
    ) {
        installWcidKey(
            connection = connection,
            wcid = groupWcid,
            keyBytes = keyBytes,
            keyIdx = keyIdx,
            cipher = cipher,
            pairwise = false,
            fullLog = fullLog,
        )

        val paddedKey = ByteArray(32)
        try {
            keyBytes.copyInto(paddedKey, destinationOffset = 0, endIndex = minOf(keyBytes.size, 32))
            val skeyBase = skeyAddr(vifIdx, keyIdx)
            for (w in 0 until 8) {
                val word = Mt7601uProtocol.decodeLe32(paddedKey, w * 4)
                writeReg32SecretSafe(connection, "MT_SKEY($vifIdx,$keyIdx)[$w]", skeyBase + w * 4, word, fullLog)
            }
        } finally {
            paddedKey.fill(0)
        }

        val modeAddr = skeyModeAddr(vifIdx)
        val shift = 4 * ((keyIdx and 0x03) + 4 * (vifIdx and 0x01))
        val curMode = readRegisterWithRaw(connection, "MT_SKEY_MODE($vifIdx) (rmw)", modeAddr, fullLog).first
        val nextMode = (curMode and (0x0F shl shift).inv()) or ((cipher and 0x0F) shl shift)
        writeReg32FailFast(connection, "MT_SKEY_MODE($vifIdx) (keyIdx=$keyIdx cipher=$cipher)", modeAddr, nextMode, fullLog)
    }

    private fun wipeWcidKey(
        connection: UsbDeviceConnection,
        wcid: Int,
        savedAttr: Int?,
        fullLog: (LogLevel, String, String?) -> Unit,
    ) {
        val keyBase = wcidKeyAddr(wcid)
        for (w in 0 until 8) {
            writeReg32SecretSafe(connection, "wipe MT_WCID_KEY($wcid)[$w]", keyBase + w * 4, 0x00000000, fullLog)
        }
        val ivBase = wcidIvAddr(wcid)
        writeReg32SecretSafe(connection, "wipe MT_WCID_IV($wcid)[0]", ivBase, 0x00000000, fullLog)
        writeReg32SecretSafe(connection, "wipe MT_WCID_IV($wcid)[1]", ivBase + 4, 0x00000000, fullLog)
        writeReg32FailFast(
            connection,
            "wipe MT_WCID_ATTR($wcid)",
            wcidAttrAddr(wcid),
            savedAttr ?: 0x00000001,
            fullLog,
        )
    }

    private fun wipeSharedKey(
        connection: UsbDeviceConnection,
        vifIdx: Int,
        keyIdx: Int,
        fullLog: (LogLevel, String, String?) -> Unit,
    ) {
        val skeyBase = skeyAddr(vifIdx, keyIdx)
        for (w in 0 until 8) {
            writeReg32SecretSafe(connection, "wipe MT_SKEY($vifIdx,$keyIdx)[$w]", skeyBase + w * 4, 0x00000000, fullLog)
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
        throw Step15cFailFastException("WPDMA_IDLE($stage)", "DMA busy after $maxPolls polls", "WPDMA_BUSY")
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
                throw Step15cFailFastException(failTag, "bulkTransfer OUT returned $outRet (seq=$seq)", "MCU_OUT_ERR")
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
                throw Step15cFailFastException(failTag, "Timed out waiting for CMD_DONE (seq=$firstSeq,$seq)", "MCU_TIMEOUT($failTag)")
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
            if (!done) throw Step15cFailFastException("EFUSE_READ(0x%02X)".format(addr), "KICK timed out", "EFUSE_TIMEOUT")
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
        throw Step15cFailFastException("BBP_CSR($label)", "BUSY bit stayed set", "BBP_CSR_TIMEOUT")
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
            if (attempt < Mt7601uRfInitializer.RF_CSR_KICK_POLL_DELAY_MS) Thread.sleep(Mt7601uRfInitializer.RF_CSR_KICK_POLL_DELAY_MS)
        }
        throw Step15cFailFastException("RF_CSR($label)", "KICK bit stayed set", "RF_CSR_TIMEOUT")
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
        throw Step15cFailFastException("$registerName (0x%04X)".format(offset), "controlTransfer IN failed (last ret=$lastRet)", "USB_CTRL_IN_ERR")
    }

    private fun writeReg32SecretSafe(connection: UsbDeviceConnection, label: String, offset: Int, value: Int, fullLog: (LogLevel, String, String?) -> Unit) {
        writeVendorSingleFailFast(connection, "$label[lo]", value and 0xFFFF, offset, fullLog)
        writeVendorSingleFailFast(connection, "$label[hi]", (value ushr 16) and 0xFFFF, offset + 2, fullLog)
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
        throw Step15cFailFastException("$label (0x%04X)".format(wIndex), "controlTransfer OUT failed (last ret=$lastRet)", "USB_CTRL_OUT_ERR")
    }
}
