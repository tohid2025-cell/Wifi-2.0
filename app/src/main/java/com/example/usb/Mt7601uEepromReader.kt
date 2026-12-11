package com.example.usb

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Step 4: MT7601U EEPROM / eFuse & MAC address reader.
 * Follows Linux kernel drivers/net/wireless/mediatek/mt7601u/{init.c, eeprom.c, eeprom.h, regs.h}.
 * Does NOT scan, connect, or transmit any WiFi frames.
 */
object Mt7601uEepromReader {

    // Register offsets from Linux mt7601u/regs.h & eeprom.h
    const val MT_EFUSE_CTRL = 0x0024
    const val MT_EFUSE_CTRL_AOUT_MASK = 0x0000003F
    const val MT_EFUSE_CTRL_MODE_MASK = 0x000000C0
    const val MT_EFUSE_CTRL_MODE_SHIFT = 6
    const val MT_EFUSE_CTRL_AIN_MASK = 0x03FF0000
    const val MT_EFUSE_CTRL_AIN_SHIFT = 16
    const val MT_EFUSE_CTRL_KICK = 1 shl 30 // BIT(30) = 0x40000000
    const val MT_EFUSE_CTRL_SEL = 1 shl 31  // BIT(31) = 0x80000000

    const val MT_EFUSE_DATA_BASE = 0x0028
    fun mtEfuseDataOffset(index: Int): Int = MT_EFUSE_DATA_BASE + (index shl 2)

    const val MT_WPDMA_GLO_CFG = 0x0208
    const val MT_WPDMA_GLO_CFG_TX_DMA_BUSY = 1 shl 1 // BIT(1)
    const val MT_WPDMA_GLO_CFG_RX_DMA_BUSY = 1 shl 3 // BIT(3)

    // enum mt7601u_eeprom_access_modes (eeprom.h)
    const val MT_EE_READ = 0
    const val MT_EE_PHYSICAL_READ = 1

    // EEPROM size and field offsets (eeprom.h)
    const val MT7601U_EEPROM_SIZE = 256
    const val MT7601U_EE_MAX_VER = 0x0C
    const val MT_EE_CHIP_ID = 0x00
    const val MT_EE_VERSION_FAE = 0x02
    const val MT_EE_VERSION_EE = 0x03
    const val MT_EE_MAC_ADDR = 0x04

    const val CHIP_NOT_RESPONDING_MESSAGE =
        "Chip not responding. Unplug and replug the dongle, then run Step 1 and Step 3 again."

    private class ControlReadFailedException(
        val registerName: String,
        val offset: Int,
        val ret: Int,
        val isWrite: Boolean = false,
    ) : Exception("$registerName (0x%04X) returned $ret".format(offset))

    sealed interface EepromReadOutcome {
        data class Completed(val result: Mt7601uEepromResult) : EepromReadOutcome
        data class FirmwareNotRunning(val comReg0Value: Int?) : EepromReadOutcome
        data class ChipNotResponding(
            val registerName: String,
            val offset: Int,
            val returnCode: Int,
            val message: String = CHIP_NOT_RESPONDING_MESSAGE,
        ) : EepromReadOutcome
        data class Failed(
            val message: String,
            val detail: String? = null,
        ) : EepromReadOutcome
    }

    fun buildEfuseCtrlKickValue(currentCtrl: Int, addr: Int, mode: Int = MT_EE_READ): Int {
        val cleared = currentCtrl and (MT_EFUSE_CTRL_AIN_MASK or MT_EFUSE_CTRL_MODE_MASK).inv()
        val alignedAddr = addr and 0x3F0
        return cleared or
            (alignedAddr shl MT_EFUSE_CTRL_AIN_SHIFT) or
            ((mode and 0x03) shl MT_EFUSE_CTRL_MODE_SHIFT) or
            MT_EFUSE_CTRL_KICK
    }

    fun formatMacAddress(bytes: ByteArray, offset: Int = MT_EE_MAC_ADDR): String {
        require(bytes.size >= offset + 6) {
            "Expected at least ${offset + 6} bytes for MAC address, got ${bytes.size}"
        }
        return (0 until 6).joinToString(":") { i ->
            "%02X".format(bytes[offset + i].toInt() and 0xFF)
        }
    }

    fun formatRawDumpLines(bytes: ByteArray, length: Int = 64): String {
        val count = minOf(bytes.size, length)
        if (count == 0) return ""
        val sb = StringBuilder()
        var offset = 0
        while (offset < count) {
            val lineEnd = minOf(offset + 16, count)
            sb.append("0x%04X: ".format(offset))
            for (i in offset until lineEnd) {
                if (i > offset) sb.append(' ')
                sb.append("%02X".format(bytes[i].toInt() and 0xFF))
            }
            if (lineEnd < count) sb.append('\n')
            offset = lineEnd
        }
        return sb.toString()
    }

    fun parseEepromBytes(raw: ByteArray, efuseSelPresent: Boolean): Mt7601uEepromResult {
        require(raw.size >= MT7601U_EEPROM_SIZE) {
            "Expected $MT7601U_EEPROM_SIZE bytes of EEPROM data, got ${raw.size}"
        }
        val chipId = Mt7601uProtocol.decodeLe16(raw, MT_EE_CHIP_ID)
        val faeVersion = raw[MT_EE_VERSION_FAE].toInt() and 0xFF
        val eepromVersion = raw[MT_EE_VERSION_EE].toInt() and 0xFF
        val macAddress = formatMacAddress(raw, MT_EE_MAC_ADDR)
        return Mt7601uEepromResult(
            chipId = chipId,
            eepromVersion = eepromVersion,
            faeVersion = faeVersion,
            macAddress = macAddress,
            rawBytes = raw.copyOf(MT7601U_EEPROM_SIZE),
            efuseSelPresent = efuseSelPresent,
        )
    }

    suspend fun readEepromAndMac(
        manager: UsbManager,
        device: UsbDevice,
        log: (LogLevel, String, String?) -> Unit,
    ): EepromReadOutcome = withContext(Dispatchers.IO) {
        var connection: UsbDeviceConnection? = null
        var claimedInterface: UsbInterface? = null

        try {
            if (device.interfaceCount == 0) {
                return@withContext EepromReadOutcome.Failed("148F:7601 reports 0 USB interfaces")
            }

            val intf0 = device.getInterface(0)
            log(
                LogLevel.STEP,
                "Step 4.1: Opening 148F:7601 & claiming interface 0 (force=true)...",
                "Fail-fast mode active: any control read returning -1 aborts immediately.",
            )

            connection = manager.openDevice(device)
            if (connection == null) {
                return@withContext EepromReadOutcome.Failed("openDevice() returned null")
            }
            val claimed = connection.claimInterface(intf0, true)
            log(LogLevel.INFO, "claimInterface(0, force=true) -> $claimed", null)
            if (!claimed) {
                return@withContext EepromReadOutcome.Failed("claimInterface(0, force=true) returned false")
            }
            claimedInterface = intf0

            // Verify firmware running (MT_MCU_COM_REG0 == 1)
            log(
                LogLevel.STEP,
                "Step 4.2: Verifying firmware state (MT_MCU_COM_REG0 == 0x00000001)...",
                null,
            )
            val comReg0 = readRegisterFailFast(
                connection = connection,
                registerName = "MT_MCU_COM_REG0",
                offset = Mt7601uProtocol.MT_MCU_COM_REG0,
                log = log,
            )
            if (comReg0 != 1) {
                log(
                    LogLevel.WARN,
                    "MT_MCU_COM_REG0 = ${Mt7601uProtocol.formatU32Hex(comReg0)} (!= 1) — firmware not running",
                    "Run Step 3 (Upload firmware) before Step 4.",
                )
                return@withContext EepromReadOutcome.FirmwareNotRunning(comReg0)
            }
            log(
                LogLevel.SUCCESS,
                "Firmware confirmed running: MT_MCU_COM_REG0 = 0x00000001",
                null,
            )

            // Minimal init matching mt7601u_init_hardware() before mt7601u_read_eeprom()
            log(
                LogLevel.STEP,
                "Step 4.3: Minimal init before EEPROM read (init.c: power-on, ASIC/MAC version, DMA idle, eFuse access)",
                null,
            )

            // 1. Read ASIC & MAC version
            val asicVer = readRegisterFailFast(
                connection = connection,
                registerName = "MT_ASIC_VERSION",
                offset = Mt7601uProtocol.MT_ASIC_VERSION,
                log = log,
            )
            val macCsr0 = readRegisterFailFast(
                connection = connection,
                registerName = "MT_MAC_CSR0",
                offset = Mt7601uProtocol.MT_MAC_CSR0,
                log = log,
            )
            if (macCsr0 == 0 || macCsr0 == -1) {
                return@withContext EepromReadOutcome.Failed(
                    message = "MT_MAC_CSR0 not ready (${Mt7601uProtocol.formatU32Hex(macCsr0)})",
                    detail = "MT_ASIC_VERSION=${Mt7601uProtocol.formatU32Hex(asicVer)}",
                )
            }
            if (!Mt7601uProtocol.isExpectedMt7601uAsic(asicVer)) {
                log(
                    LogLevel.WARN,
                    "Unexpected MT_ASIC_VERSION upper half: ${Mt7601uProtocol.formatU32Hex(asicVer)}",
                    null,
                )
            }

            // 2. Power on (mt7601u_chip_onoff(true, false) & mt7601u_wait_asic_ready)
            val funCtrlInitial = readRegisterFailFast(
                connection = connection,
                registerName = "MT_WLAN_FUN_CTRL",
                offset = Mt7601uProtocol.MT_WLAN_FUN_CTRL,
                log = log,
            )
            writeReg32FailFast(
                connection = connection,
                registerName = "MT_WLAN_FUN_CTRL",
                offset = Mt7601uProtocol.MT_WLAN_FUN_CTRL,
                value = funCtrlInitial,
                log = log,
            )
            delay(1)

            val funCtrlEnabled = funCtrlInitial or
                Mt7601uProtocol.MT_WLAN_FUN_CTRL_WLAN_EN or
                Mt7601uProtocol.MT_WLAN_FUN_CTRL_WLAN_CLK_EN
            writeReg32FailFast(
                connection = connection,
                registerName = "MT_WLAN_FUN_CTRL (+WLAN_EN|CLK_EN)",
                offset = Mt7601uProtocol.MT_WLAN_FUN_CTRL,
                value = funCtrlEnabled,
                log = log,
            )
            delay(1)

            var xtalPllReady = false
            for (poll in 1..100) {
                val cmbCtrl = readRegisterFailFast(
                    connection = connection,
                    registerName = "MT_CMB_CTRL (poll #$poll)",
                    offset = Mt7601uProtocol.MT_CMB_CTRL,
                    log = log,
                    logSuccess = poll == 1,
                )
                if ((cmbCtrl and Mt7601uProtocol.MT_CMB_CTRL_XTAL_RDY) != 0 &&
                    (cmbCtrl and Mt7601uProtocol.MT_CMB_CTRL_PLL_LD) != 0
                ) {
                    log(
                        LogLevel.INFO,
                        "MT_CMB_CTRL (0x0020) = ${Mt7601uProtocol.formatU32Hex(cmbCtrl)} -> XTAL_RDY & PLL_LD ready (poll #$poll)",
                        null,
                    )
                    xtalPllReady = true
                    break
                }
                delay(1)
            }
            if (!xtalPllReady) {
                log(LogLevel.WARN, "MT_CMB_CTRL XTAL_RDY|PLL_LD not set after 100 polls (continuing)", null)
            }

            // Re-read MAC_CSR0 per mt7601u_wait_asic_ready()
            readRegisterFailFast(
                connection = connection,
                registerName = "MT_MAC_CSR0 (asic_ready)",
                offset = Mt7601uProtocol.MT_MAC_CSR0,
                log = log,
            )

            // 3. Check WPDMA TX/RX DMA idle before EEPROM read (init.c)
            val dmaBusyMask = MT_WPDMA_GLO_CFG_TX_DMA_BUSY or MT_WPDMA_GLO_CFG_RX_DMA_BUSY
            var dmaIdle = false
            for (poll in 1..50) {
                val wpdmaCfg = readRegisterFailFast(
                    connection = connection,
                    registerName = "MT_WPDMA_GLO_CFG (poll #$poll)",
                    offset = MT_WPDMA_GLO_CFG,
                    log = log,
                    logSuccess = poll == 1,
                )
                if ((wpdmaCfg and dmaBusyMask) == 0) {
                    dmaIdle = true
                    break
                }
                delay(2)
            }
            if (!dmaIdle) {
                return@withContext EepromReadOutcome.Failed(
                    message = "MT_WPDMA_GLO_CFG TX/RX DMA stayed busy",
                    detail = "Register 0x0208 did not clear TX_DMA_BUSY | RX_DMA_BUSY.",
                )
            }

            // 4. eFuse access check (usb.c / eeprom.c: MT_EFUSE_CTRL_SEL)
            val efuseCtrlInitial = readRegisterFailFast(
                connection = connection,
                registerName = "MT_EFUSE_CTRL (SEL check)",
                offset = MT_EFUSE_CTRL,
                log = log,
            )
            val efuseSelPresent = (efuseCtrlInitial and MT_EFUSE_CTRL_SEL) != 0
            if (!efuseSelPresent) {
                log(
                    LogLevel.WARN,
                    "MT_EFUSE_CTRL_SEL (BIT(31)) is 0 — continuing eFuse read per driver",
                    "MT_EFUSE_CTRL=${Mt7601uProtocol.formatU32Hex(efuseCtrlInitial)}",
                )
            } else {
                log(
                    LogLevel.INFO,
                    "eFuse detected: MT_EFUSE_CTRL_SEL=1 (${Mt7601uProtocol.formatU32Hex(efuseCtrlInitial)})",
                    null,
                )
            }

            // Step 4.4: Read 256-byte EEPROM/eFuse in 16-byte blocks (eeprom.c: mt7601u_read_eeprom)
            log(
                LogLevel.STEP,
                "Step 4.4: Reading 256B EEPROM via eFuse (16 blocks x 16B, MT_EE_READ=0)...",
                null,
            )
            val eepromBytes = ByteArray(MT7601U_EEPROM_SIZE)

            for (addr in 0 until MT7601U_EEPROM_SIZE step 16) {
                val ctrlBefore = readRegisterFailFast(
                    connection = connection,
                    registerName = "MT_EFUSE_CTRL (blk 0x%02X)".format(addr),
                    offset = MT_EFUSE_CTRL,
                    log = log,
                )
                val kickVal = buildEfuseCtrlKickValue(
                    currentCtrl = ctrlBefore,
                    addr = addr,
                    mode = MT_EE_READ,
                )
                writeReg32FailFast(
                    connection = connection,
                    registerName = "MT_EFUSE_CTRL (KICK addr=0x%02X)".format(addr),
                    offset = MT_EFUSE_CTRL,
                    value = kickVal,
                    log = log,
                )

                var kickCleared = false
                for (poll in 1..100) {
                    val ctrlPoll = readRegisterFailFast(
                        connection = connection,
                        registerName = "MT_EFUSE_CTRL (wait KICK=0 blk 0x%02X #%d)".format(addr, poll),
                        offset = MT_EFUSE_CTRL,
                        log = log,
                        logSuccess = poll == 1 || (ctrlPollIsReady(poll)),
                    )
                    if ((ctrlPoll and MT_EFUSE_CTRL_KICK) == 0) {
                        if (poll > 1) {
                            log(
                                LogLevel.RX,
                                "MT_EFUSE_CTRL (blk 0x%02X) KICK cleared (poll #%d) = %s".format(
                                    addr,
                                    poll,
                                    Mt7601uProtocol.formatU32Hex(ctrlPoll),
                                ),
                                null,
                            )
                        }
                        kickCleared = true
                        break
                    }
                    delay(1)
                }
                if (!kickCleared) {
                    return@withContext EepromReadOutcome.Failed(
                        message = "eFuse KICK timeout at addr 0x%02X".format(addr),
                        detail = "MT_EFUSE_CTRL_KICK remained set after 100 polls.",
                    )
                }

                delay(1) // udelay(2) in eeprom.c

                for (wordIdx in 0 until 4) {
                    val dataRegOffset = mtEfuseDataOffset(wordIdx)
                    val wordVal = readRegisterFailFast(
                        connection = connection,
                        registerName = "MT_EFUSE_DATA%d (blk 0x%02X)".format(wordIdx, addr),
                        offset = dataRegOffset,
                        log = log,
                    )
                    Mt7601uProtocol.writeLe32(eepromBytes, addr + wordIdx * 4, wordVal)
                }
            }

            val parsed = parseEepromBytes(eepromBytes, efuseSelPresent = efuseSelPresent)
            val dump64 = formatRawDumpLines(parsed.rawBytes, 64)

            if (parsed.eepromVersion > MT7601U_EE_MAX_VER) {
                log(
                    LogLevel.WARN,
                    "EEPROM version 0x%02X exceeds MT7601U_EE_MAX_VER (0x%02X)".format(
                        parsed.eepromVersion,
                        MT7601U_EE_MAX_VER,
                    ),
                    null,
                )
            }

            log(
                LogLevel.SUCCESS,
                "Step 4 COMPLETE — MAC=${parsed.macAddress} | EEPROM ver=0x%02X | FAE=0x%02X | ChipID=0x%04X".format(
                    parsed.eepromVersion,
                    parsed.faeVersion,
                    parsed.chipId,
                ),
                "First 64 bytes (raw dump):\n$dump64",
            )

            EepromReadOutcome.Completed(parsed)
        } catch (e: ControlReadFailedException) {
            log(
                LogLevel.ERROR,
                "FAIL-FAST: ${e.registerName} (0x%04X) %s returned %d".format(
                    e.offset,
                    if (e.isWrite) "controlTransfer OUT" else "controlTransfer IN",
                    e.ret,
                ),
                CHIP_NOT_RESPONDING_MESSAGE,
            )
            EepromReadOutcome.ChipNotResponding(
                registerName = e.registerName,
                offset = e.offset,
                returnCode = e.ret,
                message = CHIP_NOT_RESPONDING_MESSAGE,
            )
        } catch (e: Exception) {
            EepromReadOutcome.Failed(
                message = "Step 4 exception: ${e.message ?: e::class.java.simpleName}",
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

    private fun ctrlPollIsReady(poll: Int): Boolean = poll == 1

    private fun readRegisterFailFast(
        connection: UsbDeviceConnection,
        registerName: String,
        offset: Int,
        log: (LogLevel, String, String?) -> Unit,
        logSuccess: Boolean = true,
    ): Int {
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
            log(
                LogLevel.ERROR,
                "controlTransfer IN: $registerName (0x%04X) -> ret=$ret".format(offset),
                "bmRequestType=0xC0, bRequest=0x07, wValue=0x0000, wIndex=0x%04X, len=4".format(offset),
            )
            throw ControlReadFailedException(registerName, offset, ret, isWrite = false)
        }
        val rawSlice = buf.copyOfRange(0, ret.coerceAtMost(buf.size))
        if (ret != Mt7601uProtocol.MT_VEND_BUF_SIZE) {
            log(
                LogLevel.ERROR,
                "controlTransfer IN: $registerName (0x%04X) short read ret=$ret (expected 4)".format(offset),
                "Raw=${ScsiBotProtocol.formatHex(rawSlice)}",
            )
            throw ControlReadFailedException(registerName, offset, -1, isWrite = false)
        }
        val value = Mt7601uProtocol.decodeLe32(rawSlice)
        if (logSuccess) {
            log(
                LogLevel.RX,
                "controlTransfer IN: $registerName (0x%04X) = ${Mt7601uProtocol.formatU32Hex(value)} (ret=$ret)".format(offset),
                "bmRequestType=0xC0, bRequest=0x07, wValue=0x0000, wIndex=0x%04X | Raw LE: ${ScsiBotProtocol.formatHex(rawSlice)}".format(offset),
            )
        }
        return value
    }

    private fun writeReg32FailFast(
        connection: UsbDeviceConnection,
        registerName: String,
        offset: Int,
        value: Int,
        log: (LogLevel, String, String?) -> Unit,
    ) {
        val lo = value and 0xFFFF
        val hi = (value ushr 16) and 0xFFFF
        writeVendorSingleFailFast(
            connection = connection,
            label = "WRITE $registerName[lo]",
            req = Mt7601uProtocol.MT_VEND_WRITE,
            wValue = lo,
            wIndex = offset,
            log = log,
            fullValueHex = Mt7601uProtocol.formatU32Hex(value),
        )
        writeVendorSingleFailFast(
            connection = connection,
            label = "WRITE $registerName[hi]",
            req = Mt7601uProtocol.MT_VEND_WRITE,
            wValue = hi,
            wIndex = offset + 2,
            log = log,
            fullValueHex = Mt7601uProtocol.formatU32Hex(value),
        )
    }

    private fun writeVendorSingleFailFast(
        connection: UsbDeviceConnection,
        label: String,
        req: Int,
        wValue: Int,
        wIndex: Int,
        log: (LogLevel, String, String?) -> Unit,
        fullValueHex: String,
    ) {
        val ret = connection.controlTransfer(
            Mt7601uProtocol.BM_REQUEST_TYPE_VENDOR_OUT,
            req,
            wValue,
            wIndex,
            null,
            0,
            Mt7601uProtocol.MT_VEND_REQ_TOUT_MS,
        )
        if (ret < 0) {
            log(
                LogLevel.ERROR,
                "$label (addr=0x%04X, val=$fullValueHex) -> ret=$ret".format(wIndex),
                "bmRequestType=0x40, bRequest=0x%02X, wValue=0x%04X, wIndex=0x%04X, len=0".format(req, wValue, wIndex),
            )
            throw ControlReadFailedException(label, wIndex, ret, isWrite = true)
        }
        log(
            LogLevel.TX,
            "$label (addr=0x%04X, val=$fullValueHex) -> ret=$ret".format(wIndex),
            "bmRequestType=0x40, bRequest=0x%02X, wValue=0x%04X, wIndex=0x%04X, len=0".format(req, wValue, wIndex),
        )
    }
}
