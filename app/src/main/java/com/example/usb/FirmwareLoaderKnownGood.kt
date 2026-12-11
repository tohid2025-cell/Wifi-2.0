// KNOWN GOOD: firmware loaded and running on MT7601U (MT_MCU_COM_REG0 == 1) with skip vendor_reset = ON and chunk = 4096 B. DO NOT MODIFY. New features go in new files.

package com.example.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.hardware.usb.UsbRequest
import android.os.Build
import java.nio.ByteBuffer
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

object FirmwareLoaderKnownGood {

    const val DEFAULT_SKIP_VENDOR_RESET = true
    const val DEFAULT_CHUNK_PAYLOAD_BYTES = 4096
    const val DEFAULT_USE_USB_REQUEST_URB = false

    sealed interface FirmwareLoadOutcome {
        data class Completed(
            val running: Boolean,
            val comReg0Value: Int?,
        ) : FirmwareLoadOutcome

        data class Failed(
            val message: String,
            val detail: String? = null,
        ) : FirmwareLoadOutcome
    }

    sealed interface FirmwareRunningCheckOutcome {
        data class Checked(
            val running: Boolean,
            val comReg0Value: Int?,
        ) : FirmwareRunningCheckOutcome

        data class Failed(
            val message: String,
            val detail: String? = null,
        ) : FirmwareRunningCheckOutcome
    }

    suspend fun loadFirmware(
        manager: UsbManager,
        device: UsbDevice,
        fw: Mt7601uFirmwareImage,
        chunkPayloadBytes: Int = DEFAULT_CHUNK_PAYLOAD_BYTES,
        skipVendorReset: Boolean = DEFAULT_SKIP_VENDOR_RESET,
        useUsbRequestUrb: Boolean = DEFAULT_USE_USB_REQUEST_URB,
        log: (LogLevel, String, String?) -> Unit,
    ): FirmwareLoadOutcome = withContext(Dispatchers.IO) {
        val maxChunkPayload = chunkPayloadBytes
            .coerceIn(4, Mt7601uProtocol.MCU_FW_URB_MAX_PAYLOAD) and 3.inv()

        log(
            LogLevel.STEP,
            "Step 3: Uploading firmware to MT7601U...",
            "transport=${if (useUsbRequestUrb) "UsbRequest URB (UNSURE)" else "bulkTransfer (sync)"} | vendor_reset=${if (skipVendorReset) "SKIP (UNSURE)" else "ON (mcu.c)"}",
        )

        var connection: UsbDeviceConnection? = null
        var claimedInterface: UsbInterface? = null

        try {
            if (device.interfaceCount == 0) {
                return@withContext FirmwareLoadOutcome.Failed("148F:7601 reports 0 USB interfaces", null)
            }

            val intf0 = device.getInterface(0)
            val epOutInband = findInbandOutEndpoint(intf0)
                ?: return@withContext FirmwareLoadOutcome.Failed("No bulk OUT endpoint found on interface 0", null)

            log(
                LogLevel.STEP,
                "Step 3.1: Opening 148F:7601 & claiming interface 0 (force=true)...",
                "MT_EP_OUT_INBAND_CMD (first bulk OUT) = 0x%02X (maxPacket=${epOutInband.maxPacketSize}B)".format(
                    epOutInband.address,
                ),
            )
            connection = manager.openDevice(device)
            if (connection == null) {
                return@withContext FirmwareLoadOutcome.Failed("openDevice() returned null", null)
            }
            val claimed = connection.claimInterface(intf0, true)
            log(LogLevel.INFO, "claimInterface(0, force=true) -> $claimed", null)
            if (!claimed) {
                return@withContext FirmwareLoadOutcome.Failed("claimInterface(0, force=true) returned false", null)
            }
            claimedInterface = intf0

            // Following init.c: mt7601u_init_hardware() -> mt7601u_chip_onoff(dev, true, false) -> mt7601u_wait_asic_ready()
            log(
                LogLevel.STEP,
                "Step 3.2: Hardware power-on (init.c: mt7601u_chip_onoff(true, false) & wait_asic_ready)",
                null,
            )

            val macPre = readRegister(connection, "MT_MAC_CSR0", Mt7601uProtocol.MT_MAC_CSR0, log = log)
            if (macPre.decodedValue == null || macPre.decodedValue == 0 || macPre.decodedValue == -1) {
                return@withContext FirmwareLoadOutcome.Failed("MT_MAC_CSR0 not ready (${macPre.valueHex()})", macPre.error)
            }

            // mt7601u_chip_onoff(dev, true, false):
            // val = mt7601u_rr(dev, MT_WLAN_FUN_CTRL); mt7601u_wr(dev, MT_WLAN_FUN_CTRL, val); udelay(20);
            val funCtrlRead = readRegister(connection, "MT_WLAN_FUN_CTRL", Mt7601uProtocol.MT_WLAN_FUN_CTRL, log = log)
            val funCtrlInitial = funCtrlRead.decodedValue
                ?: return@withContext FirmwareLoadOutcome.Failed("Failed reading MT_WLAN_FUN_CTRL (0x0080)", funCtrlRead.error)
            if (!writeReg32(connection, "MT_WLAN_FUN_CTRL", Mt7601uProtocol.MT_WLAN_FUN_CTRL, funCtrlInitial, log = log)) {
                return@withContext FirmwareLoadOutcome.Failed("Failed writing MT_WLAN_FUN_CTRL (0x0080)", null)
            }
            delay(1)

            // mt7601u_set_wlan_state(dev, val, true): enable WLAN_EN | WLAN_CLK_EN
            val funCtrlEnabled = funCtrlInitial or
                Mt7601uProtocol.MT_WLAN_FUN_CTRL_WLAN_EN or
                Mt7601uProtocol.MT_WLAN_FUN_CTRL_WLAN_CLK_EN
            if (!writeReg32(connection, "MT_WLAN_FUN_CTRL (+WLAN_EN|CLK_EN)", Mt7601uProtocol.MT_WLAN_FUN_CTRL, funCtrlEnabled, log = log)) {
                return@withContext FirmwareLoadOutcome.Failed("Failed enabling WLAN clock/power in MT_WLAN_FUN_CTRL", null)
            }
            delay(1)

            var xtalPllReady = false
            for (attempt in 1..200) {
                val cmb = readRegister(
                    connection = connection,
                    registerName = "MT_CMB_CTRL (poll #$attempt)",
                    offset = Mt7601uProtocol.MT_CMB_CTRL,
                    logSuccess = attempt == 1,
                    log = log,
                )
                val v = cmb.decodedValue
                if (v != null &&
                    (v and Mt7601uProtocol.MT_CMB_CTRL_XTAL_RDY) != 0 &&
                    (v and Mt7601uProtocol.MT_CMB_CTRL_PLL_LD) != 0
                ) {
                    log(
                        LogLevel.INFO,
                        "MT_CMB_CTRL (0x0020) = ${cmb.valueHex()} -> XTAL_RDY & PLL_LD ready (poll #$attempt)",
                        null,
                    )
                    xtalPllReady = true
                    break
                }
                delay(1)
            }
            if (!xtalPllReady) {
                log(LogLevel.WARN, "PLL and XTAL check did not report ready within 200 polls (continuing per init.c)", null)
            }

            // Following mcu.c: mt7601u_load_firmware() verbatim
            log(
                LogLevel.STEP,
                "Step 3.3: Executing mt7601u_load_firmware() register sequence (mcu.c)",
                null,
            )

            val dmaBulkBits = Mt7601uProtocol.MT_USB_DMA_CFG_RX_BULK_EN or
                Mt7601uProtocol.MT_USB_DMA_CFG_TX_BULK_EN

            // Line 316: mt7601u_wr(dev, MT_USB_DMA_CFG, (RX_BULK_EN | TX_BULK_EN));
            if (!writeReg32(connection, "MT_USB_DMA_CFG", Mt7601uProtocol.MT_USB_DMA_CFG, dmaBulkBits, log = log)) {
                return@withContext FirmwareLoadOutcome.Failed("Failed writing MT_USB_DMA_CFG", null)
            }

            // Line 319: if (firmware_running(dev)) return ...
            val preCheck = readRegister(
                connection = connection,
                registerName = "MT_MCU_COM_REG0 (firmware_running)",
                offset = Mt7601uProtocol.MT_MCU_COM_REG0,
                log = log,
            )
            if (preCheck.decodedValue == 1) {
                log(
                    LogLevel.SUCCESS,
                    "Chip reports firmware already running (MT_MCU_COM_REG0 == 0x00000001)!",
                    "Skipping reset & upload per mt7601u_load_firmware().",
                )
                return@withContext FirmwareLoadOutcome.Completed(running = true, comReg0Value = 1)
            }

            // Line 358: mt7601u_wr(dev, 0x94c, 0);
            if (!writeReg32(connection, "REG_0x094C (literal in mcu.c)", Mt7601uProtocol.MT_MCU_INIT_REG_094C, 0, log = log)) {
                return@withContext FirmwareLoadOutcome.Failed("Failed writing 0x094C = 0x00000000", null)
            }
            // Line 359: mt7601u_wr(dev, MT_FCE_PSE_CTRL, 0);
            if (!writeReg32(connection, "MT_FCE_PSE_CTRL", Mt7601uProtocol.MT_FCE_PSE_CTRL, 0, log = log)) {
                return@withContext FirmwareLoadOutcome.Failed("Failed writing MT_FCE_PSE_CTRL (0x0800) = 0", null)
            }

            // Line 361-362: mt7601u_vendor_reset(dev); msleep(5);
            if (skipVendorReset) {
                log(
                    LogLevel.WARN,
                    "Step 3.3 [UNSURE]: Skipping MT_VEND_DEV_MODE_RESET (0x0001) per toggle",
                    "Testing known Linux mt7601u quirk where vendor_reset may wedge newer silicon.",
                )
            } else {
                val resetRet = controlTransferOutWithRetry(
                    connection = connection,
                    label = "MT_VEND_DEV_MODE_RESET",
                    req = Mt7601uProtocol.MT_VEND_DEV_MODE,
                    wValue = Mt7601uProtocol.MT_VEND_DEV_MODE_RESET,
                    wIndex = 0x0000,
                    data = null,
                    log = log,
                )
                if (resetRet < 0) {
                    return@withContext FirmwareLoadOutcome.Failed("mt7601u_vendor_reset failed (ret=$resetRet)", null)
                }
                delay(5)
            }

            // Line 364-367:
            // mt7601u_wr(dev, 0xa44, 0);
            // mt7601u_wr(dev, 0x230, 0x84210);
            // mt7601u_wr(dev, 0x400, 0x80c00);
            // mt7601u_wr(dev, 0x800, 1);
            if (!writeReg32(connection, "REG_0x0A44 (literal in mcu.c)", Mt7601uProtocol.MT_MCU_INIT_REG_0A44, 0, log = log)) {
                return@withContext FirmwareLoadOutcome.Failed("Failed writing 0x0A44 = 0x00000000", null)
            }
            if (!writeReg32(connection, "MT_FCE_DMA_ADDR (0x0230 literal in mcu.c)", Mt7601uProtocol.MT_FCE_DMA_ADDR, Mt7601uProtocol.MT_FCE_DMA_ADDR_INIT_VAL, log = log)) {
                return@withContext FirmwareLoadOutcome.Failed("Failed writing MT_FCE_DMA_ADDR (0x0230) = 0x00084210", null)
            }
            if (!writeReg32(connection, "MT_PBF_SYS_CTRL (0x0400 literal in mcu.c)", Mt7601uProtocol.MT_PBF_SYS_CTRL, Mt7601uProtocol.MT_PBF_SYS_CTRL_INIT_VAL, log = log)) {
                return@withContext FirmwareLoadOutcome.Failed("Failed writing MT_PBF_SYS_CTRL (0x0400) = 0x00080C00", null)
            }
            if (!writeReg32(connection, "MT_FCE_PSE_CTRL (0x0800 literal in mcu.c)", Mt7601uProtocol.MT_FCE_PSE_CTRL, 1, log = log)) {
                return@withContext FirmwareLoadOutcome.Failed("Failed writing MT_FCE_PSE_CTRL (0x0800) = 1", null)
            }

            // Line 369-372: mt7601u_rmw(dev, MT_PBF_CFG, 0, TX0Q_EN | TX1Q_EN | TX2Q_EN | TX3Q_EN);
            val curPbfCfg = readRegister(
                connection = connection,
                registerName = "MT_PBF_CFG",
                offset = Mt7601uProtocol.MT_PBF_CFG,
                log = log,
            )
            if (curPbfCfg.decodedValue == null) {
                return@withContext FirmwareLoadOutcome.Failed("Failed reading MT_PBF_CFG (0x0404)", curPbfCfg.error)
            }
            val nextPbfCfg = curPbfCfg.decodedValue or Mt7601uProtocol.MT_PBF_CFG_TXQ_EN_MASK
            if (!writeReg32(connection, "MT_PBF_CFG (+TX0Q..TX3Q)", Mt7601uProtocol.MT_PBF_CFG, nextPbfCfg, log = log)) {
                return@withContext FirmwareLoadOutcome.Failed("Failed writing MT_PBF_CFG (0x0404)", null)
            }

            // Line 374: mt7601u_wr(dev, MT_FCE_PSE_CTRL, 1);
            if (!writeReg32(connection, "MT_FCE_PSE_CTRL", Mt7601uProtocol.MT_FCE_PSE_CTRL, 1, log = log)) {
                return@withContext FirmwareLoadOutcome.Failed("Failed writing MT_FCE_PSE_CTRL (0x0800) = 1", null)
            }

            // Line 376-380: MT_USB_DMA_CFG + TX_CLR toggle
            if (!writeReg32(connection, "MT_USB_DMA_CFG", Mt7601uProtocol.MT_USB_DMA_CFG, dmaBulkBits, log = log)) {
                return@withContext FirmwareLoadOutcome.Failed("Failed writing MT_USB_DMA_CFG (0x0238)", null)
            }
            val curDmaCfg = readRegister(connection, "MT_USB_DMA_CFG", Mt7601uProtocol.MT_USB_DMA_CFG, log = log)
            if (curDmaCfg.decodedValue == null) {
                return@withContext FirmwareLoadOutcome.Failed("Failed reading MT_USB_DMA_CFG (0x0238)", curDmaCfg.error)
            }
            val withClr = curDmaCfg.decodedValue or Mt7601uProtocol.MT_USB_DMA_CFG_TX_CLR
            if (!writeReg32(connection, "MT_USB_DMA_CFG (+TX_CLR)", Mt7601uProtocol.MT_USB_DMA_CFG, withClr, log = log)) {
                return@withContext FirmwareLoadOutcome.Failed("Failed setting MT_USB_DMA_CFG_TX_CLR", null)
            }
            val withoutClr = withClr and Mt7601uProtocol.MT_USB_DMA_CFG_TX_CLR.inv()
            if (!writeReg32(connection, "MT_USB_DMA_CFG (-TX_CLR)", Mt7601uProtocol.MT_USB_DMA_CFG, withoutClr, log = log)) {
                return@withContext FirmwareLoadOutcome.Failed("Failed clearing MT_USB_DMA_CFG_TX_CLR", null)
            }

            // Line 382-389: FCE TX FS & PDMA setup
            if (!writeReg32(connection, "MT_TX_CPU_FROM_FCE_BASE_PTR", Mt7601uProtocol.MT_TX_CPU_FROM_FCE_BASE_PTR, Mt7601uProtocol.MT_TX_CPU_FROM_FCE_BASE_PTR_VAL, log = log)) {
                return@withContext FirmwareLoadOutcome.Failed("Failed writing MT_TX_CPU_FROM_FCE_BASE_PTR (0x09A0)", null)
            }
            if (!writeReg32(connection, "MT_TX_CPU_FROM_FCE_MAX_COUNT", Mt7601uProtocol.MT_TX_CPU_FROM_FCE_MAX_COUNT, Mt7601uProtocol.MT_TX_CPU_FROM_FCE_MAX_COUNT_VAL, log = log)) {
                return@withContext FirmwareLoadOutcome.Failed("Failed writing MT_TX_CPU_FROM_FCE_MAX_COUNT (0x09A4)", null)
            }
            if (!writeReg32(connection, "MT_FCE_PDMA_GLOBAL_CONF", Mt7601uProtocol.MT_FCE_PDMA_GLOBAL_CONF, Mt7601uProtocol.MT_FCE_PDMA_GLOBAL_CONF_VAL, log = log)) {
                return@withContext FirmwareLoadOutcome.Failed("Failed writing MT_FCE_PDMA_GLOBAL_CONF (0x09C4)", null)
            }
            if (!writeReg32(connection, "MT_FCE_SKIP_FS", Mt7601uProtocol.MT_FCE_SKIP_FS, Mt7601uProtocol.MT_FCE_SKIP_FS_VAL, log = log)) {
                return@withContext FirmwareLoadOutcome.Failed("Failed writing MT_FCE_SKIP_FS (0x0A6C)", null)
            }

            // Pre-upload diagnostic read-only snapshot (verified regs from regs.h/mcu.h)
            readRegister(connection, "PRE_DMA MT_USB_DMA_CFG", Mt7601uProtocol.MT_USB_DMA_CFG, log = log)
            readRegister(connection, "PRE_DMA MT_PBF_SYS_CTRL", Mt7601uProtocol.MT_PBF_SYS_CTRL, log = log)
            readRegister(connection, "PRE_DMA MT_PBF_CFG", Mt7601uProtocol.MT_PBF_CFG, log = log)
            readRegister(connection, "PRE_DMA MT_FCE_PSE_CTRL", Mt7601uProtocol.MT_FCE_PSE_CTRL, log = log)
            readRegister(connection, "PRE_DMA MT_TX_CPU_FROM_FCE_BASE_PTR", Mt7601uProtocol.MT_TX_CPU_FROM_FCE_BASE_PTR, log = log)
            readRegister(connection, "PRE_DMA MT_TX_CPU_FROM_FCE_MAX_COUNT", Mt7601uProtocol.MT_TX_CPU_FROM_FCE_MAX_COUNT, log = log)
            readRegister(connection, "PRE_DMA MT_TX_CPU_FROM_FCE_CPU_DESC_IDX", Mt7601uProtocol.MT_TX_CPU_FROM_FCE_CPU_DESC_IDX, log = log)
            readRegister(connection, "PRE_DMA MT_FCE_PDMA_GLOBAL_CONF", Mt7601uProtocol.MT_FCE_PDMA_GLOBAL_CONF, log = log)
            readRegister(connection, "PRE_DMA MT_FCE_SKIP_FS", Mt7601uProtocol.MT_FCE_SKIP_FS, log = log)
            readRegister(connection, "PRE_DMA MT_MCU_COM_REG0", Mt7601uProtocol.MT_MCU_COM_REG0, log = log)
            readRegister(connection, "PRE_DMA MT_MCU_COM_REG1", Mt7601uProtocol.MT_MCU_COM_REG1, log = log)
            readRegister(connection, "PRE_DMA MT_FCE_DMA_ADDR", Mt7601uProtocol.MT_FCE_DMA_ADDR, log = log)
            readRegister(connection, "PRE_DMA MT_FCE_DMA_LEN", Mt7601uProtocol.MT_FCE_DMA_LEN, log = log)

            val chunkSizeNote = if (maxChunkPayload == Mt7601uProtocol.MCU_FW_URB_MAX_PAYLOAD) {
                "chunkMax=$maxChunkPayload B (0x%04X, verbatim mcu.c MCU_FW_URB_MAX_PAYLOAD)".format(maxChunkPayload)
            } else {
                "UNSURE chunkMax=$maxChunkPayload B (0x%04X, mcu.c max=0x3800)".format(maxChunkPayload)
            }

            // Line 391: mt7601u_upload_firmware(dev, fw) -> ILM to 0x40 & DLM to 0x80000
            log(
                LogLevel.STEP,
                "Step 3.4: Uploading ILM (${fw.ilmBody.size} B -> 0x40) & DLM (${fw.dlmBody.size} B -> 0x80000)",
                "TXD from dma.h: MT_TXD_INFO_TYPE=DMA_PACKET(0), MT_TXD_INFO_D_PORT=CPU_TX_PORT(2) | $chunkSizeNote",
            )

            val ilmFailure = uploadSegment(
                connection = connection,
                epOut = epOutInband,
                segmentName = "ILM",
                data = fw.ilmBody,
                baseDstAddr = Mt7601uProtocol.MT_MCU_IVB_SIZE,
                maxChunkPayload = maxChunkPayload,
                useUsbRequestUrb = useUsbRequestUrb,
                log = log,
            )
            if (ilmFailure != null) return@withContext ilmFailure

            val dlmFailure = uploadSegment(
                connection = connection,
                epOut = epOutInband,
                segmentName = "DLM",
                data = fw.dlmBody,
                baseDstAddr = Mt7601uProtocol.MT_MCU_DLM_OFFSET,
                maxChunkPayload = maxChunkPayload,
                useUsbRequestUrb = useUsbRequestUrb,
                log = log,
            )
            if (dlmFailure != null) return@withContext dlmFailure

            // Send IVB (64 bytes) via MT_VEND_DEV_MODE wValue=0x12
            log(
                LogLevel.STEP,
                "Step 3.5: Sending IVB (${fw.ivb.size} bytes) via MT_VEND_DEV_MODE (wValue=0x0012)",
                null,
            )
            val ivbRet = controlTransferOutWithRetry(
                connection = connection,
                label = "IVB (MT_VEND_DEV_MODE wValue=0x0012)",
                req = Mt7601uProtocol.MT_VEND_DEV_MODE,
                wValue = Mt7601uProtocol.MT_VEND_DEV_MODE_IVB,
                wIndex = 0x0000,
                data = fw.ivb,
                log = log,
            )
            if (ivbRet < 0) {
                return@withContext FirmwareLoadOutcome.Failed("IVB upload controlTransfer failed (ret=$ivbRet)", null)
            }

            // Poll firmware_running() -> MT_MCU_COM_REG0 (0x0730) == 1 up to 100 x 10ms
            log(
                LogLevel.STEP,
                "Step 3.6: Polling MT_MCU_COM_REG0 (0x0730) for firmware_running() == 1...",
                null,
            )
            var running = false
            var lastReg0: Int? = null
            for (attempt in 1..Mt7601uProtocol.FIRMWARE_RUNNING_POLL_ATTEMPTS) {
                val reg0 = readRegister(
                    connection = connection,
                    registerName = "MT_MCU_COM_REG0 (poll #$attempt)",
                    offset = Mt7601uProtocol.MT_MCU_COM_REG0,
                    logSuccess = attempt == 1 || attempt == Mt7601uProtocol.FIRMWARE_RUNNING_POLL_ATTEMPTS,
                    log = log,
                )
                lastReg0 = reg0.decodedValue
                if (reg0.decodedValue == 1) {
                    log(
                        LogLevel.RX,
                        "READ MT_MCU_COM_REG0 (0x0730) = 0x00000001 at poll #$attempt",
                        null,
                    )
                    running = true
                    break
                }
                delay(Mt7601uProtocol.FIRMWARE_RUNNING_POLL_INTERVAL_MS)
            }

            if (running) {
                log(
                    LogLevel.SUCCESS,
                    "Firmware running! (MT_MCU_COM_REG0 == 0x00000001)",
                    "Firmware load complete. No WiFi scan/connect/network code executed.",
                )
            } else {
                log(
                    LogLevel.WARN,
                    "Timed out waiting for firmware_running == 1 (last MT_MCU_COM_REG0=${lastReg0?.let { Mt7601uProtocol.formatU32Hex(it) } ?: "N/A"})",
                    "Verify chip response logs above.",
                )
            }

            FirmwareLoadOutcome.Completed(running = running, comReg0Value = lastReg0)
        } catch (e: Exception) {
            FirmwareLoadOutcome.Failed(
                message = "Firmware upload exception: ${e.message ?: e::class.java.simpleName}",
                detail = e.stackTraceToString().take(400),
            )
        } finally {
            if (connection != null && claimedInterface != null) {
                val released = runCatching { connection.releaseInterface(claimedInterface) }.getOrNull()
                log(LogLevel.INFO, "releaseInterface(0) -> $released", null)
            }
            if (connection != null) {
                runCatching { connection.close() }
                log(LogLevel.INFO, "UsbDeviceConnection closed", null)
            }
        }
    }

    suspend fun checkFirmwareRunning(
        manager: UsbManager,
        device: UsbDevice,
        log: (LogLevel, String, String?) -> Unit,
    ): FirmwareRunningCheckOutcome = withContext(Dispatchers.IO) {
        var connection: UsbDeviceConnection? = null
        var intf: UsbInterface? = null
        try {
            intf = device.getInterface(0)
            connection = manager.openDevice(device)
                ?: return@withContext FirmwareRunningCheckOutcome.Failed("openDevice() returned null", null)
            val claimed = connection.claimInterface(intf, true)
            log(LogLevel.STEP, "claimInterface(0, force=true) -> $claimed", null)
            if (!claimed) {
                return@withContext FirmwareRunningCheckOutcome.Failed("claimInterface(0, force=true) failed", null)
            }

            val reg0 = readRegister(
                connection = connection,
                registerName = "MT_MCU_COM_REG0",
                offset = Mt7601uProtocol.MT_MCU_COM_REG0,
                log = log,
            )
            val running = reg0.decodedValue == 1
            log(
                if (running) LogLevel.SUCCESS else LogLevel.WARN,
                "firmware_running() check: MT_MCU_COM_REG0=${reg0.valueHex()} -> running=$running",
                null,
            )
            FirmwareRunningCheckOutcome.Checked(running = running, comReg0Value = reg0.decodedValue)
        } catch (e: Exception) {
            FirmwareRunningCheckOutcome.Failed("firmware_running() check exception: ${e.message}", null)
        } finally {
            if (connection != null && intf != null) {
                runCatching { connection.releaseInterface(intf) }
            }
            runCatching { connection?.close() }
        }
    }

    private suspend fun uploadSegment(
        connection: UsbDeviceConnection,
        epOut: UsbEndpoint,
        segmentName: String,
        data: ByteArray,
        baseDstAddr: Int,
        maxChunkPayload: Int,
        useUsbRequestUrb: Boolean,
        log: (LogLevel, String, String?) -> Unit,
    ): FirmwareLoadOutcome.Failed? {
        var offset = 0
        var chunkIndex = 0
        while (offset < data.size) {
            chunkIndex++
            val chunkLen = minOf(maxChunkPayload, data.size - offset)
            val chunk = data.copyOfRange(offset, offset + chunkLen)
            val dstAddr = baseDstAddr + offset

            val failure = sendSingleChunk(
                connection = connection,
                epOut = epOut,
                chunkLabel = "$segmentName chunk #$chunkIndex",
                chunk = chunk,
                dstAddr = dstAddr,
                useUsbRequestUrb = useUsbRequestUrb,
                readPostSnapshot = (chunkIndex == 1 && segmentName == "ILM"),
                log = log,
            )
            if (failure != null) return failure

            offset += chunkLen
        }
        log(LogLevel.SUCCESS, "$segmentName segment uploaded (${data.size} B in $chunkIndex chunk(s))", null)
        return null
    }

    private suspend fun sendSingleChunk(
        connection: UsbDeviceConnection,
        epOut: UsbEndpoint,
        chunkLabel: String,
        chunk: ByteArray,
        dstAddr: Int,
        useUsbRequestUrb: Boolean,
        readPostSnapshot: Boolean,
        log: (LogLevel, String, String?) -> Unit,
    ): FirmwareLoadOutcome.Failed? {
        val lenAligned = Mt7601uProtocol.roundUp4(chunk.size)
        val packet = Mt7601uProtocol.buildDmaFwChunkPacket(chunk)
        val txdWord = Mt7601uProtocol.decodeLe32(packet, 0)

        log(
            LogLevel.STEP,
            "$chunkLabel: len=${chunk.size} B (aligned=$lenAligned B, pkt=${packet.size} B) -> dst=0x%08X, TXD=0x%08X".format(
                dstAddr,
                txdWord,
            ),
            null,
        )

        // 1) MT_FCE_DMA_ADDR = dstAddr via MT_VEND_WRITE_FCE (0x42)
        if (!writeVendorSingle(
                connection = connection,
                req = Mt7601uProtocol.MT_VEND_WRITE_FCE,
                reqLabel = "MT_VEND_WRITE_FCE",
                regName = "MT_FCE_DMA_ADDR",
                offset = Mt7601uProtocol.MT_FCE_DMA_ADDR,
                value32 = dstAddr,
                log = log,
            )
        ) {
            return FirmwareLoadOutcome.Failed("$chunkLabel: failed writing MT_FCE_DMA_ADDR", null)
        }

        // 2) MT_FCE_DMA_LEN = (lenAligned << 16) via MT_VEND_WRITE_FCE (0x42)
        val dmaLenVal = lenAligned shl 16
        if (!writeVendorSingle(
                connection = connection,
                req = Mt7601uProtocol.MT_VEND_WRITE_FCE,
                reqLabel = "MT_VEND_WRITE_FCE",
                regName = "MT_FCE_DMA_LEN",
                offset = Mt7601uProtocol.MT_FCE_DMA_LEN,
                value32 = dmaLenVal,
                log = log,
            )
        ) {
            return FirmwareLoadOutcome.Failed("$chunkLabel: failed writing MT_FCE_DMA_LEN", null)
        }

        // 3) Bulk OUT on MT_EP_OUT_INBAND_CMD (1000ms timeout per mcu.c)
        val bulkRet = sendBulkOutPacket(
            connection = connection,
            epOut = epOut,
            packet = packet,
            chunkLabel = chunkLabel,
            useUsbRequestUrb = useUsbRequestUrb,
            log = log,
        )
        if (bulkRet != packet.size) {
            return FirmwareLoadOutcome.Failed(
                "$chunkLabel bulk OUT failed (ret=$bulkRet, expected=${packet.size})",
                null,
            )
        }

        // 4) Increment MT_TX_CPU_FROM_FCE_CPU_DESC_IDX (0x09A8)
        val descRead = readRegister(
            connection = connection,
            registerName = "MT_TX_CPU_FROM_FCE_CPU_DESC_IDX",
            offset = Mt7601uProtocol.MT_TX_CPU_FROM_FCE_CPU_DESC_IDX,
            log = log,
        )
        if (descRead.decodedValue == null) {
            return FirmwareLoadOutcome.Failed(
                "$chunkLabel: failed reading MT_TX_CPU_FROM_FCE_CPU_DESC_IDX",
                descRead.error,
            )
        }
        val nextIdx = descRead.decodedValue + 1
        if (!writeReg32(
                connection = connection,
                regName = "MT_TX_CPU_FROM_FCE_CPU_DESC_IDX",
                offset = Mt7601uProtocol.MT_TX_CPU_FROM_FCE_CPU_DESC_IDX,
                value32 = nextIdx,
                log = log,
            )
        ) {
            return FirmwareLoadOutcome.Failed(
                "$chunkLabel: failed writing MT_TX_CPU_FROM_FCE_CPU_DESC_IDX",
                null,
            )
        }

        // 5) Poll MT_MCU_COM_REG1 (0x0734) for BIT(31) up to 500ms
        val deadlineMs = System.currentTimeMillis() + Mt7601uProtocol.MCU_POLL_TIMEOUT_MS
        var ready = false
        var reg1PollCount = 0
        while (true) {
            reg1PollCount++
            val reg1 = readRegister(
                connection = connection,
                registerName = "MT_MCU_COM_REG1 (poll #$reg1PollCount)",
                offset = Mt7601uProtocol.MT_MCU_COM_REG1,
                logSuccess = reg1PollCount == 1,
                log = log,
            )
            val v = reg1.decodedValue
            if (v != null && (v and Mt7601uProtocol.MT_MCU_COM_REG1_FW_READY_BIT) != 0) {
                log(
                    LogLevel.RX,
                    "MT_MCU_COM_REG1 (0x0734) = ${reg1.valueHex()} -> BIT(31) ACK (poll #$reg1PollCount)",
                    null,
                )
                ready = true
                break
            }
            if (System.currentTimeMillis() >= deadlineMs) break
            delay(10)
        }
        if (!ready) {
            return FirmwareLoadOutcome.Failed(
                "$chunkLabel: timed out waiting for MT_MCU_COM_REG1 BIT(31)",
                "MCU did not acknowledge chunk within ${Mt7601uProtocol.MCU_POLL_TIMEOUT_MS}ms.",
            )
        }

        if (readPostSnapshot) {
            readRegister(
                connection = connection,
                registerName = "POST_CHUNK1 MT_FCE_DMA_LEN",
                offset = Mt7601uProtocol.MT_FCE_DMA_LEN,
                log = log,
            )
            readRegister(
                connection = connection,
                registerName = "POST_CHUNK1 MT_USB_DMA_CFG",
                offset = Mt7601uProtocol.MT_USB_DMA_CFG,
                log = log,
            )
            readRegister(
                connection = connection,
                registerName = "POST_CHUNK1 MT_FCE_PSE_CTRL",
                offset = Mt7601uProtocol.MT_FCE_PSE_CTRL,
                log = log,
            )
        }

        return null
    }

    private fun sendBulkOutPacket(
        connection: UsbDeviceConnection,
        epOut: UsbEndpoint,
        packet: ByteArray,
        chunkLabel: String,
        useUsbRequestUrb: Boolean,
        log: (LogLevel, String, String?) -> Unit,
    ): Int {
        if (!useUsbRequestUrb) {
            val bulkRet = connection.bulkTransfer(
                epOut,
                packet,
                packet.size,
                Mt7601uProtocol.MCU_FW_URB_TIMEOUT_MS,
            )
            log(
                if (bulkRet == packet.size) LogLevel.TX else LogLevel.ERROR,
                "$chunkLabel bulkTransfer OUT ep 0x%02X -> $bulkRet / ${packet.size} B".format(epOut.address),
                null,
            )
            return bulkRet
        }

        val request = UsbRequest()
        try {
            if (!request.initialize(connection, epOut)) {
                log(LogLevel.ERROR, "$chunkLabel UsbRequest.initialize() returned false", null)
                return -1
            }
            val directBuffer = ByteBuffer.allocateDirect(packet.size).apply {
                put(packet)
                flip()
            }
            val queued = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                request.queue(directBuffer)
            } else {
                @Suppress("DEPRECATION")
                request.queue(directBuffer, packet.size)
            }
            if (!queued) {
                log(LogLevel.ERROR, "$chunkLabel UsbRequest.queue() returned false", null)
                return -1
            }
            val completed = try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    connection.requestWait(Mt7601uProtocol.MCU_FW_URB_TIMEOUT_MS.toLong())
                } else {
                    connection.requestWait()
                }
            } catch (te: TimeoutException) {
                runCatching { request.cancel() }
                log(
                    LogLevel.ERROR,
                    "$chunkLabel UsbRequest.requestWait timed out (${Mt7601uProtocol.MCU_FW_URB_TIMEOUT_MS}ms)",
                    te.message,
                )
                return -1
            }
            if (completed != request) {
                log(
                    LogLevel.ERROR,
                    "$chunkLabel UsbRequest.requestWait returned ${if (completed == null) "null" else "mismatched request"}",
                    null,
                )
                return -1
            }
            val sent = directBuffer.position()
            log(
                if (sent == packet.size) LogLevel.TX else LogLevel.ERROR,
                "$chunkLabel UsbRequest OUT ep 0x%02X -> $sent / ${packet.size} B (URB)".format(epOut.address),
                null,
            )
            return sent
        } finally {
            runCatching { request.close() }
        }
    }

    private suspend fun readRegister(
        connection: UsbDeviceConnection,
        registerName: String,
        offset: Int,
        logSuccess: Boolean = true,
        log: (LogLevel, String, String?) -> Unit,
    ): Mt7601uRegisterRead {
        val buf = ByteArray(Mt7601uProtocol.MT_VEND_BUF_SIZE)
        var ret = -1
        for (attempt in 1..Mt7601uProtocol.MT_VEND_REQ_MAX_RETRY) {
            ret = connection.controlTransfer(
                Mt7601uProtocol.BM_REQUEST_TYPE_VENDOR_IN,
                Mt7601uProtocol.MT_VEND_MULTI_READ,
                0x0000,
                offset,
                buf,
                Mt7601uProtocol.MT_VEND_BUF_SIZE,
                Mt7601uProtocol.MT_VEND_REQ_TOUT_MS,
            )
            if (ret >= 0) break
            log(
                LogLevel.WARN,
                "controlTransfer IN: $registerName attempt $attempt/${Mt7601uProtocol.MT_VEND_REQ_MAX_RETRY} -> ret=$ret",
                "bmRequestType=0xC0, bRequest=0x07, wValue=0x0000, wIndex=0x%04X, len=4".format(offset),
            )
            if (attempt < Mt7601uProtocol.MT_VEND_REQ_MAX_RETRY) {
                delay(Mt7601uProtocol.MT_VEND_RETRY_DELAY_MS)
            }
        }

        if (ret < 0) {
            val err = "$registerName controlTransfer IN returned $ret after ${Mt7601uProtocol.MT_VEND_REQ_MAX_RETRY} tries"
            log(
                LogLevel.ERROR,
                err,
                "bmRequestType=0xC0, bRequest=0x07, wValue=0x0000, wIndex=0x%04X, len=4".format(offset),
            )
            return Mt7601uRegisterRead(
                registerName = registerName,
                offset = offset,
                bytesReturned = ret,
                rawBytes = null,
                decodedValue = null,
                error = err,
            )
        }

        val rawSlice = buf.copyOfRange(0, ret.coerceAtMost(buf.size))
        if (ret != Mt7601uProtocol.MT_VEND_BUF_SIZE) {
            val err = "$registerName wrong read size: $ret bytes (expected 4), raw=${ScsiBotProtocol.formatHex(rawSlice)}"
            log(LogLevel.ERROR, err, null)
            return Mt7601uRegisterRead(
                registerName = registerName,
                offset = offset,
                bytesReturned = ret,
                rawBytes = rawSlice,
                decodedValue = null,
                error = err,
            )
        }

        val value = Mt7601uProtocol.decodeLe32(rawSlice)
        val valueHex = Mt7601uProtocol.formatU32Hex(value)
        val rawHex = ScsiBotProtocol.formatHex(rawSlice)
        if (logSuccess) {
            log(
                LogLevel.RX,
                "controlTransfer IN: $registerName (0x%04X) = $valueHex (ret=$ret)".format(offset),
                "bmRequestType=0xC0, bRequest=0x07, wValue=0x0000, wIndex=0x%04X | Raw LE: $rawHex".format(offset),
            )
        }
        return Mt7601uRegisterRead(
            registerName = registerName,
            offset = offset,
            bytesReturned = ret,
            rawBytes = rawSlice,
            decodedValue = value,
        )
    }

    private suspend fun writeReg32(
        connection: UsbDeviceConnection,
        regName: String,
        offset: Int,
        value32: Int,
        log: (LogLevel, String, String?) -> Unit,
    ): Boolean = writeVendorSingle(
        connection = connection,
        req = Mt7601uProtocol.MT_VEND_WRITE,
        reqLabel = "MT_VEND_WRITE",
        regName = regName,
        offset = offset,
        value32 = value32,
        log = log,
    )

    private suspend fun writeVendorSingle(
        connection: UsbDeviceConnection,
        req: Int,
        reqLabel: String,
        regName: String,
        offset: Int,
        value32: Int,
        log: (LogLevel, String, String?) -> Unit,
    ): Boolean {
        val lo16 = value32 and 0xFFFF
        val hi16 = (value32 ushr 16) and 0xFFFF

        val retLo = controlTransferOutWithRetry(
            connection = connection,
            label = "WRITE $regName[lo] (addr=0x%04X, val=0x%08X, $reqLabel)".format(offset, value32),
            req = req,
            wValue = lo16,
            wIndex = offset,
            data = null,
            log = log,
        )
        if (retLo < 0) return false

        val retHi = controlTransferOutWithRetry(
            connection = connection,
            label = "WRITE $regName[hi] (addr=0x%04X, val=0x%08X, $reqLabel)".format(offset + 2, value32),
            req = req,
            wValue = hi16,
            wIndex = offset + 2,
            data = null,
            log = log,
        )
        return retHi >= 0
    }

    private suspend fun controlTransferOutWithRetry(
        connection: UsbDeviceConnection,
        label: String,
        req: Int,
        wValue: Int,
        wIndex: Int,
        data: ByteArray?,
        log: (LogLevel, String, String?) -> Unit,
    ): Int {
        val len = data?.size ?: 0
        var lastRet = -1
        for (attempt in 1..Mt7601uProtocol.MT_VEND_REQ_MAX_RETRY) {
            val ret = connection.controlTransfer(
                Mt7601uProtocol.BM_REQUEST_TYPE_VENDOR_OUT,
                req,
                wValue,
                wIndex,
                data,
                len,
                Mt7601uProtocol.MT_VEND_REQ_TOUT_MS,
            )
            lastRet = ret
            if (ret >= 0) {
                val extra = if (data != null && data.isNotEmpty()) {
                    "\nPayload[0..15]: ${ScsiBotProtocol.formatHex(data.copyOfRange(0, minOf(16, data.size)))}"
                } else {
                    ""
                }
                log(
                    LogLevel.TX,
                    "$label -> ret=$ret (try #$attempt)",
                    "bmRequestType=0x40, bRequest=0x%02X, wValue=0x%04X, wIndex=0x%04X, len=%d%s".format(
                        req,
                        wValue,
                        wIndex,
                        len,
                        extra,
                    ),
                )
                return ret
            }
            log(
                LogLevel.WARN,
                "$label attempt #$attempt/${Mt7601uProtocol.MT_VEND_REQ_MAX_RETRY} failed -> ret=$ret",
                "bmRequestType=0x40, bRequest=0x%02X, wValue=0x%04X, wIndex=0x%04X, len=%d".format(
                    req,
                    wValue,
                    wIndex,
                    len,
                ),
            )
            if (attempt < Mt7601uProtocol.MT_VEND_REQ_MAX_RETRY) {
                delay(Mt7601uProtocol.MT_VEND_RETRY_DELAY_MS)
            }
        }
        log(
            LogLevel.ERROR,
            "$label failed after ${Mt7601uProtocol.MT_VEND_REQ_MAX_RETRY} tries -> ret=$lastRet",
            null,
        )
        return lastRet
    }

    private fun findInbandOutEndpoint(intf: UsbInterface): UsbEndpoint? {
        for (i in 0 until intf.endpointCount) {
            val ep = intf.getEndpoint(i)
            if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK &&
                ep.direction == UsbConstants.USB_DIR_OUT
            ) {
                return ep
            }
        }
        return null
    }
}
