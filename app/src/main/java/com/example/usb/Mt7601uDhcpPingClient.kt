package com.example.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Step 16b + 16c: DHCP Request/ACK (Lease) + Router ARP + ICMP Echo (Router & 8.8.8.8).
 *
 * Reuses the proven Step 16a flow:
 *   Scan -> Open Auth -> RSN Assoc -> 4-Way Handshake (M1..M4 + ACK) -> Install PTK (WCID 1) & GTK (WCID 126 + SKEY) ->
 *   Optional Group M1/M2 -> Encrypted DHCP DISCOVER + OFFER ->
 *   16b: Encrypted DHCP REQUEST (max 3, 53=3, 50=offeredIp, 54=serverId, flags=0) -> ACK (53=5) / NAK (53=6) ->
 *   16c: ARP for router IP (SPA=leasedIp) -> learn router MAC ->
 *        ICMP Echo to router IP (3 pings max, 32B payload) ->
 *        ICMP Echo to 8.8.8.8 via router MAC (3 pings max, 32B payload; 0/3 reported cleanly) ->
 *   finally: best-effort DHCPRELEASE, best-effort Deauth, stop TX/RX, wipe keys, restore regs,
 *            verify MT_MAC_SYS_CTRL == 0x00000000 (chip left powered on).
 *
 * Hard cap: at most 12 transmitted data frames in total across 16a/16b/16c data phase.
 * Security rule: NEVER log passphrase, PMK, PTK, KCK, KEK, TK, GTK, Nonces, or Packet Numbers.
 */
object Mt7601uDhcpPingClient {

    const val DHCP_WAIT_MS = 2000L
    const val ARP_WAIT_MS = 1000L
    const val ICMP_WAIT_MS = 1000L

    const val MAX_DISCOVER_TRIES = 3
    const val MAX_REQUEST_TRIES = 3
    const val MAX_ARP_TRIES = 2
    const val MAX_ICMP_PINGS = 3
    const val MAX_TOTAL_DATA_TX_FRAMES = 12
    const val MAX_STEP16BC_BUDGET_MS = 30_000L
    const val MAX_STORED_RX_FLAG_LOGS = 60

    private val mcuSeqCounter = AtomicInteger(0)

    private fun acquireNextMcuSeq(): Int {
        while (true) {
            val prev = mcuSeqCounter.get()
            val next = Mt7601uPassiveScanner.nextMcuSeq(prev)
            if (mcuSeqCounter.compareAndSet(prev, next)) return next
        }
    }

    private class Step16bcFailFastException(
        val stage: String,
        val detail: String,
        val errorCode: String = stage,
        val restoreFailed: Boolean = false,
    ) : Exception("$stage: $detail")

    sealed interface DhcpPingOutcome {
        data class Completed(val result: Mt7601uDhcpPingResult) : DhcpPingOutcome
        data class FirmwareNotRunning(val comReg0Value: Int?) : DhcpPingOutcome
        data class FailFastError(
            val stage: String,
            val detail: String,
            val restoreFailed: Boolean = false,
            val macSysCtrlFinal: Int? = null,
            val partialResult: Mt7601uDhcpPingResult? = null,
            val message: String = Mt7601uWpa2Connector.REPLUG_AND_RELOAD_MESSAGE,
        ) : DhcpPingOutcome
    }

    suspend fun runDhcpAndPing(
        manager: UsbManager,
        device: UsbDevice,
        eepromBytes: ByteArray?,
        targetSsid: String = Mt7601uMgmtFrames.TARGET_SSID,
        passphrase: String,
        log: (LogLevel, String, String?) -> Unit,
        fullLog: (LogLevel, String, String?) -> Unit = log,
        onMacRestoreCriticalError: ((String) -> Unit)? = null,
    ): DhcpPingOutcome = withContext(Dispatchers.IO) {
        Step16bcSession(
            manager = manager,
            device = device,
            eepromBytes = eepromBytes,
            trimmedTargetSsid = targetSsid.trim(),
            passphrase = passphrase,
            log = log,
            fullLog = fullLog,
            onMacRestoreCriticalError = onMacRestoreCriticalError,
        ).run()
    }

    private class Step16bcSession(
        private val manager: UsbManager,
        private val device: UsbDevice,
        private val eepromBytes: ByteArray?,
        private val trimmedTargetSsid: String,
        private val passphrase: String,
        private val log: (LogLevel, String, String?) -> Unit,
        private val fullLog: (LogLevel, String, String?) -> Unit,
        private val onMacRestoreCriticalError: ((String) -> Unit)?,
    ) {
        private val tStartNs = System.nanoTime()
        private val deadlineMs = System.currentTimeMillis() + MAX_STEP16BC_BUDGET_MS
        private val rng = SecureRandom()
        private val xid = rng.nextInt()
        private val xidHex = "0x%08X".format(xid)

        private var connection: UsbDeviceConnection? = null
        private var claimedInterface: UsbInterface? = null
        private lateinit var stepConn: UsbDeviceConnection
        private lateinit var epRx: UsbEndpoint
        private lateinit var epCmdIn: UsbEndpoint
        private lateinit var epCmdOut: UsbEndpoint
        private lateinit var epTxMgmt: UsbEndpoint
        private lateinit var rxBuffer: ByteArray
        private lateinit var eeCalParams: Mt7601uCalEepromParams
        private lateinit var txPowerCfg: Mt7601uActiveScanner.ComputedTxPowerConfig

        private var associated = false
        private var txRxStarted = false
        private var bbpR0 = 0
        private var macSysCtrlFinal = -1
        private var macRestoreFailed = false
        private var currentStage = "init"

        // Saved registers modified by Step 16b+16c (restored in finally)
        private var savedRxFilter: Int? = null
        private var savedAutoRspCfg: Int? = null
        private var savedTxAlcCfg0: Int? = null
        private var savedTxPwrCfg0to4: IntArray? = null
        private var savedTxPwrCfg7: Int? = null
        private var savedTxPwrCfg9: Int? = null
        private var savedBssidDw0: Int? = null
        private var savedBssidDw1: Int? = null
        private var savedBkoffSlotCfg: Int? = null
        private var savedLegacyBasicRate: Int? = null
        private var savedHtFbkCfg0: Int? = null
        private var savedHtFbkCfg1: Int? = null
        private var savedLgFbkCfg0: Int? = null
        private var savedLgFbkCfg1: Int? = null
        private var savedWcidDrop0: Int? = null
        private var savedWcid1AddrDw0: Int? = null
        private var savedWcid1AddrDw1: Int? = null
        private var savedWcid1Attr: Int? = null
        private var savedWcid126Attr: Int? = null
        private var savedSkeyMode0: Int? = null
        private var agcSave: Int? = null

        // Progress tracking (NO keys, passphrases, or PNs!)
        private var foundAp: Mt7601uWpa2Frames.Wpa2ApCandidate? = null
        private val seenByKey = LinkedHashMap<String, Mt7601uSeenAp>()
        private var authStatusCode: Int? = null
        private var assocStatusCode: Int? = null
        private var assocAid: Int? = null
        private var m3MicOk = false
        private var m4Sent = false
        private var m4Acked = false
        private var ptkInstalled = false
        private var gtkInstalled = false
        private var installedGtkKeyId: Int? = null
        private val installedGtkKeyIds = linkedSetOf<Int>()
        private var gtkCipherLabel: String? = null
        private var groupM1Received = false
        private var groupM2Sent = false

        private var discoverSentCount = 0
        private var matchedOffer: Mt7601uDhcpFrames.DhcpOfferMatch? = null

        private var requestSentCount = 0
        private var dhcpAcked = false
        private var dhcpNakReceived = false
        private var nakMessage: String? = null
        private var leasedIpStr: String? = null
        private var leasedIpBytes: ByteArray? = null
        private var serverIdStr: String? = null
        private var serverIdBytes: ByteArray? = null
        private var subnetMaskStr: String? = null
        private var routerIpStr: String? = null
        private var routerIpBytes: ByteArray? = null
        private var dnsServersStr: String? = null
        private var leaseTimeSec: Long? = null

        private var routerArpSentCount = 0
        private var routerMacBytes: ByteArray? = null
        private var routerMacStr: String? = null

        private var routerPingSent = 0
        private var routerPingReplies = 0
        private val routerPingRttsMs = mutableListOf<Double>()

        private var publicPingSent = 0
        private var publicPingReplies = 0
        private val publicPingRttsMs = mutableListOf<Double>()
        private var publicPingStatusNote: String? = null

        private var txDataFramesSent = 0
        private var dhcpReleaseSent = false
        private var pktIdCounter = 11

        private var totalRxFrames = 0
        private var dataFrames = 0
        private var protectedDataFrames = 0
        private var decryptCount = 0
        private var icvErrCount = 0
        private var micErrCount = 0
        private val rxFlagLogs = mutableListOf<String>()

        private var keysWiped = false
        private var deauthSent = false
        private val txStatEntries = mutableListOf<Mt7601uTxStatEntry>()

        // Sensitive key material strictly in memory and zeroed in finally
        private var pmkBytes: ByteArray? = null
        private var snonceBytes: ByteArray? = null
        private var ptkKeys: Wpa2Ptk? = null
        private var m1Parsed: Mt7601uWpa2Frames.ParsedEapolKey? = null
        private var m3Parsed: Mt7601uWpa2Frames.ParsedEapolKey? = null
        private var extractedGtk: Mt7601uWpa2CompleteFrames.ExtractedGtk? = null
        private var groupM1Parsed: Mt7601uWpa2Frames.ParsedEapolKey? = null
        private var rotatedGtk: Mt7601uWpa2CompleteFrames.ExtractedGtk? = null

        suspend fun run(): DhcpPingOutcome {
            try {
                validateAndOpenUsb()?.let { return it }
                return executeWithClaimedDevice()
            } catch (ce: CancellationException) {
                emitStep16bcSummary(false, if (macRestoreFailed) "CANCELLED_AND_MAC_RESTORE_FAILED" else "CANCELLED")
                throw ce
            } catch (e: Step16bcFailFastException) {
                val partial = buildResult("Step 16b+16c FAIL (${e.stage})", true, "${e.stage}: ${e.detail}")
                emitBoth(LogLevel.ERROR, "Step 16b+16c FAIL at ${e.stage}: ${e.detail}", Mt7601uWpa2Connector.REPLUG_AND_RELOAD_MESSAGE)
                emitStep16bcSummary(false, e.errorCode)
                return DhcpPingOutcome.FailFastError(
                    stage = e.stage,
                    detail = e.detail,
                    restoreFailed = macRestoreFailed || e.restoreFailed,
                    macSysCtrlFinal = if (macSysCtrlFinal == -1) null else macSysCtrlFinal,
                    partialResult = partial,
                )
            } catch (e: Exception) {
                val detail = e.message ?: e::class.java.simpleName
                val partial = buildResult("Step 16b+16c FAIL ($currentStage)", true, "$currentStage: $detail")
                emitBoth(LogLevel.ERROR, "Step 16b+16c exception at $currentStage: $detail", Mt7601uWpa2Connector.REPLUG_AND_RELOAD_MESSAGE)
                emitStep16bcSummary(false, if (macRestoreFailed) "MAC_RESTORE_FAILED" else "EXCEPTION")
                return DhcpPingOutcome.FailFastError(
                    stage = currentStage,
                    detail = detail,
                    restoreFailed = macRestoreFailed,
                    macSysCtrlFinal = if (macSysCtrlFinal == -1) null else macSysCtrlFinal,
                    partialResult = partial,
                )
            } finally {
                zeroSensitiveBuffers()
                if (connection != null && claimedInterface != null) {
                    runCatching { connection?.releaseInterface(claimedInterface) }
                }
                if (connection != null) {
                    runCatching { connection?.close() }
                }
            }
        }

        private fun validateAndOpenUsb(): DhcpPingOutcome? {
            if (passphrase.length !in 8..63) {
                val err = "WPA2 passphrase must be 8..63 ASCII chars (got len=${passphrase.length})"
                emitStep16bcSummary(false, "INVALID_PASSPHRASE_LEN")
                return DhcpPingOutcome.FailFastError(
                    stage = "PASSPHRASE",
                    detail = err,
                    partialResult = buildResult("Step 16b+16c FAIL (PASSPHRASE)", true, err),
                )
            }
            if (trimmedTargetSsid.isEmpty()) {
                val err = "Target SSID is empty"
                emitStep16bcSummary(false, "EMPTY_TARGET_SSID")
                return DhcpPingOutcome.FailFastError(
                    stage = "TARGET_SSID",
                    detail = err,
                    partialResult = buildResult("Step 16b+16c FAIL (EMPTY_TARGET_SSID)", true, err),
                )
            }
            if (device.interfaceCount == 0) {
                emitStep16bcSummary(false, "NO_USB_INTERFACE")
                return DhcpPingOutcome.FailFastError("USB_INTERFACE", "148F:7601 reports 0 USB interfaces")
            }

            val intf0 = device.getInterface(0)
            val rx = findPktRxInEndpoint(intf0)
            val cmdIn = findCmdRespInEndpoint(intf0)
            val bulkOuts = Mt7601uActiveScanner.resolveBulkOutEndpoints(intf0)
            val cmdOut = bulkOuts.getOrNull(0)
            val txMgmt = bulkOuts.getOrNull(Mt7601uActiveScanner.MT_EP_OUT_AC_VO_IDX)

            if (rx == null || cmdIn == null || bulkOuts.size < 5 || cmdOut == null || txMgmt == null) {
                emitStep16bcSummary(false, "MISSING_ENDPOINTS")
                return DhcpPingOutcome.FailFastError("ENDPOINTS", "Missing USB endpoints on if0")
            }
            if (cmdOut.address != Mt7601uActiveScanner.MT_EP_OUT_INBAND_CMD) {
                emitStep16bcSummary(false, "EP_ORDER_MISMATCH")
                return DhcpPingOutcome.FailFastError("EP_ORDER", "Unexpected out_eps[0]=0x%02X".format(cmdOut.address))
            }

            epRx = rx
            epCmdIn = cmdIn
            epCmdOut = cmdOut
            epTxMgmt = txMgmt

            emitBoth(
                LogLevel.STEP,
                "Step 16b+16c.1: DHCP Lease + ARP + ICMP Ping on \"$trimmedTargetSsid\" (xid=$xidHex)",
                "Encrypted ToDS Data (WIV=0, flags=0) | Hard TX cap=$MAX_TOTAL_DATA_TX_FRAMES frames | Max 3 pings/target (32B) | No keys/PN logged",
            )

            val conn = manager.openDevice(device)
            if (conn == null) {
                emitStep16bcSummary(false, "OPEN_DEVICE_NULL")
                return DhcpPingOutcome.FailFastError("OPEN_DEVICE", "openDevice() returned null")
            }
            connection = conn
            if (!conn.claimInterface(intf0, true)) {
                emitStep16bcSummary(false, "CLAIM_INTERFACE_FALSE")
                return DhcpPingOutcome.FailFastError("CLAIM_INTERFACE", "claimInterface(0, force=true) returned false")
            }
            claimedInterface = intf0
            stepConn = conn

            val (comReg0, comReg0Raw) = readRegisterWithRaw(conn, "MT_MCU_COM_REG0", Mt7601uProtocol.MT_MCU_COM_REG0, fullLog)
            if (comReg0 != 1) {
                val regHex = Mt7601uProtocol.formatU32Hex(comReg0)
                emitBoth(LogLevel.WARN, "MT_MCU_COM_REG0 => $regHex (!= 1)", comReg0Raw)
                emitStep16bcSummary(false, "COM_REG0=$regHex")
                return DhcpPingOutcome.FirmwareNotRunning(comReg0)
            }

            bbpR0 = readBbpSerialFailFast(conn, 0, "Step 16b+16c pre-check BBP R0", fullLog).first
            if (!Mt7601uBbpInitializer.isBbpVersionReady(bbpR0)) {
                throw Step16bcFailFastException("BBP_R0", "BBP R0=0x%02X not ready (run Steps 7-8 first)".format(bbpR0), "BBP_R0_NOT_READY")
            }

            val urbReadLen = if (Build.VERSION.SDK_INT >= 28) Mt7601uPassiveScanner.MT_RX_URB_SIZE else 16384
            rxBuffer = ByteArray(urbReadLen)
            drainEp85(conn, epCmdIn, fullLog)
            drainEp84(conn, epRx, rxBuffer, fullLog)

            prepareAndSaveRegisters()
            return null
        }

        private fun prepareAndSaveRegisters() {
            currentStage = "eeprom_tx_power_check"
            val resolvedEeprom = if (eepromBytes != null && eepromBytes.size >= Mt7601uEepromReader.MT7601U_EEPROM_SIZE) {
                eepromBytes
            } else {
                readFull256EepromFromEfuse(stepConn, fullLog)
            }
            eeCalParams = Mt7601uCalibrator.parseCalibrationEeprom(resolvedEeprom)

            val origAlcCfg0 = readRegisterWithRaw(stepConn, "MT_TX_ALC_CFG_0 (save)", Mt7601uActiveScanner.MT_TX_ALC_CFG_0, fullLog).first
            val txPowerOutcome = Mt7601uActiveScanner.validateAndComputeTxPower(resolvedEeprom, origAlcCfg0)
            txPowerCfg = txPowerOutcome.config ?: throw Step16bcFailFastException(
                "EEPROM_TX_POWER",
                txPowerOutcome.errorReason ?: "Invalid EEPROM TX power",
                "EEPROM_TX_POWER_INVALID",
            )

            savedTxAlcCfg0 = origAlcCfg0
            savedTxPwrCfg0to4 = IntArray(5) { idx ->
                readRegisterWithRaw(stepConn, "MT_TX_PWR_CFG_$idx (save)", Mt7601uActiveScanner.MT_TX_PWR_CFG_0 + idx * 4, fullLog).first
            }
            savedTxPwrCfg7 = readRegisterWithRaw(stepConn, "MT_TX_PWR_CFG_7 (save)", Mt7601uActiveScanner.MT_TX_PWR_CFG_7, fullLog).first
            savedTxPwrCfg9 = readRegisterWithRaw(stepConn, "MT_TX_PWR_CFG_9 (save)", Mt7601uActiveScanner.MT_TX_PWR_CFG_9, fullLog).first
            savedRxFilter = readRegisterWithRaw(stepConn, "MT_RX_FILTR_CFG (save)", Mt7601uPassiveScanner.MT_RX_FILTR_CFG, fullLog).first
            savedAutoRspCfg = readRegisterWithRaw(stepConn, "MT_AUTO_RSP_CFG (save)", Mt7601uWpa2Authenticator.MT_AUTO_RSP_CFG, fullLog).first
            savedBssidDw0 = readRegisterWithRaw(stepConn, "MT_MAC_BSSID_DW0 (save)", Mt7601uWpa2Authenticator.MT_MAC_BSSID_DW0, fullLog).first
            savedBssidDw1 = readRegisterWithRaw(stepConn, "MT_MAC_BSSID_DW1 (save)", Mt7601uWpa2Authenticator.MT_MAC_BSSID_DW1, fullLog).first
            savedBkoffSlotCfg = readRegisterWithRaw(stepConn, "MT_BKOFF_SLOT_CFG (save)", Mt7601uWpa2Authenticator.MT_BKOFF_SLOT_CFG, fullLog).first
            savedLegacyBasicRate = readRegisterWithRaw(stepConn, "MT_LEGACY_BASIC_RATE (save)", Mt7601uWpa2Authenticator.MT_LEGACY_BASIC_RATE, fullLog).first
            savedHtFbkCfg0 = readRegisterWithRaw(stepConn, "MT_HT_FBK_CFG0 (save)", Mt7601uWpa2Authenticator.MT_HT_FBK_CFG0, fullLog).first
            savedHtFbkCfg1 = readRegisterWithRaw(stepConn, "MT_HT_FBK_CFG1 (save)", Mt7601uWpa2Authenticator.MT_HT_FBK_CFG1, fullLog).first
            savedLgFbkCfg0 = readRegisterWithRaw(stepConn, "MT_LG_FBK_CFG0 (save)", Mt7601uWpa2Authenticator.MT_LG_FBK_CFG0, fullLog).first
            savedLgFbkCfg1 = readRegisterWithRaw(stepConn, "MT_LG_FBK_CFG1 (save)", Mt7601uWpa2Authenticator.MT_LG_FBK_CFG1, fullLog).first
            savedWcidDrop0 = readRegisterWithRaw(stepConn, "MT_WCID_DROP(1) (save)", Mt7601uWpa2Authenticator.MT_WCID_DROP_0, fullLog).first
            savedWcid1AddrDw0 = readRegisterWithRaw(stepConn, "MT_WCID_ADDR(1)[0] (save)", Mt7601uWpa2Authenticator.MT_WCID_1_ADDR_DW0, fullLog).first
            savedWcid1AddrDw1 = readRegisterWithRaw(stepConn, "MT_WCID_ADDR(1)[1] (save)", Mt7601uWpa2Authenticator.MT_WCID_1_ADDR_DW1, fullLog).first
            savedWcid1Attr = readRegisterWithRaw(stepConn, "MT_WCID_ATTR(1) (save)", Mt7601uWpa2Connector.wcidAttrAddr(Mt7601uWpa2Connector.STA_WCID), fullLog).first
            savedWcid126Attr = readRegisterWithRaw(stepConn, "MT_WCID_ATTR(126) (save)", Mt7601uWpa2Connector.wcidAttrAddr(Mt7601uWpa2Connector.GROUP_WCID_0), fullLog).first
            savedSkeyMode0 = readRegisterWithRaw(stepConn, "MT_SKEY_MODE(0) (save)", Mt7601uWpa2Connector.skeyModeAddr(Mt7601uWpa2Connector.VIF_IDX_0), fullLog).first
            agcSave = readBbpSerialFailFast(stepConn, 66, "mt7601u_agc_save (BBP R66)", fullLog).first
        }

        private suspend fun executeWithClaimedDevice(): DhcpPingOutcome {
            var earlyOutcome: DhcpPingOutcome? = null
            try {
                val (targetAp, staRsnIe) = discoverTargetAp()
                configureStationAndAssociate(targetAp, staRsnIe)
                val ptk = completeFourWayHandshakeAndInstallKeys(targetAp, staRsnIe)
                waitOptionalGroupM1(targetAp, ptk)

                val offer = runDhcpDiscoverAndOffer(targetAp, ptk)
                if (offer == null) {
                    emitStep16bcSummary(false, "NO_DHCP_OFFER")
                    earlyOutcome = DhcpPingOutcome.Completed(buildResult("Step 16b: no DHCP Offer (stopped)", false, null))
                    return earlyOutcome
                }

                val readyFor16c = runDhcpRequestAndAck(targetAp, ptk, offer)
                if (!readyFor16c) {
                    val code = when {
                        dhcpNakReceived -> "DHCP_NAK"
                        !dhcpAcked -> "NO_DHCP_ACK"
                        else -> "MISSING_LEASE_OR_ROUTER_IP"
                    }
                    val headline = when {
                        dhcpNakReceived -> "Step 16b: DHCP NAK received (stopped)"
                        !dhcpAcked -> "Step 16b: no DHCP ACK (stopped)"
                        else -> "Step 16b ACK OK ($leasedIpStr) · Missing router IP for 16c"
                    }
                    emitStep16bcSummary(false, code)
                    earlyOutcome = DhcpPingOutcome.Completed(buildResult(headline, false, null))
                    return earlyOutcome
                }

                val validLeasedIp = leasedIpBytes!!
                val validRouterIp = routerIpBytes!!
                val learnedRouterMac = runRouterArp(targetAp, ptk, validLeasedIp, validRouterIp)
                if (learnedRouterMac == null) {
                    emitStep16bcSummary(false, "NO_ROUTER_ARP_REPLY")
                    earlyOutcome = DhcpPingOutcome.Completed(buildResult("Step 16b ACK ($leasedIpStr) · Router ARP no reply", false, null))
                    return earlyOutcome
                }

                runRouterAndPublicPings(targetAp, ptk, validLeasedIp, validRouterIp, learnedRouterMac)
            } finally {
                performHardwareFinallyCleanup()
            }

            if (macRestoreFailed) {
                val err = "MT_MAC_SYS_CTRL restore verification failed"
                val partial = buildResult("Step 16b+16c FAIL (MAC_SYS_CTRL_RESTORE)", true, err)
                emitStep16bcSummary(false, "MAC_SYS_CTRL_RESTORE_FAILED")
                return DhcpPingOutcome.FailFastError(
                    stage = "MAC_SYS_CTRL_RESTORE",
                    detail = err,
                    restoreFailed = true,
                    macSysCtrlFinal = if (macSysCtrlFinal == -1) null else macSysCtrlFinal,
                    partialResult = partial,
                )
            }

            earlyOutcome?.let { return it }

            val ap = foundAp!!
            val headline = "ACK ${leasedIpStr ?: "N/A"} | Router $routerPingReplies/$routerPingSent | 8.8.8.8 $publicPingReplies/$publicPingSent: ${ap.ssid} (${elapsedMs()}ms)"
            emitStep16bcSummary(true, "NONE")
            return DhcpPingOutcome.Completed(buildResult(headline, false, null))
        }

        private suspend fun discoverTargetAp(): Pair<Mt7601uWpa2Frames.Wpa2ApCandidate, ByteArray> {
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
            for (ch in Mt7601uWpa2Connector.SCAN_CHANNELS) {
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

                val chDeadline = minOf(System.currentTimeMillis() + Mt7601uWpa2Connector.DISCOVERY_DWELL_MS, deadlineMs)
                while (System.currentTimeMillis() < chDeadline) {
                    currentCoroutineContext().ensureActive()
                    val rem = (chDeadline - System.currentTimeMillis()).toInt().coerceIn(10, Mt7601uWpa2Connector.EP84_READ_TIMEOUT_MS)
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
                throw Step16bcFailFastException(
                    "AP_NOT_FOUND",
                    "Target AP SSID \"$trimmedTargetSsid\" not found on ch ${Mt7601uWpa2Connector.SCAN_CHANNELS.joinToString(",")}; seen (${seenList.size}): $inlineSeen",
                    "AP_NOT_FOUND",
                )
            }
            foundAp = targetAp

            val rsn = targetAp.rsnInfo ?: throw Step16bcFailFastException(
                "RSN_CHECK",
                "AP \"${targetAp.ssid}\" lacks Tag 48 RSN IE",
                "RSN_MISSING",
            )
            if (!rsn.isValidWpa2PskCcmp) {
                throw Step16bcFailFastException(
                    "RSN_CHECK",
                    "AP RSN IE unsupported (${rsn.validationError ?: rsn.summaryText})",
                    "RSN_UNSUPPORTED",
                )
            }

            emitBoth(
                LogLevel.SUCCESS,
                "Step 16b+16c.2: Found \"${targetAp.ssid}\" BSSID=${targetAp.bssidString} ch=${targetAp.channel} RSSI=${targetAp.rssiDbm}dBm",
                null,
            )

            currentStage = "derive_pmk"
            pmkBytes = Mt7601uWpa2Crypto.pmk(passphrase, targetAp.ssidRawBytes)
            val staRsnIe = Mt7601uWpa2Frames.buildStaRsnIe(
                groupCipherType = rsn.groupCipherType ?: Mt7601uWpa2Frames.CIPHER_CCMP,
            )
            return targetAp to staRsnIe
        }

        private suspend fun configureStationAndAssociate(
            targetAp: Mt7601uWpa2Frames.Wpa2ApCandidate,
            staRsnIe: ByteArray,
        ) {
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

            writeReg32FailFast(stepConn, "MT_WCID_ATTR(1) (plaintext)", Mt7601uWpa2Connector.wcidAttrAddr(Mt7601uWpa2Connector.STA_WCID), 0x00000000, fullLog)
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
            txRxStarted = true
            waitWpdmaIdle(stepConn, "sta-enable-txrx", 50, fullLog)

            performOpenAuth(targetAp)
            performRsnAssoc(targetAp, staRsnIe)
        }

        private suspend fun performOpenAuth(targetAp: Mt7601uWpa2Frames.Wpa2ApCandidate) {
            currentStage = "auth"
            val authMpdu = Mt7601uMgmtFrames.buildAuthRequestMpdu(targetAp.bssidBytes, txPowerCfg.chipMac)
            for (attempt in 1..Mt7601uWpa2Connector.MAX_AUTH_TRIES) {
                currentCoroutineContext().ensureActive()
                checkBudget("auth_try_$attempt")
                val authPkt = Mt7601uMgmtFrames.buildTxPacketWithAck(
                    mpdu = authMpdu,
                    wcid = Mt7601uWpa2Connector.STA_WCID,
                    pktId = attempt,
                )
                val txRet = stepConn.bulkTransfer(epTxMgmt, authPkt, authPkt.size, Mt7601uWpa2Connector.TX_BULK_TIMEOUT_MS)
                if (txRet != authPkt.size) {
                    throw Step16bcFailFastException("TX_AUTH", "bulkTransfer OUT returned $txRet", "TX_AUTH_ERR")
                }
                val waitEnd = minOf(System.currentTimeMillis() + Mt7601uWpa2Connector.AUTH_WAIT_MS, deadlineMs)
                while (System.currentTimeMillis() < waitEnd) {
                    currentCoroutineContext().ensureActive()
                    val rem = (waitEnd - System.currentTimeMillis()).toInt().coerceIn(10, Mt7601uWpa2Connector.EP84_READ_TIMEOUT_MS)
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
                throw Step16bcFailFastException(
                    if (authStatusCode == null) "AUTH_TIMEOUT" else "AUTH_REJECTED",
                    if (authStatusCode == null) "No Auth Response" else "Auth rejected status=$authStatusCode",
                    if (authStatusCode == null) "AUTH_TIMEOUT" else "AUTH_REJECTED_$authStatusCode",
                )
            }
        }

        private suspend fun performRsnAssoc(
            targetAp: Mt7601uWpa2Frames.Wpa2ApCandidate,
            staRsnIe: ByteArray,
        ) {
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
            for (attempt in 1..Mt7601uWpa2Connector.MAX_ASSOC_TRIES) {
                currentCoroutineContext().ensureActive()
                checkBudget("assoc_try_$attempt")
                val assocPkt = Mt7601uMgmtFrames.buildTxPacketWithAck(
                    mpdu = assocMpdu,
                    wcid = Mt7601uWpa2Connector.STA_WCID,
                    pktId = 3 + attempt,
                )
                val txRet = stepConn.bulkTransfer(epTxMgmt, assocPkt, assocPkt.size, Mt7601uWpa2Connector.TX_BULK_TIMEOUT_MS)
                if (txRet != assocPkt.size) {
                    throw Step16bcFailFastException("TX_ASSOC", "bulkTransfer OUT returned $txRet", "TX_ASSOC_ERR")
                }
                val waitEnd = minOf(System.currentTimeMillis() + Mt7601uWpa2Connector.ASSOC_WAIT_MS, deadlineMs)
                while (System.currentTimeMillis() < waitEnd) {
                    currentCoroutineContext().ensureActive()
                    val rem = (waitEnd - System.currentTimeMillis()).toInt().coerceIn(10, Mt7601uWpa2Connector.EP84_READ_TIMEOUT_MS)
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
                throw Step16bcFailFastException(
                    if (assocStatusCode == null) "ASSOC_TIMEOUT" else "ASSOC_REJECTED",
                    if (assocStatusCode == null) "No Assoc Response" else "Assoc rejected status=$assocStatusCode",
                    if (assocStatusCode == null) "ASSOC_TIMEOUT" else "ASSOC_REJECTED_$assocStatusCode",
                )
            }
            associated = true
        }

        private suspend fun completeFourWayHandshakeAndInstallKeys(
            targetAp: Mt7601uWpa2Frames.Wpa2ApCandidate,
            staRsnIe: ByteArray,
        ): Wpa2Ptk {
            val m1 = awaitEapolM1(targetAp)
            val ptk = derivePtkAndSendM2ForM3(targetAp, staRsnIe, m1)
            val m3 = m3Parsed ?: throw Step16bcFailFastException("M3_TIMEOUT", "EAPOL M3 timed out", "M3_TIMEOUT")
            if (!Mt7601uWpa2Frames.verifyEapolM3Mic(ptk.kck, m3)) {
                throw Step16bcFailFastException("M3_MIC_FAIL", "M3 MIC verification failed", "M3_MIC_FAIL")
            }
            m3MicOk = true

            val gtkFromM3 = Mt7601uWpa2CompleteFrames.extractGtkFromEncryptedKeyData(ptk.kek, m3)
                ?: throw Step16bcFailFastException("GTK_UNWRAP_FAIL", "Failed to AES-unwrap or locate GTK KDE in M3 KeyData", "GTK_UNWRAP_FAIL")
            extractedGtk = gtkFromM3
            val m3GtkCipher = if (gtkFromM3.gtkBytes.size == 32) Mt7601uWpa2Connector.MT_CIPHER_TKIP else Mt7601uWpa2Connector.MT_CIPHER_AES_CCMP
            gtkCipherLabel = if (m3GtkCipher == Mt7601uWpa2Connector.MT_CIPHER_TKIP) "TKIP" else "CCMP"

            sendEapolM4AndWaitAck(targetAp, m3, ptk)

            currentStage = "install_hw_keys"
            checkBudget(currentStage)

            installWcidKey(
                connection = stepConn,
                wcid = Mt7601uWpa2Connector.STA_WCID,
                keyBytes = ptk.tk,
                keyIdx = 0,
                cipher = Mt7601uWpa2Connector.MT_CIPHER_AES_CCMP,
                pairwise = true,
                fullLog = fullLog,
            )
            ptkInstalled = true

            installGroupKey(
                connection = stepConn,
                vifIdx = Mt7601uWpa2Connector.VIF_IDX_0,
                groupWcid = Mt7601uWpa2Connector.GROUP_WCID_0,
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
                "Step 16b+16c.3: Auth=${authStatusCode} Assoc=${assocStatusCode}(AID=$assocAid) M3=OK M4=ACK PTK+GTK installed",
                null,
            )
            return ptk
        }

        private suspend fun awaitEapolM1(targetAp: Mt7601uWpa2Frames.Wpa2ApCandidate): Mt7601uWpa2Frames.ParsedEapolKey {
            currentStage = "eapol_m1"
            if (m1Parsed == null) {
                val m1WaitEnd = minOf(System.currentTimeMillis() + Mt7601uWpa2Connector.M1_WAIT_MS, deadlineMs)
                while (System.currentTimeMillis() < m1WaitEnd && m1Parsed == null) {
                    currentCoroutineContext().ensureActive()
                    val rem = (m1WaitEnd - System.currentTimeMillis()).toInt().coerceIn(10, Mt7601uWpa2Connector.EP84_READ_TIMEOUT_MS)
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
                            throw Step16bcFailFastException("DEAUTH_BEFORE_M1", "Deauth reason=${parsed.mgmtDeauthReason}", "DEAUTH_${parsed.mgmtDeauthReason}")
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
            return m1Parsed ?: throw Step16bcFailFastException("M1_TIMEOUT", "EAPOL M1 timed out", "M1_TIMEOUT")
        }

        private suspend fun derivePtkAndSendM2ForM3(
            targetAp: Mt7601uWpa2Frames.Wpa2ApCandidate,
            staRsnIe: ByteArray,
            m1: Mt7601uWpa2Frames.ParsedEapolKey,
        ): Wpa2Ptk {
            currentStage = "tx_m2_rx_m3"
            checkBudget(currentStage)
            val pmk = pmkBytes ?: throw Step16bcFailFastException("PMK_MISSING", "PMK missing", "PMK_MISSING")
            val snonce = ByteArray(Mt7601uWpa2Frames.EAPOL_KEY_NONCE_LEN).also { rng.nextBytes(it) }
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
                val m3OverallDeadline = minOf(System.currentTimeMillis() + Mt7601uWpa2Connector.M3_WAIT_MAX_MS + 600L, deadlineMs)
                for (attempt in 1..Mt7601uWpa2Connector.MAX_M2_TRIES) {
                    currentCoroutineContext().ensureActive()
                    checkBudget("m2_try_$attempt")
                    val pktId = 6 + attempt
                    val m2Pkt = Mt7601uMgmtFrames.buildTxPacketWithAck(
                        mpdu = m2Mpdu,
                        hdrLen = 24,
                        rateCtl = 0x0000,
                        ackCtl = Mt7601uActiveScanner.MT_TXWI_ACK_CTL_REQ or Mt7601uActiveScanner.MT_TXWI_ACK_CTL_NSEQ,
                        wcid = Mt7601uWpa2Connector.STA_WCID,
                        pktId = pktId,
                        wiv = true,
                        qsel = Mt7601uActiveScanner.MT_QSEL_EDCA,
                    )
                    try {
                        val txRet = stepConn.bulkTransfer(epTxMgmt, m2Pkt, m2Pkt.size, Mt7601uWpa2Connector.TX_BULK_TIMEOUT_MS)
                        if (txRet != m2Pkt.size) {
                            throw Step16bcFailFastException("TX_M2", "bulkTransfer OUT returned $txRet", "TX_M2_ERR")
                        }
                    } finally {
                        m2Pkt.fill(0)
                    }

                    val perTryWaitEnd = if (attempt < Mt7601uWpa2Connector.MAX_M2_TRIES) {
                        minOf(System.currentTimeMillis() + Mt7601uWpa2Connector.M2_RETRY_GAP_MS, m3OverallDeadline, deadlineMs)
                    } else {
                        minOf(System.currentTimeMillis() + Mt7601uWpa2Connector.M3_WAIT_MAX_MS, deadlineMs)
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
                        if (pollEapolM3Step(targetAp, perTryWaitEnd)) {
                            m2Acked = true
                            break
                        }
                    }
                    if (!txAckChecked) {
                        val stats = drainTxStatFifo(stepConn, "m2#$attempt")
                        if (stats.any { it.pktId == pktId && it.success }) m2Acked = true
                    }
                    if (m3Parsed != null) break
                    if (m2Acked) {
                        val m3ExtraEnd = minOf(
                            System.currentTimeMillis() + (Mt7601uWpa2Connector.M3_WAIT_MAX_MS - Mt7601uWpa2Connector.M2_RETRY_GAP_MS),
                            deadlineMs,
                        )
                        while (System.currentTimeMillis() < m3ExtraEnd && m3Parsed == null) {
                            currentCoroutineContext().ensureActive()
                            if (pollEapolM3Step(targetAp, m3ExtraEnd)) break
                        }
                        break
                    }
                }
            } finally {
                m2Mpdu.fill(0)
            }
            return ptk
        }

        private suspend fun pollEapolM3Step(
            targetAp: Mt7601uWpa2Frames.Wpa2ApCandidate,
            waitEndMs: Long,
        ): Boolean {
            val rem = (waitEndMs - System.currentTimeMillis()).toInt().coerceIn(10, Mt7601uWpa2Connector.EP84_READ_TIMEOUT_MS)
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
                    throw Step16bcFailFastException("DEAUTH_BEFORE_M3", "Deauth reason=${parsed.mgmtDeauthReason}", "DEAUTH_${parsed.mgmtDeauthReason}")
                }
                if (parsed.eapolM3 != null) {
                    m3Parsed = parsed.eapolM3
                    return true
                }
            } else if (ret < 0) {
                delay(2L)
            }
            return false
        }

        private suspend fun sendEapolM4AndWaitAck(
            targetAp: Mt7601uWpa2Frames.Wpa2ApCandidate,
            m3: Mt7601uWpa2Frames.ParsedEapolKey,
            ptk: Wpa2Ptk,
        ) {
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
                for (attempt in 1..Mt7601uWpa2Connector.MAX_M4_TRIES) {
                    currentCoroutineContext().ensureActive()
                    checkBudget("m4_try_$attempt")
                    val pktId = 10
                    val m4Pkt = Mt7601uMgmtFrames.buildTxPacketWithAck(
                        mpdu = m4Mpdu,
                        hdrLen = 24,
                        rateCtl = 0x0000,
                        ackCtl = Mt7601uActiveScanner.MT_TXWI_ACK_CTL_REQ or Mt7601uActiveScanner.MT_TXWI_ACK_CTL_NSEQ,
                        wcid = Mt7601uWpa2Connector.STA_WCID,
                        pktId = pktId,
                        wiv = true,
                        qsel = Mt7601uActiveScanner.MT_QSEL_EDCA,
                    )
                    try {
                        val txRet = stepConn.bulkTransfer(epTxMgmt, m4Pkt, m4Pkt.size, Mt7601uWpa2Connector.TX_BULK_TIMEOUT_MS)
                        if (txRet != m4Pkt.size) {
                            throw Step16bcFailFastException("TX_M4", "bulkTransfer OUT returned $txRet", "TX_M4_ERR")
                        }
                        m4Sent = true
                    } finally {
                        m4Pkt.fill(0)
                    }

                    val ackWaitEnd = minOf(System.currentTimeMillis() + Mt7601uWpa2Connector.M4_ACK_WAIT_MS, deadlineMs)
                    while (System.currentTimeMillis() < ackWaitEnd && !m4Acked) {
                        currentCoroutineContext().ensureActive()
                        delay(12L)
                        val stats = drainTxStatFifo(stepConn, "m4#$attempt")
                        val m4Stat = stats.firstOrNull { it.pktId == pktId }
                        if (m4Stat != null) {
                            if (m4Stat.success) m4Acked = true else break
                        }
                    }
                    if (m4Acked) break
                }
            } finally {
                m4Mpdu.fill(0)
            }

            if (!m4Acked) {
                throw Step16bcFailFastException("M4_NO_ACK", "EAPOL M4 was not ACKed in MT_TX_STAT_FIFO", "M4_NO_ACK")
            }
        }

        private suspend fun waitOptionalGroupM1(
            targetAp: Mt7601uWpa2Frames.Wpa2ApCandidate,
            ptk: Wpa2Ptk,
        ) {
            currentStage = "group_m1_optional"
            val groupWaitEnd = minOf(System.currentTimeMillis() + Mt7601uWpa2Connector.GROUP_M1_WAIT_MS, deadlineMs)
            while (System.currentTimeMillis() < groupWaitEnd && !groupM1Received) {
                currentCoroutineContext().ensureActive()
                val rem = (groupWaitEnd - System.currentTimeMillis()).toInt().coerceIn(10, Mt7601uWpa2Connector.EP84_READ_TIMEOUT_MS)
                val ret = stepConn.bulkTransfer(epRx, rxBuffer, rxBuffer.size, rem)
                if (ret > 0) {
                    val rxOutcome = Mt7601uDhcpPingFrames.parsePostM4DhcpPingRxBuffer(
                        buffer = rxBuffer,
                        length = ret,
                        chipMac = txPowerCfg.chipMac,
                        apBssid = targetAp.bssidBytes,
                        expectedXid = xid,
                        wantGroupM1 = true,
                    )
                    if (rxOutcome.mgmtDeauthReason != null) {
                        rxOutcome.groupM1?.zeroSensitive()
                        throw Step16bcFailFastException("DEAUTH_POST_M4", "AP sent Deauth/Disassoc reason=${rxOutcome.mgmtDeauthReason}", "DEAUTH_${rxOutcome.mgmtDeauthReason}")
                    }
                    processGroupM1IfPresent(targetAp, ptk, rxOutcome.groupM1, "group_m2")
                } else if (ret < 0) {
                    delay(2L)
                }
            }
        }

        private suspend fun processGroupM1IfPresent(
            targetAp: Mt7601uWpa2Frames.Wpa2ApCandidate,
            ptk: Wpa2Ptk,
            gm1: Mt7601uWpa2Frames.ParsedEapolKey?,
            txStatTag: String,
        ) {
            if (gm1 == null) return
            if (!groupM1Received) {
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
                    },
                    emitBoth = emitBoth,
                    fullLog = fullLog,
                    drainTxStat = { drainTxStatFifo(stepConn, txStatTag) },
                )
                groupM1Received = true
                groupM2Sent = true
            } else {
                gm1.zeroSensitive()
            }
        }

        private suspend fun runDhcpDiscoverAndOffer(
            targetAp: Mt7601uWpa2Frames.Wpa2ApCandidate,
            ptk: Wpa2Ptk,
        ): Mt7601uDhcpFrames.DhcpOfferMatch? {
            currentStage = "dhcp_discover_offer"
            val discoverMpdu = Mt7601uDhcpFrames.buildProtectedDhcpDiscoverMpdu(
                apBssid = targetAp.bssidBytes,
                chipMac = txPowerCfg.chipMac,
                xid = xid,
            )
            for (attempt in 1..MAX_DISCOVER_TRIES) {
                currentCoroutineContext().ensureActive()
                checkBudget("dhcp_discover_$attempt")
                if (!hasTxDataBudget()) {
                    emitBoth(LogLevel.WARN, "Step 16b: TX cap ($MAX_TOTAL_DATA_TX_FRAMES) reached before Discover #$attempt", null)
                    break
                }
                sendProtectedDataFrame(discoverMpdu, "TX_DHCP_DISCOVER", "TX_DHCP_DISCOVER_ERR")
                discoverSentCount = attempt
                emitBoth(
                    LogLevel.TX,
                    "Step 16b.1: DHCP DISCOVER #$attempt/$MAX_DISCOVER_TRIES sent (TX $txDataFramesSent/$MAX_TOTAL_DATA_TX_FRAMES, xid=$xidHex, flags=0)",
                    null,
                )

                val waitEnd = minOf(System.currentTimeMillis() + DHCP_WAIT_MS, deadlineMs)
                while (System.currentTimeMillis() < waitEnd && matchedOffer == null) {
                    currentCoroutineContext().ensureActive()
                    val rxOutcome = pollProtectedRx(
                        waitEndMs = waitEnd,
                        targetAp = targetAp,
                        ptk = ptk,
                        stageTag = "Discover#$attempt",
                        deauthStage = "DEAUTH_DURING_DISCOVER",
                        wantDhcpOffer = true,
                    )
                    val offer = rxOutcome?.dhcpOffer
                    if (offer != null) {
                        matchedOffer = offer
                        emitBoth(
                            LogLevel.RX,
                            "Step 16b.1: DHCP OFFER received | offered=${offer.offeredIp} | serverId=${offer.serverId ?: "N/A"}",
                            null,
                        )
                        break
                    }
                }
                drainTxStatFifo(stepConn, "discover#$attempt")
                if (matchedOffer != null) break
            }

            val offer = matchedOffer
            val offeredIpBytes = offer?.offeredIp?.let { Mt7601uWpa2CompleteFrames.parseIpv4Address(it) }
                ?.takeIf { !Mt7601uWpa2CompleteFrames.isAllZeroIpv4(it) }
            if (offer == null || offeredIpBytes == null) {
                emitBoth(LogLevel.WARN, "Step 16b: No valid DHCP OFFER received -> stopping before Request/Ping", null)
                return null
            }

            val offerServerIdBytes = offer.serverId
                ?.let { Mt7601uWpa2CompleteFrames.parseIpv4Address(it) }
                ?.takeIf { !Mt7601uWpa2CompleteFrames.isAllZeroIpv4(it) }
            if (offerServerIdBytes != null) {
                serverIdBytes = offerServerIdBytes
                serverIdStr = offer.serverId
            }
            return offer
        }

        private suspend fun runDhcpRequestAndAck(
            targetAp: Mt7601uWpa2Frames.Wpa2ApCandidate,
            ptk: Wpa2Ptk,
            offer: Mt7601uDhcpFrames.DhcpOfferMatch,
        ): Boolean {
            currentStage = "dhcp_request_ack"
            val offeredIpBytes = Mt7601uWpa2CompleteFrames.parseIpv4Address(offer.offeredIp)!!
            val requestMpdu = Mt7601uDhcpPingFrames.buildProtectedDhcpRequestMpdu(
                apBssid = targetAp.bssidBytes,
                chipMac = txPowerCfg.chipMac,
                xid = xid,
                offeredIpBytes = offeredIpBytes,
                serverIdBytes = serverIdBytes,
            )

            var matchedReply: Mt7601uDhcpPingFrames.DhcpReplyMatch? = null
            for (attempt in 1..MAX_REQUEST_TRIES) {
                currentCoroutineContext().ensureActive()
                checkBudget("dhcp_request_$attempt")
                if (!hasTxDataBudget()) {
                    emitBoth(LogLevel.WARN, "Step 16b: TX cap ($MAX_TOTAL_DATA_TX_FRAMES) reached before Request #$attempt", null)
                    break
                }
                sendProtectedDataFrame(requestMpdu, "TX_DHCP_REQUEST", "TX_DHCP_REQ_ERR")
                requestSentCount = attempt
                emitBoth(
                    LogLevel.TX,
                    "Step 16b.2: DHCP REQUEST #$attempt/$MAX_REQUEST_TRIES sent (TX $txDataFramesSent/$MAX_TOTAL_DATA_TX_FRAMES, reqIP=${offer.offeredIp}, serverId=${offer.serverId ?: "none"}, flags=0)",
                    null,
                )

                val waitEnd = minOf(System.currentTimeMillis() + DHCP_WAIT_MS, deadlineMs)
                while (System.currentTimeMillis() < waitEnd && matchedReply == null) {
                    currentCoroutineContext().ensureActive()
                    val rxOutcome = pollProtectedRx(
                        waitEndMs = waitEnd,
                        targetAp = targetAp,
                        ptk = ptk,
                        stageTag = "Req#$attempt",
                        deauthStage = "DEAUTH_DURING_REQUEST",
                        wantDhcpAckOrNak = true,
                    )
                    val rep = rxOutcome?.dhcpAckOrNak
                    if (rep != null) {
                        matchedReply = rep
                        break
                    }
                }
                drainTxStatFifo(stepConn, "dhcp_req#$attempt")
                if (matchedReply != null) break
            }

            val dhcpReply = matchedReply
            if (dhcpReply == null) {
                emitBoth(LogLevel.WARN, "Step 16b: DHCP ACK not received ($requestSentCount/$MAX_REQUEST_TRIES requests) -> stopping before 16c", null)
                return false
            }

            if (dhcpReply.msgType == Mt7601uDhcpPingFrames.DHCP_MSG_NAK) {
                dhcpNakReceived = true
                dhcpAcked = false
                nakMessage = dhcpReply.nakMessage
                emitBoth(
                    LogLevel.WARN,
                    "Step 16b: DHCP NAK received${dhcpReply.nakMessage?.let { " (\"$it\")" } ?: ""} -> stopped cleanly before 16c",
                    null,
                )
                return false
            }

            dhcpAcked = true
            val resolvedLeasedIpStr = dhcpReply.leasedIp ?: offer.offeredIp
            val resolvedLeasedIpBytes = Mt7601uWpa2CompleteFrames.parseIpv4Address(resolvedLeasedIpStr)
                ?.takeIf { !Mt7601uWpa2CompleteFrames.isAllZeroIpv4(it) }
            leasedIpStr = resolvedLeasedIpStr
            leasedIpBytes = resolvedLeasedIpBytes

            val ackServerIdStr = dhcpReply.serverId ?: serverIdStr
            serverIdStr = ackServerIdStr
            serverIdBytes = ackServerIdStr?.let { Mt7601uWpa2CompleteFrames.parseIpv4Address(it) }
                ?.takeIf { !Mt7601uWpa2CompleteFrames.isAllZeroIpv4(it) }

            subnetMaskStr = dhcpReply.subnetMask ?: offer.subnetMask
            val ackRouters = dhcpReply.routers.ifEmpty { filterNonZeroIpv4List(offer.routers) }
            routerIpStr = ackRouters.firstOrNull()
            routerIpBytes = routerIpStr?.let { Mt7601uWpa2CompleteFrames.parseIpv4Address(it) }
                ?.takeIf { !Mt7601uWpa2CompleteFrames.isAllZeroIpv4(it) }

            val ackDns = dhcpReply.dnsServers.ifEmpty { filterNonZeroIpv4List(offer.dnsServers) }
            dnsServersStr = ackDns.takeIf { it.isNotEmpty() }?.joinToString(", ")
            leaseTimeSec = dhcpReply.leaseTimeSec ?: offer.leaseTimeSec

            emitBoth(
                LogLevel.SUCCESS,
                "Step 16b: DHCP ACK OK | IP=$leasedIpStr | Mask=${subnetMaskStr ?: "N/A"} | Router=${routerIpStr ?: "N/A"} | DNS=${dnsServersStr ?: "none"} | Lease=${leaseTimeSec?.let { "${it}s" } ?: "N/A"}",
                "ServerID=${serverIdStr ?: "N/A"} | xid=$xidHex | tries=$requestSentCount/$MAX_REQUEST_TRIES",
            )

            if (resolvedLeasedIpBytes == null || routerIpBytes == null) {
                emitBoth(LogLevel.WARN, "Step 16c: Missing leased IP or router IP in DHCP ACK -> skipping 16c", null)
                return false
            }
            return true
        }

        private suspend fun runRouterArp(
            targetAp: Mt7601uWpa2Frames.Wpa2ApCandidate,
            ptk: Wpa2Ptk,
            validLeasedIp: ByteArray,
            validRouterIp: ByteArray,
        ): ByteArray? {
            currentStage = "arp_router_mac"
            val arpMpdu = Mt7601uWpa2CompleteFrames.buildProtectedArpProbeMpdu(
                apBssid = targetAp.bssidBytes,
                chipMac = txPowerCfg.chipMac,
                targetIpBytes = validRouterIp,
                clientIpBytes = validLeasedIp,
            )

            var arpMatch: Mt7601uDhcpPingFrames.RouterArpReplyMatch? = null
            for (attempt in 1..MAX_ARP_TRIES) {
                currentCoroutineContext().ensureActive()
                checkBudget("router_arp_$attempt")
                if (!hasTxDataBudget()) {
                    emitBoth(LogLevel.WARN, "Step 16c.1: TX cap ($MAX_TOTAL_DATA_TX_FRAMES) reached before Router ARP #$attempt", null)
                    break
                }
                sendProtectedDataFrame(arpMpdu, "TX_ROUTER_ARP", "TX_ARP_ERR")
                routerArpSentCount = attempt
                emitBoth(
                    LogLevel.TX,
                    "Step 16c.1: Router ARP #$attempt/$MAX_ARP_TRIES sent (TX $txDataFramesSent/$MAX_TOTAL_DATA_TX_FRAMES, SPA=$leasedIpStr -> TPA=$routerIpStr)",
                    null,
                )

                val waitEnd = minOf(System.currentTimeMillis() + ARP_WAIT_MS, deadlineMs)
                while (System.currentTimeMillis() < waitEnd && arpMatch == null) {
                    currentCoroutineContext().ensureActive()
                    val rxOutcome = pollProtectedRx(
                        waitEndMs = waitEnd,
                        targetAp = targetAp,
                        ptk = ptk,
                        stageTag = "RouterARP#$attempt",
                        deauthStage = "DEAUTH_DURING_ARP",
                        wantRouterArpFromIp = validRouterIp,
                        clientLeasedIpBytes = validLeasedIp,
                    )
                    val rep = rxOutcome?.routerArpReply
                    if (rep != null) {
                        arpMatch = rep
                        break
                    }
                }
                drainTxStatFifo(stepConn, "router_arp#$attempt")
                if (arpMatch != null) break
            }

            if (arpMatch == null) {
                emitBoth(LogLevel.WARN, "Step 16c.1: No ARP reply from router $routerIpStr -> cannot send routed ICMP", null)
                return null
            }

            routerMacBytes = arpMatch.routerMac
            routerMacStr = arpMatch.routerMacString
            emitBoth(
                LogLevel.SUCCESS,
                "Step 16c.1: Learned Router MAC = ${arpMatch.routerMacString} (${if (arpMatch.isBroadcast) "broadcast" else "unicast"} ARP reply from ${arpMatch.senderIp})",
                null,
            )
            return arpMatch.routerMac
        }

        private suspend fun runRouterAndPublicPings(
            targetAp: Mt7601uWpa2Frames.Wpa2ApCandidate,
            ptk: Wpa2Ptk,
            validLeasedIp: ByteArray,
            validRouterIp: ByteArray,
            learnedRouterMac: ByteArray,
        ) {
            currentStage = "icmp_ping_router"
            val icmpIdRouter = (rng.nextInt() and 0xFFFF).let { if (it == 0) 0x16C2 else it }
            val routerStats = runIcmpPingBatch(
                targetAp = targetAp,
                ptk = ptk,
                validLeasedIp = validLeasedIp,
                learnedRouterMac = learnedRouterMac,
                dstIpBytes = validRouterIp,
                dstLabel = "router ${routerIpStr ?: "?"}",
                stepPrefix = "Step 16c.2",
                diagPrefix = "RouterPing",
                txErrStage = "TX_ICMP_ROUTER",
                txErrCode = "TX_ICMP_ROUTER_ERR",
                deauthStage = "DEAUTH_DURING_ROUTER_PING",
                icmpId = icmpIdRouter,
            )
            routerPingSent = routerStats.first
            routerPingReplies = routerStats.second.size
            routerPingRttsMs += routerStats.second
            emitBoth(
                if (routerPingReplies > 0) LogLevel.SUCCESS else LogLevel.WARN,
                "Step 16c.2: Router Ping $routerIpStr -> $routerPingReplies/$routerPingSent replies" +
                    if (routerPingRttsMs.isNotEmpty()) {
                        " | RTTs: ${routerPingRttsMs.joinToString(", ") { "${"%.1f".format(Locale.US, it)}ms" }}"
                    } else {
                        ""
                    },
                null,
            )

            currentStage = "icmp_ping_public"
            val icmpIdPublic = ((icmpIdRouter xor 0x5A5A) and 0xFFFF).let { if (it == 0) 0x16C3 else it }
            val publicStats = runIcmpPingBatch(
                targetAp = targetAp,
                ptk = ptk,
                validLeasedIp = validLeasedIp,
                learnedRouterMac = learnedRouterMac,
                dstIpBytes = Mt7601uDhcpPingFrames.PUBLIC_DNS_IPV4,
                dstLabel = "8.8.8.8 (via $routerMacStr)",
                stepPrefix = "Step 16c.3",
                diagPrefix = "PublicPing",
                txErrStage = "TX_ICMP_PUBLIC",
                txErrCode = "TX_ICMP_PUBLIC_ERR",
                deauthStage = "DEAUTH_DURING_PUBLIC_PING",
                icmpId = icmpIdPublic,
            )
            publicPingSent = publicStats.first
            publicPingReplies = publicStats.second.size
            publicPingRttsMs += publicStats.second
            if (publicPingReplies == 0) {
                publicPingStatusNote = "no reply (router may have no internet)"
                emitBoth(LogLevel.INFO, "Step 16c.3: Ping 8.8.8.8 -> 0/$publicPingSent ($publicPingStatusNote)", null)
            } else {
                publicPingStatusNote = "$publicPingReplies/$publicPingSent replies"
                emitBoth(
                    LogLevel.SUCCESS,
                    "Step 16c.3: Ping 8.8.8.8 -> $publicPingReplies/$publicPingSent replies | RTTs: ${publicPingRttsMs.joinToString(", ") { "${"%.1f".format(Locale.US, it)}ms" }}",
                    null,
                )
            }
        }

        private suspend fun runIcmpPingBatch(
            targetAp: Mt7601uWpa2Frames.Wpa2ApCandidate,
            ptk: Wpa2Ptk,
            validLeasedIp: ByteArray,
            learnedRouterMac: ByteArray,
            dstIpBytes: ByteArray,
            dstLabel: String,
            stepPrefix: String,
            diagPrefix: String,
            txErrStage: String,
            txErrCode: String,
            deauthStage: String,
            icmpId: Int,
        ): Pair<Int, List<Double>> {
            var sent = 0
            val rtts = mutableListOf<Double>()
            for (seq in 1..MAX_ICMP_PINGS) {
                currentCoroutineContext().ensureActive()
                checkBudget("${diagPrefix}_seq_$seq")
                if (!hasTxDataBudget()) {
                    emitBoth(LogLevel.WARN, "$stepPrefix: TX cap ($MAX_TOTAL_DATA_TX_FRAMES) reached before $dstLabel ping #$seq", null)
                    break
                }
                val echoMpdu = Mt7601uDhcpPingFrames.buildProtectedIcmpEchoRequestMpdu(
                    apBssid = targetAp.bssidBytes,
                    chipMac = txPowerCfg.chipMac,
                    routerMac = learnedRouterMac,
                    srcIpBytes = validLeasedIp,
                    dstIpBytes = dstIpBytes,
                    id = icmpId,
                    seq = seq,
                )
                val pingStartNs = System.nanoTime()
                sendProtectedDataFrame(echoMpdu, txErrStage, txErrCode)
                sent = seq
                emitBoth(
                    LogLevel.TX,
                    "$stepPrefix: ICMP Echo -> $dstLabel seq=$seq/$MAX_ICMP_PINGS (TX $txDataFramesSent/$MAX_TOTAL_DATA_TX_FRAMES, id=0x%04X, 32B)".format(icmpId),
                    null,
                )

                var matched = false
                val waitEnd = minOf(System.currentTimeMillis() + ICMP_WAIT_MS, deadlineMs)
                while (System.currentTimeMillis() < waitEnd && !matched) {
                    currentCoroutineContext().ensureActive()
                    val rxOutcome = pollProtectedRx(
                        waitEndMs = waitEnd,
                        targetAp = targetAp,
                        ptk = ptk,
                        stageTag = "$diagPrefix#$seq",
                        deauthStage = deauthStage,
                        clientLeasedIpBytes = validLeasedIp,
                        wantIcmpSrcIp = dstIpBytes,
                        wantIcmpId = icmpId,
                        wantIcmpSeq = seq,
                    )
                    val rep = rxOutcome?.icmpEchoReply
                    if (rep != null) {
                        matched = true
                        val rttMs = ((System.nanoTime() - pingStartNs) / 1_000_000.0).coerceAtLeast(0.1)
                        rtts += rttMs
                        emitBoth(
                            LogLevel.RX,
                            "$stepPrefix: Echo Reply from ${rep.srcIp} seq=${rep.seq} ttl=${rep.ttl} rtt=${"%.1f".format(Locale.US, rttMs)}ms",
                            null,
                        )
                        break
                    }
                }
                drainTxStatFifo(stepConn, "${diagPrefix}#$seq")
            }
            return sent to rtts
        }

        private fun sendProtectedDataFrame(
            mpdu: ByteArray,
            errStage: String,
            errCode: String,
        ) {
            val pkt = Mt7601uWpa2CompleteFrames.buildProtectedTxPacketWithAck(
                mpdu = mpdu,
                wcid = Mt7601uWpa2Connector.STA_WCID,
                pktId = nextPktId(),
            )
            val txRet = stepConn.bulkTransfer(epTxMgmt, pkt, pkt.size, Mt7601uWpa2Connector.TX_BULK_TIMEOUT_MS)
            if (txRet != pkt.size) {
                throw Step16bcFailFastException(errStage, "bulkTransfer OUT returned $txRet", errCode)
            }
            txDataFramesSent++
        }

        private suspend fun pollProtectedRx(
            waitEndMs: Long,
            targetAp: Mt7601uWpa2Frames.Wpa2ApCandidate,
            ptk: Wpa2Ptk,
            stageTag: String,
            deauthStage: String,
            wantDhcpOffer: Boolean = false,
            wantDhcpAckOrNak: Boolean = false,
            wantRouterArpFromIp: ByteArray? = null,
            clientLeasedIpBytes: ByteArray? = null,
            wantIcmpSrcIp: ByteArray? = null,
            wantIcmpId: Int = 0,
            wantIcmpSeq: Int = 0,
        ): Mt7601uDhcpPingFrames.PostM4DhcpPingRxOutcome? {
            val rem = (waitEndMs - System.currentTimeMillis()).toInt().coerceIn(10, Mt7601uWpa2Connector.EP84_READ_TIMEOUT_MS)
            val ret = stepConn.bulkTransfer(epRx, rxBuffer, rxBuffer.size, rem)
            if (ret <= 0) {
                if (ret < 0) delay(2L)
                return null
            }
            val rxOutcome = Mt7601uDhcpPingFrames.parsePostM4DhcpPingRxBuffer(
                buffer = rxBuffer,
                length = ret,
                chipMac = txPowerCfg.chipMac,
                apBssid = targetAp.bssidBytes,
                expectedXid = xid,
                wantGroupM1 = !groupM1Received,
                wantDhcpOffer = wantDhcpOffer,
                wantDhcpAckOrNak = wantDhcpAckOrNak,
                wantRouterArpFromIp = wantRouterArpFromIp,
                clientLeasedIpBytes = clientLeasedIpBytes,
                wantIcmpSrcIp = wantIcmpSrcIp,
                wantIcmpId = wantIcmpId,
                wantIcmpSeq = wantIcmpSeq,
            )
            totalRxFrames += rxOutcome.framesInUrb
            recordDataFrameDiags(rxOutcome.dataFrameDiags, stageTag)
            if (rxOutcome.mgmtDeauthReason != null) {
                rxOutcome.groupM1?.zeroSensitive()
                throw Step16bcFailFastException(deauthStage, "AP sent Deauth/Disassoc reason=${rxOutcome.mgmtDeauthReason}", "DEAUTH_${rxOutcome.mgmtDeauthReason}")
            }
            processGroupM1IfPresent(targetAp, ptk, rxOutcome.groupM1, "group_m2_late")
            return rxOutcome
        }

        private fun performHardwareFinallyCleanup() {
            val validLeasedForRelease = leasedIpBytes
            if (dhcpAcked && validLeasedForRelease != null && txRxStarted && ptkInstalled && !dhcpReleaseSent && hasTxDataBudget()) {
                runCatching {
                    val releaseMpdu = Mt7601uDhcpPingFrames.buildProtectedDhcpReleaseMpdu(
                        apBssid = foundAp!!.bssidBytes,
                        chipMac = txPowerCfg.chipMac,
                        dstMac = routerMacBytes ?: ByteArray(6) { 0xFF.toByte() },
                        xid = xid,
                        leasedIpBytes = validLeasedForRelease,
                        serverIdBytes = serverIdBytes,
                    )
                    val relPkt = Mt7601uWpa2CompleteFrames.buildProtectedTxPacketWithAck(
                        mpdu = releaseMpdu,
                        wcid = Mt7601uWpa2Connector.STA_WCID,
                        pktId = nextPktId(),
                    )
                    val rRet = stepConn.bulkTransfer(epTxMgmt, relPkt, relPkt.size, 250)
                    if (rRet == relPkt.size) {
                        txDataFramesSent++
                        dhcpReleaseSent = true
                    }
                    Thread.sleep(15L)
                    drainTxStatFifo(stepConn, "dhcp_release")
                    emitBoth(LogLevel.TX, "Step 16b+16c: Best-effort DHCPRELEASE ($leasedIpStr) -> sent=$dhcpReleaseSent (TX $txDataFramesSent/$MAX_TOTAL_DATA_TX_FRAMES)", null)
                }.onFailure { err ->
                    fullLog(LogLevel.WARN, "Best-effort DHCPRELEASE failed (non-fatal): ${err.message}", null)
                }
            } else if (dhcpAcked && !dhcpReleaseSent) {
                fullLog(LogLevel.INFO, "Best-effort DHCPRELEASE skipped (TX cap=$txDataFramesSent/$MAX_TOTAL_DATA_TX_FRAMES or link inactive)", null)
            }

            if (associated && txRxStarted && foundAp != null) {
                runCatching {
                    val deauthMpdu = Mt7601uMgmtFrames.buildDeauthMpdu(
                        apBssid = foundAp!!.bssidBytes,
                        chipMac = txPowerCfg.chipMac,
                        reasonCode = Mt7601uMgmtFrames.WLAN_REASON_DEAUTH_LEAVING,
                    )
                    val deauthPkt = Mt7601uMgmtFrames.buildTxPacketWithAck(
                        mpdu = deauthMpdu,
                        wcid = Mt7601uWpa2Connector.STA_WCID,
                        pktId = nextPktId(),
                    )
                    val dRet = stepConn.bulkTransfer(epTxMgmt, deauthPkt, deauthPkt.size, 250)
                    deauthSent = (dRet == deauthPkt.size)
                    Thread.sleep(20L)
                    drainTxStatFifo(stepConn, "deauth")
                    emitBoth(LogLevel.TX, "Step 16b+16c: Best-effort Deauth (reason=3) -> $dRet/${deauthPkt.size}B", null)
                }.onFailure { err ->
                    fullLog(LogLevel.WARN, "Best-effort Deauth failed (non-fatal): ${err.message}", null)
                }
            }

            zeroSensitiveBuffers()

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

            runCatching {
                var wipedAny = false
                if (ptkInstalled) {
                    wipeWcidKey(stepConn, Mt7601uWpa2Connector.STA_WCID, savedWcid1Attr, fullLog)
                    wipedAny = true
                }
                if (gtkInstalled || installedGtkKeyIds.isNotEmpty()) {
                    wipeWcidKey(stepConn, Mt7601uWpa2Connector.GROUP_WCID_0, savedWcid126Attr, fullLog)
                    for (kid in installedGtkKeyIds) {
                        wipeSharedKey(stepConn, Mt7601uWpa2Connector.VIF_IDX_0, kid, fullLog)
                    }
                    savedSkeyMode0?.let { origMode ->
                        writeReg32FailFast(stepConn, "MT_SKEY_MODE(0) (restore)", Mt7601uWpa2Connector.skeyModeAddr(Mt7601uWpa2Connector.VIF_IDX_0), origMode, fullLog)
                    }
                    wipedAny = true
                }
                keysWiped = wipedAny
            }.onFailure { cleanupErrors += "key_wipe: ${it.message}" }

            restoreModifiedRegisters(cleanupErrors)
            verifyMacSysCtrlStopped()

            runCatching {
                drainEp84(stepConn, epRx, rxBuffer, fullLog)
                drainEp85(stepConn, epCmdIn, fullLog)
            }
            if (cleanupErrors.isNotEmpty()) {
                fullLog(LogLevel.WARN, "Step 16b+16c cleanup notes: ${cleanupErrors.joinToString("; ")}", null)
            }
        }

        private fun restoreModifiedRegisters(cleanupErrors: MutableList<String>) {
            fun restoreReg(label: String, addr: Int, value: Int?) {
                if (value == null) return
                runCatching { writeReg32FailFast(stepConn, "$label (restore)", addr, value, fullLog) }
                    .onFailure { cleanupErrors += "$label: ${it.message}" }
            }

            restoreReg("MT_WCID_DROP(1)", Mt7601uWpa2Authenticator.MT_WCID_DROP_0, savedWcidDrop0)
            if (!ptkInstalled) restoreReg("MT_WCID_ATTR(1)", Mt7601uWpa2Connector.wcidAttrAddr(Mt7601uWpa2Connector.STA_WCID), savedWcid1Attr)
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
        }

        private fun verifyMacSysCtrlStopped() {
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
                    val msg = "CRITICAL: MT_MAC_SYS_CTRL restore failed after Step 16b+16c! Read=${Mt7601uProtocol.formatU32Hex(readBack)}"
                    emitBoth(LogLevel.ERROR, msg, raw)
                    onMacRestoreCriticalError?.invoke(msg)
                } else {
                    fullLog(LogLevel.INFO, "Step 16b+16c finally verified: MT_MAC_SYS_CTRL == 0x00000000 (chip left powered on)", raw)
                }
            } catch (e: Exception) {
                macRestoreFailed = true
                val msg = "CRITICAL: Failed to verify MT_MAC_SYS_CTRL=0x00000000 in Step 16b+16c finally: ${e.message}"
                emitBoth(LogLevel.ERROR, msg, null)
                onMacRestoreCriticalError?.invoke(msg)
            }
        }

        private fun zeroSensitiveBuffers() {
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
        }

        private val emitBoth: (LogLevel, String, String?) -> Unit = { lvl, title, detail ->
            log(lvl, title, detail)
            if (fullLog !== log) fullLog(lvl, title, detail)
        }

        private fun elapsedMs(): Long = ((System.nanoTime() - tStartNs) / 1_000_000L).coerceAtLeast(0L)

        private fun nextPktId(): Int {
            val id = ((pktIdCounter - 1) % 15) + 1
            pktIdCounter++
            return id
        }

        private fun checkBudget(stageLabel: String) {
            if (System.currentTimeMillis() >= deadlineMs) {
                throw Step16bcFailFastException(
                    stageLabel,
                    "Step 16b+16c exceeded ${MAX_STEP16BC_BUDGET_MS}ms budget",
                    "TIME_BUDGET_EXCEEDED",
                )
            }
        }

        private fun hasTxDataBudget(): Boolean = txDataFramesSent < MAX_TOTAL_DATA_TX_FRAMES

        private fun filterNonZeroIpv4List(rawCommaJoined: String?): List<String> =
            rawCommaJoined?.split(',')
                ?.map { it.trim() }
                ?.filter { ip ->
                    val parsed = Mt7601uWpa2CompleteFrames.parseIpv4Address(ip)
                    parsed != null && !Mt7601uWpa2CompleteFrames.isAllZeroIpv4(parsed)
                }.orEmpty()

        private fun drainTxStatFifo(conn: UsbDeviceConnection, tag: String): List<Mt7601uTxStatEntry> {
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

        private fun recordDataFrameDiags(diags: List<Mt7601uWpa2CompleteFrames.DataFrameDiag>, stageTag: String) {
            for (diag in diags) {
                dataFrames++
                if (diag.isProtected) protectedDataFrames++
                val f = diag.flags
                if (f.decrypt) decryptCount++
                if (f.icvErr) icvErrCount++
                if (f.micErr) micErrCount++
                val flagLine = "RX len=${f.length} DECRYPT=${if (f.decrypt) 1 else 0} ICVERR=${if (f.icvErr) 1 else 0} MICERR=${if (f.micErr) 1 else 0} prot=${if (diag.isProtected) 1 else 0}"
                emitBoth(LogLevel.RX, "$stageTag Data#$dataFrames: $flagLine", null)
                if (rxFlagLogs.size < MAX_STORED_RX_FLAG_LOGS) {
                    rxFlagLogs += flagLine
                }
            }
        }

        private fun buildResult(headline: String, failed: Boolean, failureReason: String?): Mt7601uDhcpPingResult =
            Mt7601uDhcpPingResult(
                targetSsid = trimmedTargetSsid,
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
                groupM1Received = groupM1Received,
                groupM2Sent = groupM2Sent,
                xidHex = xidHex,
                discoverSentCount = discoverSentCount,
                offerReceived = matchedOffer != null,
                offeredIp = matchedOffer?.offeredIp,
                requestSentCount = requestSentCount,
                dhcpAcked = dhcpAcked,
                dhcpNakReceived = dhcpNakReceived,
                nakMessage = nakMessage,
                leasedIp = leasedIpStr,
                serverId = serverIdStr,
                subnetMask = subnetMaskStr,
                routerIp = routerIpStr,
                dnsServers = dnsServersStr,
                leaseTimeSec = leaseTimeSec,
                routerArpSentCount = routerArpSentCount,
                routerMac = routerMacStr,
                routerPingSent = routerPingSent,
                routerPingReplies = routerPingReplies,
                routerPingRttsMs = routerPingRttsMs.toList(),
                publicPingSent = publicPingSent,
                publicPingReplies = publicPingReplies,
                publicPingRttsMs = publicPingRttsMs.toList(),
                publicPingStatusNote = publicPingStatusNote,
                txDataFramesSent = txDataFramesSent,
                maxTxDataFramesCap = MAX_TOTAL_DATA_TX_FRAMES,
                dhcpReleaseSent = dhcpReleaseSent,
                totalRxFrames = totalRxFrames,
                dataFrames = dataFrames,
                protectedDataFrames = protectedDataFrames,
                decryptCount = decryptCount,
                icvErrCount = icvErrCount,
                micErrCount = micErrCount,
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

        private fun emitStep16bcSummary(passed: Boolean, errorCode: String) {
            val ackStr = when {
                dhcpAcked -> "yes (${leasedIpStr ?: "?"})"
                dhcpNakReceived -> "no (NAK)"
                else -> "no"
            }
            val pubStr = if (publicPingReplies > 0) {
                "$publicPingReplies/$publicPingSent"
            } else {
                "$publicPingReplies/$publicPingSent (${publicPingStatusNote ?: "no reply"})"
            }
            val macHex = if (macSysCtrlFinal == -1) "N/A" else Mt7601uProtocol.formatU32Hex(macSysCtrlFinal)
            val title = "=== STEP 16b+16c SUMMARY: ${if (passed) "PASS" else "FAIL"} ==="
            val detail = listOf(
                "DHCP ACK=$ackStr | Router=${routerIpStr ?: "N/A"} | RouterMAC=${routerMacStr ?: "N/A"}",
                "RouterPing=$routerPingReplies/$routerPingSent | PublicPing=$pubStr | TX=$txDataFramesSent/$MAX_TOTAL_DATA_TX_FRAMES",
                "RX total=$totalRxFrames data=$dataFrames prot=$protectedDataFrames DECRYPT=$decryptCount ICVERR=$icvErrCount MICERR=$micErrCount | Release=$dhcpReleaseSent | KeysWiped=$keysWiped | MAC_SYS_CTRL=$macHex | ${elapsedMs()}ms",
                "Error: $errorCode",
            ).joinToString("\n")
            emitBoth(if (passed) LogLevel.SUCCESS else LogLevel.ERROR, title, detail)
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
            throw Step16bcFailFastException("GROUP_M1_MIC_FAIL", "Group M1 MIC verification failed", "GROUP_M1_MIC_FAIL")
        }
        emitBoth(LogLevel.RX, "Step 16b+16c: Group M1 received (${groupM1.metadataSummary()}) -> MIC OK", null)

        val newGtk = Mt7601uWpa2CompleteFrames.extractGtkFromEncryptedKeyData(ptk.kek, groupM1)
        if (newGtk != null) {
            val cipher = if (newGtk.gtkBytes.size == 32) Mt7601uWpa2Connector.MT_CIPHER_TKIP else Mt7601uWpa2Connector.MT_CIPHER_AES_CCMP
            val cipherLabel = if (cipher == Mt7601uWpa2Connector.MT_CIPHER_TKIP) "TKIP" else "CCMP"
            installGroupKey(
                connection = connection,
                vifIdx = Mt7601uWpa2Connector.VIF_IDX_0,
                groupWcid = Mt7601uWpa2Connector.GROUP_WCID_0,
                keyBytes = newGtk.gtkBytes,
                keyIdx = newGtk.keyId,
                cipher = cipher,
                fullLog = fullLog,
            )
            installedGtkKeyIds += newGtk.keyId
            onGtkUpdated(newGtk.keyId, cipherLabel, newGtk)
            emitBoth(LogLevel.INFO, "Step 16b+16c: Updated GTK from Group M1 (keyId=${newGtk.keyId} $cipherLabel)", null)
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
            wcid = Mt7601uWpa2Connector.STA_WCID,
            pktId = 11,
        )
        try {
            val txRet = connection.bulkTransfer(epTxMgmt, gm2Pkt, gm2Pkt.size, Mt7601uWpa2Connector.TX_BULK_TIMEOUT_MS)
            if (txRet != gm2Pkt.size) {
                throw Step16bcFailFastException("TX_GROUP_M2", "bulkTransfer OUT returned $txRet", "TX_GROUP_M2_ERR")
            }
            emitBoth(LogLevel.TX, "Step 16b+16c: Group M2 sent (Protected WIV=0, pktId=11)", null)
            delay(25L)
            drainTxStat()
        } finally {
            gm2Mpdu.fill(0)
            gm2Pkt.fill(0)
        }
    }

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
            val keyBase = Mt7601uWpa2Connector.wcidKeyAddr(wcid)
            for (w in 0 until 8) {
                val word = Mt7601uProtocol.decodeLe32(paddedKey, w * 4)
                writeReg32SecretSafe(connection, "MT_WCID_KEY($wcid)[$w]", keyBase + w * 4, word, fullLog)
            }
        } finally {
            paddedKey.fill(0)
        }

        val ivWord0 = 0x20000001 or ((keyIdx and 0x03) shl 30)
        val ivBase = Mt7601uWpa2Connector.wcidIvAddr(wcid)
        writeReg32SecretSafe(connection, "MT_WCID_IV($wcid)[0]", ivBase, ivWord0, fullLog)
        writeReg32SecretSafe(connection, "MT_WCID_IV($wcid)[1]", ivBase + 4, 0x00000000, fullLog)

        val attrAddr = Mt7601uWpa2Connector.wcidAttrAddr(wcid)
        val curAttr = readRegisterWithRaw(connection, "MT_WCID_ATTR($wcid) (rmw)", attrAddr, fullLog).first
        var nextAttr = curAttr and Mt7601uWpa2Connector.MT_WCID_ATTR_CIPHER_CLEAR_MASK.inv()
        nextAttr = nextAttr or ((cipher and 0x07) shl 1) or (((cipher ushr 3) and 0x01) shl 10)
        if (pairwise) {
            nextAttr = nextAttr or Mt7601uWpa2Connector.MT_WCID_ATTR_PAIRWISE
        }
        writeReg32FailFast(connection, "MT_WCID_ATTR($wcid) (cipher=$cipher pw=$pairwise)", attrAddr, nextAttr, fullLog)
    }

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
            val skeyBase = Mt7601uWpa2Connector.skeyAddr(vifIdx, keyIdx)
            for (w in 0 until 8) {
                val word = Mt7601uProtocol.decodeLe32(paddedKey, w * 4)
                writeReg32SecretSafe(connection, "MT_SKEY($vifIdx,$keyIdx)[$w]", skeyBase + w * 4, word, fullLog)
            }
        } finally {
            paddedKey.fill(0)
        }

        val modeAddr = Mt7601uWpa2Connector.skeyModeAddr(vifIdx)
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
        val keyBase = Mt7601uWpa2Connector.wcidKeyAddr(wcid)
        for (w in 0 until 8) {
            writeReg32SecretSafe(connection, "wipe MT_WCID_KEY($wcid)[$w]", keyBase + w * 4, 0x00000000, fullLog)
        }
        val ivBase = Mt7601uWpa2Connector.wcidIvAddr(wcid)
        writeReg32SecretSafe(connection, "wipe MT_WCID_IV($wcid)[0]", ivBase, 0x00000000, fullLog)
        writeReg32SecretSafe(connection, "wipe MT_WCID_IV($wcid)[1]", ivBase + 4, 0x00000000, fullLog)
        writeReg32FailFast(
            connection,
            "wipe MT_WCID_ATTR($wcid)",
            Mt7601uWpa2Connector.wcidAttrAddr(wcid),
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
        val skeyBase = Mt7601uWpa2Connector.skeyAddr(vifIdx, keyIdx)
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
        throw Step16bcFailFastException("WPDMA_IDLE($stage)", "DMA busy after $maxPolls polls", "WPDMA_BUSY")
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
                throw Step16bcFailFastException(failTag, "bulkTransfer OUT returned $outRet (seq=$seq)", "MCU_OUT_ERR")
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
                throw Step16bcFailFastException(failTag, "Timed out waiting for CMD_DONE (seq=$firstSeq,$seq)", "MCU_TIMEOUT($failTag)")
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
            if (!done) throw Step16bcFailFastException("EFUSE_READ(0x%02X)".format(addr), "KICK timed out", "EFUSE_TIMEOUT")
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
        throw Step16bcFailFastException("BBP_CSR($label)", "BUSY bit stayed set", "BBP_CSR_TIMEOUT")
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
        throw Step16bcFailFastException("RF_CSR($label)", "KICK bit stayed set", "RF_CSR_TIMEOUT")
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
        throw Step16bcFailFastException("$registerName (0x%04X)".format(offset), "controlTransfer IN failed (last ret=$lastRet)", "USB_CTRL_IN_ERR")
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
        throw Step16bcFailFastException("$label (0x%04X)".format(wIndex), "controlTransfer OUT failed (last ret=$lastRet)", "USB_CTRL_OUT_ERR")
    }
}
