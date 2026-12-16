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

/**
 * Hardware-state probe, USB endpoint/device reset, and single-retry MCU recovery helper.
 *
 * Ensures that when the app or session stops and reopens while the dongle is already switched
 * to 148F:7601:
 *  1. Already-running firmware (MT_MCU_COM_REG0 == 1) is detected and Step 3 upload is skipped.
 *  2. Dangling MAC/RX/TX state or stale EP 0x85 responses from a prior session are cleared cleanly.
 *  3. If the MCU fails to respond on EP 0x85, one USB device reset + retry is performed before
 *     surfacing "Unplug and replug the dongle".
 */
object Mt7601uUsbRecoveryHelper {

    const val REPLUG_DONGLE_MESSAGE = "Unplug and replug the dongle"

    private const val USB_DIR_OUT_ENDPOINT_RECIP = 0x02 // USB_DIR_OUT | USB_TYPE_STANDARD | USB_RECIP_ENDPOINT
    private const val USB_REQ_CLEAR_FEATURE = 0x01
    private const val USB_FEATURE_ENDPOINT_HALT = 0x0000
    private const val EP_DRAIN_TIMEOUT_MS = 25
    private const val MAX_DRAIN_READS = 16
    private const val POST_RESET_SETTLE_MS = 250L

    data class AdapterProbeResult(
        val comReg0: Int?,
        val firmwareRunning: Boolean,
        val bbpR0: Int?,
        val bbpReady: Boolean,
        val macSysCtrl: Int?,
        val staleEp85Drained: Int = 0,
        val probeError: String? = null,
    )

    enum class InitialSetupPlan {
        LOAD_FIRMWARE_THEN_INIT,
        SKIP_FIRMWARE_TEST_MCU_AND_INIT,
        SKIP_FIRMWARE_TEST_MCU_ONLY,
    }

    enum class McuRetryAction {
        SUCCEEDED,
        RESET_AND_RETRY_ONCE,
        FAIL_REPLUG_DONGLE,
    }

    sealed interface McuRecoveryResult {
        data class Success(
            val result: Mt7601uMcuTestResult,
            val resetPerformed: Boolean,
            val firmwareReloaded: Boolean,
        ) : McuRecoveryResult

        data class ReplugRequired(
            val detail: String,
            val message: String = REPLUG_DONGLE_MESSAGE,
            val resetPerformed: Boolean = true,
        ) : McuRecoveryResult
    }

    fun shouldSkipFirmwareLoad(comReg0: Int?): Boolean = comReg0 == 1

    fun planInitialSetup(probe: AdapterProbeResult): InitialSetupPlan {
        if (!probe.firmwareRunning) {
            return InitialSetupPlan.LOAD_FIRMWARE_THEN_INIT
        }
        return if (probe.bbpReady) {
            InitialSetupPlan.SKIP_FIRMWARE_TEST_MCU_ONLY
        } else {
            InitialSetupPlan.SKIP_FIRMWARE_TEST_MCU_AND_INIT
        }
    }

    fun evaluateMcuOutcomeForRetry(
        outcome: Mt7601uMcuTester.McuTestOutcome,
        resetAlreadyAttempted: Boolean,
    ): McuRetryAction {
        val responded = outcome is Mt7601uMcuTester.McuTestOutcome.Completed && outcome.result.responded
        if (responded) return McuRetryAction.SUCCEEDED
        return if (!resetAlreadyAttempted) {
            McuRetryAction.RESET_AND_RETRY_ONCE
        } else {
            McuRetryAction.FAIL_REPLUG_DONGLE
        }
    }

    suspend fun probeAdapterState(
        manager: UsbManager,
        device: UsbDevice,
        log: (LogLevel, String, String?) -> Unit,
    ): AdapterProbeResult = withContext(Dispatchers.IO) {
        var connection: UsbDeviceConnection? = null
        var claimedInterface: UsbInterface? = null
        try {
            if (device.interfaceCount == 0) {
                return@withContext AdapterProbeResult(
                    comReg0 = null,
                    firmwareRunning = false,
                    bbpR0 = null,
                    bbpReady = false,
                    macSysCtrl = null,
                    probeError = "0 USB interfaces",
                )
            }
            val intf0 = device.getInterface(0)
            connection = manager.openDevice(device) ?: return@withContext AdapterProbeResult(
                comReg0 = null,
                firmwareRunning = false,
                bbpR0 = null,
                bbpReady = false,
                macSysCtrl = null,
                probeError = "openDevice() returned null",
            )
            if (!connection.claimInterface(intf0, true)) {
                return@withContext AdapterProbeResult(
                    comReg0 = null,
                    firmwareRunning = false,
                    bbpR0 = null,
                    bbpReady = false,
                    macSysCtrl = null,
                    probeError = "claimInterface(0, force=true) returned false",
                )
            }
            claimedInterface = intf0

            val comReg0 = readReg32(connection, Mt7601uProtocol.MT_MCU_COM_REG0)
            val fwRunning = shouldSkipFirmwareLoad(comReg0)
            if (!fwRunning) {
                return@withContext AdapterProbeResult(
                    comReg0 = comReg0,
                    firmwareRunning = false,
                    bbpR0 = null,
                    bbpReady = false,
                    macSysCtrl = null,
                )
            }

            var macSysCtrl = readReg32(connection, Mt7601uPassiveScanner.MT_MAC_SYS_CTRL)
            if (macSysCtrl != null && macSysCtrl != 0x00000000) {
                log(
                    LogLevel.WARN,
                    "Previous session left MT_MAC_SYS_CTRL=${Mt7601uProtocol.formatU32Hex(macSysCtrl)} — stopping MAC cleanly",
                    null,
                )
                writeReg32(connection, Mt7601uPassiveScanner.MT_MAC_SYS_CTRL, 0x00000000)
                macSysCtrl = readReg32(connection, Mt7601uPassiveScanner.MT_MAC_SYS_CTRL)
            }

            val epCmdIn = findCmdRespInEndpoint(intf0)
            val epRx = findPktRxInEndpoint(intf0)
            val drained85 = if (epCmdIn != null) drainBulkInPipe(connection, epCmdIn) else 0
            if (epRx != null) {
                drainBulkInPipe(connection, epRx, maxReads = 8)
            }
            if (drained85 > 0) {
                log(
                    LogLevel.INFO,
                    "Drained $drained85 stale packet(s) from EP 0x%02X".format(epCmdIn?.address ?: 0x85),
                    null,
                )
            }

            val bbpR0 = readBbpSerial(connection, 0)
            val bbpReady = bbpR0 != null && Mt7601uBbpInitializer.isBbpVersionReady(bbpR0)
            AdapterProbeResult(
                comReg0 = comReg0,
                firmwareRunning = true,
                bbpR0 = bbpR0,
                bbpReady = bbpReady,
                macSysCtrl = macSysCtrl,
                staleEp85Drained = drained85,
            )
        } catch (e: Exception) {
            AdapterProbeResult(
                comReg0 = null,
                firmwareRunning = false,
                bbpR0 = null,
                bbpReady = false,
                macSysCtrl = null,
                probeError = e.message ?: e::class.java.simpleName,
            )
        } finally {
            if (connection != null && claimedInterface != null) {
                runCatching { connection.releaseInterface(claimedInterface) }
            }
            runCatching { connection?.close() }
        }
    }

    suspend fun performUsbDeviceReset(
        manager: UsbManager,
        device: UsbDevice,
        log: (LogLevel, String, String?) -> Unit,
    ): Boolean = withContext(Dispatchers.IO) {
        var connection: UsbDeviceConnection? = null
        var claimedInterface: UsbInterface? = null
        var didAnyResetStep = false
        try {
            if (device.interfaceCount == 0) return@withContext false
            val intf0 = device.getInterface(0)
            connection = manager.openDevice(device) ?: return@withContext false
            val claimed = connection.claimInterface(intf0, true)
            if (claimed) {
                claimedInterface = intf0
                runCatching { writeReg32(connection, Mt7601uPassiveScanner.MT_MAC_SYS_CTRL, 0x00000000) }
                runCatching {
                    val bulkBits = Mt7601uProtocol.MT_USB_DMA_CFG_RX_BULK_EN or
                        Mt7601uProtocol.MT_USB_DMA_CFG_TX_BULK_EN
                    val cur = readReg32(connection, Mt7601uProtocol.MT_USB_DMA_CFG) ?: bulkBits
                    writeReg32(
                        connection,
                        Mt7601uProtocol.MT_USB_DMA_CFG,
                        cur or bulkBits or Mt7601uProtocol.MT_USB_DMA_CFG_TX_CLR,
                    )
                    writeReg32(
                        connection,
                        Mt7601uProtocol.MT_USB_DMA_CFG,
                        (cur or bulkBits) and Mt7601uProtocol.MT_USB_DMA_CFG_TX_CLR.inv(),
                    )
                }

                // Clear any stalled USB endpoint pipe / data toggle across bulk endpoints on interface 0
                for (i in 0 until intf0.endpointCount) {
                    val ep = intf0.getEndpoint(i)
                    if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                        val clrRet = connection.controlTransfer(
                            USB_DIR_OUT_ENDPOINT_RECIP,
                            USB_REQ_CLEAR_FEATURE,
                            USB_FEATURE_ENDPOINT_HALT,
                            ep.address,
                            null,
                            0,
                            Mt7601uProtocol.MT_VEND_REQ_TOUT_MS,
                        )
                        if (clrRet >= 0) didAnyResetStep = true
                    }
                }

                findCmdRespInEndpoint(intf0)?.let { drainBulkInPipe(connection, it) }
                findPktRxInEndpoint(intf0)?.let { drainBulkInPipe(connection, it, maxReads = 8) }

                if (runCatching { connection.setInterface(intf0) }.getOrDefault(false)) {
                    didAnyResetStep = true
                }

                runCatching { connection.releaseInterface(intf0) }
                claimedInterface = null
            }

            if (device.configurationCount > 0) {
                val cfgRet = runCatching { connection.setConfiguration(device.getConfiguration(0)) }.getOrDefault(false)
                if (cfgRet) didAnyResetStep = true
            }

            // Invoke platform UsbDeviceConnection.resetDevice() reflectively when available
            val platformReset = runCatching {
                val method = connection.javaClass.getMethod("resetDevice")
                (method.invoke(connection) as? Boolean) ?: false
            }.getOrDefault(false)
            if (platformReset) didAnyResetStep = true

            log(
                LogLevel.WARN,
                "USB device reset executed on 148F:7601 (resetApplied=$didAnyResetStep) — retrying MCU command test once",
                null,
            )
            true
        } catch (e: Exception) {
            log(
                LogLevel.WARN,
                "USB device reset encountered error: ${e.message ?: e::class.java.simpleName}",
                null,
            )
            didAnyResetStep
        } finally {
            if (connection != null && claimedInterface != null) {
                runCatching { connection.releaseInterface(claimedInterface) }
            }
            runCatching { connection?.close() }
            delay(POST_RESET_SETTLE_MS)
        }
    }

    suspend fun runMcuTestWithResetRetry(
        manager: UsbManager,
        device: UsbDevice,
        cachedFirmware: Mt7601uFirmwareImage?,
        log: (LogLevel, String, String?) -> Unit,
    ): McuRecoveryResult {
        val firstOutcome = Mt7601uMcuTester.runMcuCommandTest(manager, device, log)
        when (evaluateMcuOutcomeForRetry(firstOutcome, resetAlreadyAttempted = false)) {
            McuRetryAction.SUCCEEDED -> {
                val completed = firstOutcome as Mt7601uMcuTester.McuTestOutcome.Completed
                return McuRecoveryResult.Success(
                    result = completed.result,
                    resetPerformed = false,
                    firmwareReloaded = false,
                )
            }
            McuRetryAction.FAIL_REPLUG_DONGLE -> {
                return McuRecoveryResult.ReplugRequired(
                    detail = describeMcuFailure(firstOutcome),
                    resetPerformed = false,
                )
            }
            McuRetryAction.RESET_AND_RETRY_ONCE -> Unit
        }

        val firstFailureDetail = describeMcuFailure(firstOutcome)
        log(
            LogLevel.WARN,
            "MCU did not respond on EP 0x85 ($firstFailureDetail) — doing USB device reset and retrying once...",
            null,
        )

        performUsbDeviceReset(manager, device, log)

        val resetDev = Mt7601uRadioBootstrap.findTargetWifiDevice(manager) ?: device
        if (!manager.hasPermission(resetDev)) {
            return McuRecoveryResult.ReplugRequired(
                detail = "USB permission lost after reset",
                resetPerformed = true,
            )
        }

        var reloadedFirmware = false
        val postResetProbe = probeAdapterState(manager, resetDev, log)
        if (!postResetProbe.firmwareRunning && cachedFirmware != null) {
            log(
                LogLevel.STEP,
                "Firmware cleared by USB reset (COM_REG0=${postResetProbe.comReg0 ?: "N/A"}) — reloading mt7601u.bin before retry...",
                null,
            )
            when (
                val fwRes = FirmwareLoaderKnownGood.loadFirmware(
                    manager = manager,
                    device = resetDev,
                    fw = cachedFirmware,
                    chunkPayloadBytes = FirmwareLoaderKnownGood.DEFAULT_CHUNK_PAYLOAD_BYTES,
                    skipVendorReset = FirmwareLoaderKnownGood.DEFAULT_SKIP_VENDOR_RESET,
                    useUsbRequestUrb = FirmwareLoaderKnownGood.DEFAULT_USE_USB_REQUEST_URB,
                    log = log,
                )
            ) {
                is FirmwareLoaderKnownGood.FirmwareLoadOutcome.Completed -> {
                    if (!fwRes.running) {
                        log(LogLevel.ERROR, REPLUG_DONGLE_MESSAGE, "Firmware did not restart after USB reset")
                        return McuRecoveryResult.ReplugRequired(
                            detail = "Firmware did not restart after USB reset",
                            resetPerformed = true,
                        )
                    }
                    reloadedFirmware = true
                }
                is FirmwareLoaderKnownGood.FirmwareLoadOutcome.Failed -> {
                    log(LogLevel.ERROR, REPLUG_DONGLE_MESSAGE, "${fwRes.message}: ${fwRes.detail}")
                    return McuRecoveryResult.ReplugRequired(
                        detail = "${fwRes.message}: ${fwRes.detail.orEmpty()}",
                        resetPerformed = true,
                    )
                }
            }
        }

        val retryDev = Mt7601uRadioBootstrap.findTargetWifiDevice(manager) ?: resetDev
        val retryOutcome = Mt7601uMcuTester.runMcuCommandTest(manager, retryDev, log)
        return when (evaluateMcuOutcomeForRetry(retryOutcome, resetAlreadyAttempted = true)) {
            McuRetryAction.SUCCEEDED -> {
                val completed = retryOutcome as Mt7601uMcuTester.McuTestOutcome.Completed
                log(
                    LogLevel.SUCCESS,
                    "MCU recovered on EP 0x85 after USB device reset",
                    null,
                )
                McuRecoveryResult.Success(
                    result = completed.result,
                    resetPerformed = true,
                    firmwareReloaded = reloadedFirmware,
                )
            }
            McuRetryAction.RESET_AND_RETRY_ONCE,
            McuRetryAction.FAIL_REPLUG_DONGLE -> {
                val detail = describeMcuFailure(retryOutcome)
                log(LogLevel.ERROR, REPLUG_DONGLE_MESSAGE, "MCU still unresponsive after USB reset ($detail)")
                McuRecoveryResult.ReplugRequired(
                    detail = detail,
                    resetPerformed = true,
                )
            }
        }
    }

    fun drainBulkInPipe(
        connection: UsbDeviceConnection,
        epIn: UsbEndpoint,
        maxReads: Int = MAX_DRAIN_READS,
        timeoutMs: Int = EP_DRAIN_TIMEOUT_MS,
    ): Int {
        val buf = ByteArray(maxOf(Mt7601uMcuTester.MCU_RESP_URB_SIZE, epIn.maxPacketSize, 512))
        var drained = 0
        for (i in 0 until maxReads) {
            val r = runCatching { connection.bulkTransfer(epIn, buf, buf.size, timeoutMs) }.getOrDefault(-1)
            if (r <= 0) break
            drained++
        }
        return drained
    }

    private fun describeMcuFailure(outcome: Mt7601uMcuTester.McuTestOutcome): String = when (outcome) {
        is Mt7601uMcuTester.McuTestOutcome.Completed -> outcome.result.summaryHeadline
        is Mt7601uMcuTester.McuTestOutcome.FirmwareNotRunning ->
            "COM_REG0=${outcome.comReg0Value?.let { Mt7601uProtocol.formatU32Hex(it) } ?: "N/A"}"
        is Mt7601uMcuTester.McuTestOutcome.FailFastError -> "${outcome.operation}: ${outcome.detail}"
    }

    private fun readReg32(conn: UsbDeviceConnection, offset: Int): Int? {
        val buf = ByteArray(Mt7601uProtocol.MT_VEND_BUF_SIZE)
        val r = conn.controlTransfer(
            Mt7601uProtocol.BM_REQUEST_TYPE_VENDOR_IN,
            Mt7601uProtocol.MT_VEND_MULTI_READ,
            0,
            offset,
            buf,
            buf.size,
            Mt7601uProtocol.MT_VEND_REQ_TOUT_MS,
        )
        return if (r == buf.size) Mt7601uProtocol.decodeLe32(buf) else null
    }

    private fun writeReg32(conn: UsbDeviceConnection, offset: Int, value: Int) {
        conn.controlTransfer(
            Mt7601uProtocol.BM_REQUEST_TYPE_VENDOR_OUT,
            Mt7601uProtocol.MT_VEND_WRITE,
            value and 0xFFFF,
            offset,
            null,
            0,
            Mt7601uProtocol.MT_VEND_REQ_TOUT_MS,
        )
        conn.controlTransfer(
            Mt7601uProtocol.BM_REQUEST_TYPE_VENDOR_OUT,
            Mt7601uProtocol.MT_VEND_WRITE,
            (value ushr 16) and 0xFFFF,
            offset + 2,
            null,
            0,
            Mt7601uProtocol.MT_VEND_REQ_TOUT_MS,
        )
    }

    private fun readBbpSerial(conn: UsbDeviceConnection, reg: Int): Int? {
        for (i in 1..Mt7601uBbpInitializer.BBP_CSR_BUSY_POLL_ATTEMPTS) {
            val v = readReg32(conn, Mt7601uBbpInitializer.MT_BBP_CSR_CFG) ?: return null
            if (!Mt7601uBbpInitializer.isBbpBusy(v)) break
            if (i == Mt7601uBbpInitializer.BBP_CSR_BUSY_POLL_ATTEMPTS) return null
            Thread.sleep(Mt7601uBbpInitializer.BBP_CSR_BUSY_POLL_DELAY_MS)
        }
        writeReg32(
            conn,
            Mt7601uBbpInitializer.MT_BBP_CSR_CFG,
            Mt7601uBbpInitializer.buildBbpSerialReadCommand(reg),
        )
        for (i in 1..Mt7601uBbpInitializer.BBP_CSR_BUSY_POLL_ATTEMPTS) {
            val v = readReg32(conn, Mt7601uBbpInitializer.MT_BBP_CSR_CFG) ?: return null
            if (!Mt7601uBbpInitializer.isBbpBusy(v)) {
                return Mt7601uBbpInitializer.extractBbpValue(v)
            }
            Thread.sleep(Mt7601uBbpInitializer.BBP_CSR_BUSY_POLL_DELAY_MS)
        }
        return null
    }

    private fun findPktRxInEndpoint(intf: UsbInterface): UsbEndpoint? {
        var fallback: UsbEndpoint? = null
        for (i in 0 until intf.endpointCount) {
            val ep = intf.getEndpoint(i)
            if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK &&
                ep.direction == UsbConstants.USB_DIR_IN
            ) {
                if (ep.address == Mt7601uActiveScanner.MT_EP_IN_PKT_RX) return ep
                if (fallback == null) fallback = ep
            }
        }
        return fallback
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
}
