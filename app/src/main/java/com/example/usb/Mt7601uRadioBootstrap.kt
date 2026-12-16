package com.example.usb

import android.content.Context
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
 * Standalone MT7601U Steps 1..11 adapter readiness helper used by Mt7601uSessionService
 * during START_STICKY (`intent == null`) recovery when no ViewModel instance exists.
 */
object Mt7601uRadioBootstrap {

    fun findTargetWifiDevice(manager: UsbManager): UsbDevice? =
        manager.deviceList.values.firstOrNull {
            it.vendorId == UsbTargetConstants.TARGET_VID &&
                it.productId == UsbTargetConstants.TARGET_WIFI_PID
        }

    fun findTargetMassStorageDevice(manager: UsbManager): UsbDevice? =
        manager.deviceList.values.firstOrNull {
            it.vendorId == UsbTargetConstants.TARGET_VID &&
                it.productId == UsbTargetConstants.TARGET_MASS_STORAGE_PID
        }

    data class ReadyAdapter(
        val device: UsbDevice,
        val eepromBytes: ByteArray?,
    )

    suspend fun ensureAdapterReadyForSession(
        context: Context,
        manager: UsbManager,
        onStage: (String) -> Unit,
        log: (LogLevel, String, String?) -> Unit,
    ): Result<ReadyAdapter> {
        var wifiDev = findTargetWifiDevice(manager)
        if (wifiDev == null) {
            val massDev = findTargetMassStorageDevice(manager)
                ?: return Result.failure(IllegalStateException("USB dongle not attached"))
            if (!manager.hasPermission(massDev)) {
                return Result.failure(IllegalStateException("USB permission missing for 148F:2878"))
            }
            onStage("Switching dongle from storage mode...")
            val standardCbw = ScsiBotProtocol.buildScsiStartStopCbw(
                tag = 0x00000001,
                immed = false,
                loEj = true,
                start = false,
            )
            val switched = sendScsiSwitch(manager, massDev, standardCbw)
            if (!switched) {
                return Result.failure(IllegalStateException("USB mode switch failed"))
            }
            val deadline = System.currentTimeMillis() + UsbTargetConstants.REENUMERATION_WAIT_MS
            while (System.currentTimeMillis() < deadline) {
                wifiDev = findTargetWifiDevice(manager)
                if (wifiDev != null) break
                delay(250L)
            }
            if (wifiDev == null) {
                return Result.failure(IllegalStateException("Dongle did not re-enumerate to 148F:7601"))
            }
        }

        if (!manager.hasPermission(wifiDev)) {
            return Result.failure(IllegalStateException("USB permission missing for 148F:7601"))
        }

        val quickCheck = probeFirmwareAndBbpReady(manager, wifiDev)
        if (quickCheck.first && quickCheck.second) {
            return Result.success(ReadyAdapter(device = wifiDev, eepromBytes = null))
        }

        val cachedFw = Mt7601uFirmwareStorage.loadCachedFirmware(context)?.getOrNull()
            ?: return Result.failure(IllegalStateException("Firmware mt7601u.bin not cached"))

        if (!quickCheck.first) {
            onStage("Uploading firmware (Step 3/11)...")
            when (
                val fwOutcome = FirmwareLoaderKnownGood.loadFirmware(
                    manager = manager,
                    device = wifiDev,
                    fw = cachedFw.image,
                    chunkPayloadBytes = FirmwareLoaderKnownGood.DEFAULT_CHUNK_PAYLOAD_BYTES,
                    skipVendorReset = FirmwareLoaderKnownGood.DEFAULT_SKIP_VENDOR_RESET,
                    useUsbRequestUrb = FirmwareLoaderKnownGood.DEFAULT_USE_USB_REQUEST_URB,
                    log = log,
                )
            ) {
                is FirmwareLoaderKnownGood.FirmwareLoadOutcome.Completed -> {
                    if (!fwOutcome.running) {
                        return Result.failure(IllegalStateException("Firmware did not start (COM_REG0 != 1)"))
                    }
                }
                is FirmwareLoaderKnownGood.FirmwareLoadOutcome.Failed -> {
                    return Result.failure(IllegalStateException("${fwOutcome.message}: ${fwOutcome.detail}"))
                }
            }
        }

        onStage("Reading EEPROM (Step 4/11)...")
        val eepromRes = when (val res4 = Mt7601uEepromReader.readEepromAndMac(manager, wifiDev, log)) {
            is Mt7601uEepromReader.EepromReadOutcome.Completed -> res4.result
            else -> return Result.failure(IllegalStateException("EEPROM read failed"))
        }

        onStage("Testing MCU (Step 5/11)...")
        when (val res5 = Mt7601uMcuTester.runMcuCommandTest(manager, wifiDev, log)) {
            is Mt7601uMcuTester.McuTestOutcome.Completed -> {
                if (!res5.result.responded) {
                    return Result.failure(IllegalStateException("MCU did not respond"))
                }
            }
            else -> return Result.failure(IllegalStateException("MCU command test failed"))
        }

        onStage("Initializing MAC (Step 6/11)...")
        when (Mt7601uMacInitializer.initMac(manager, wifiDev, eepromRes, log)) {
            is Mt7601uMacInitializer.MacInitOutcome.Completed -> Unit
            else -> return Result.failure(IllegalStateException("MAC init failed"))
        }

        onStage("Checking BBP & WCID (Step 7/11)...")
        when (Mt7601uBbpWcidInitializer.runBbpCheckAndWcidInit(manager, wifiDev, log, log)) {
            is Mt7601uBbpWcidInitializer.BbpWcidOutcome.Completed -> Unit
            else -> return Result.failure(IllegalStateException("BBP/WCID init failed"))
        }

        onStage("Initializing BBP (Step 8/11)...")
        when (Mt7601uBbpInitializer.initBbp(manager, wifiDev, log, log)) {
            is Mt7601uBbpInitializer.BbpInitOutcome.Completed -> Unit
            else -> return Result.failure(IllegalStateException("BBP init failed"))
        }

        onStage("Initializing RF (Step 9/11)...")
        when (Mt7601uRfInitializer.initRf(manager, wifiDev, eepromRes.rawBytes, log, log)) {
            is Mt7601uRfInitializer.RfInitOutcome.Completed -> Unit
            else -> return Result.failure(IllegalStateException("RF init failed"))
        }

        onStage("Calibrating radio (Step 10/11)...")
        when (Mt7601uCalibrator.runCalibration(manager, wifiDev, eepromRes.rawBytes, log, log)) {
            is Mt7601uCalibrator.CalOutcome.Completed -> Unit
            else -> return Result.failure(IllegalStateException("Calibration failed"))
        }

        onStage("RXDC calibration (Step 11/11)...")
        when (
            Mt7601uRxdcCalibrator.runRxdcCalibration(
                manager = manager,
                device = wifiDev,
                eepromBytes = eepromRes.rawBytes,
                log = log,
                fullLog = log,
                onMacRestoreCriticalError = {},
            )
        ) {
            is Mt7601uRxdcCalibrator.RxdcCalOutcome.Completed -> Unit
            else -> return Result.failure(IllegalStateException("RXDC calibration failed"))
        }

        return Result.success(ReadyAdapter(device = wifiDev, eepromBytes = eepromRes.rawBytes))
    }

    private suspend fun probeFirmwareAndBbpReady(
        manager: UsbManager,
        device: UsbDevice,
    ): Pair<Boolean, Boolean> = withContext(Dispatchers.IO) {
        var conn: UsbDeviceConnection? = null
        var claimed: UsbInterface? = null
        try {
            if (device.interfaceCount == 0) return@withContext false to false
            val intf0 = device.getInterface(0)
            conn = manager.openDevice(device) ?: return@withContext false to false
            if (!conn.claimInterface(intf0, true)) return@withContext false to false
            claimed = intf0

            val comReg0 = readReg32(conn, Mt7601uProtocol.MT_MCU_COM_REG0)
            if (comReg0 != 1) return@withContext false to false

            val bbpR0 = readBbpSerial(conn, 0)
            val bbpReady = bbpR0 != null && Mt7601uBbpInitializer.isBbpVersionReady(bbpR0)
            true to bbpReady
        } catch (_: Exception) {
            false to false
        } finally {
            if (conn != null && claimed != null) {
                runCatching { conn.releaseInterface(claimed) }
            }
            runCatching { conn?.close() }
        }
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

    private suspend fun sendScsiSwitch(
        manager: UsbManager,
        device: UsbDevice,
        payload: ByteArray,
    ): Boolean = withContext(Dispatchers.IO) {
        var conn: UsbDeviceConnection? = null
        var claimed: UsbInterface? = null
        try {
            if (device.interfaceCount == 0) return@withContext false
            val intf0 = device.getInterface(0)
            var epOut: UsbEndpoint? = null
            var epIn: UsbEndpoint? = null
            for (i in 0 until intf0.endpointCount) {
                val ep = intf0.getEndpoint(i)
                if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                    if (ep.direction == UsbConstants.USB_DIR_OUT && epOut == null) epOut = ep
                    if (ep.direction == UsbConstants.USB_DIR_IN && epIn == null) epIn = ep
                }
            }
            if (epOut == null || epIn == null) return@withContext false
            conn = manager.openDevice(device) ?: return@withContext false
            if (!conn.claimInterface(intf0, true)) return@withContext false
            claimed = intf0

            val outRet = conn.bulkTransfer(epOut, payload, payload.size, UsbTargetConstants.USB_BULK_TIMEOUT_MS)
            if (outRet != payload.size) return@withContext false

            val rxBuf = ByteArray(epIn.maxPacketSize.coerceAtLeast(512))
            val inRet = conn.bulkTransfer(epIn, rxBuf, rxBuf.size, UsbTargetConstants.USB_BULK_TIMEOUT_MS)
            if (inRet < 0) {
                delay(400L)
                return@withContext findTargetMassStorageDevice(manager) == null || findTargetWifiDevice(manager) != null
            }
            ScsiBotProtocol.parseCsw(rxBuf, inRet)?.isSuccess == true
        } catch (_: Exception) {
            false
        } finally {
            if (conn != null && claimed != null) {
                runCatching { conn.releaseInterface(claimed) }
            }
            runCatching { conn?.close() }
        }
    }
}
