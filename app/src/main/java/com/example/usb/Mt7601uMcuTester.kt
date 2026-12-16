package com.example.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Step 5: MT7601U in-band MCU command test (CMD_FUN_SET_OP / Q_SELECT = 1).
 * Follows Linux kernel drivers/net/wireless/mediatek/mt7601u/{mcu.c, mcu.h, dma.h, usb.h}.
 * Does NOT scan, connect, or transmit any WiFi frames.
 */
object Mt7601uMcuTester {

    // dma.h: enum mt76_dma_msg_type
    const val DMA_PACKET = 0
    const val DMA_COMMAND = 1

    // dma.h: TXD command fields
    const val MT_TXD_INFO_LEN_MASK = 0x0000FFFF
    const val MT_TXD_CMD_INFO_SEQ_SHIFT = 16
    const val MT_TXD_CMD_INFO_SEQ_MASK = 0x0F // GENMASK(19, 16)
    const val MT_TXD_CMD_INFO_TYPE_SHIFT = 20
    const val MT_TXD_CMD_INFO_TYPE_MASK = 0x7F // GENMASK(26, 20)
    const val MT_TXD_INFO_DPORT_SHIFT = 27
    const val MT_TXD_INFO_DPORT_MASK = 0x07 // GENMASK(29, 27)
    const val MT_TXD_INFO_TYPE_SHIFT = 30
    const val MT_TXD_INFO_TYPE_MASK = 0x03 // GENMASK(31, 30)

    // dma.h: RXD command response fields (rxfce 32-bit LE header on EP 0x85)
    const val MT_RXD_CMD_INFO_LEN_MASK = 0x0000FFFF
    const val MT_RXD_CMD_INFO_CMD_SEQ_SHIFT = 16
    const val MT_RXD_CMD_INFO_CMD_SEQ_MASK = 0x0F // GENMASK(19, 16)
    const val MT_RXD_CMD_INFO_EVT_TYPE_SHIFT = 20
    const val MT_RXD_CMD_INFO_EVT_TYPE_MASK = 0x0F // GENMASK(23, 20)

    // mcu.h / mcu.c: enum mcu_cmd & enum mcu_function & event type
    const val CMD_FUN_SET_OP = 1
    const val Q_SELECT = 1
    const val CMD_DONE = 0

    // usb.h / mcu.c: endpoints & timeouts
    const val MT_EP_OUT_INBAND_CMD_ADDR = 0x08
    const val MT_EP_IN_CMD_RESP_ADDR = 0x85
    const val MCU_RESP_URB_SIZE = 1024
    const val MCU_CMD_TIMEOUT_MS = 1000

    // regs.h
    const val MT_WPDMA_GLO_CFG = 0x0208
    const val MT_WPDMA_GLO_CFG_TX_DMA_BUSY = 1 shl 1 // BIT(1)
    const val MT_WPDMA_GLO_CFG_RX_DMA_BUSY = 1 shl 3 // BIT(3)

    const val REPLUG_AND_RELOAD_MESSAGE =
        "Unplug and replug the dongle, then run Step 1, Step 3 again."

    private val seqCounter = AtomicInteger(0)

    fun nextSeqNumber(): Int {
        while (true) {
            val prev = seqCounter.get()
            val next = (prev + 1) and 0x0F
            if (seqCounter.compareAndSet(prev, next) && next != 0) {
                return next
            }
        }
    }

    /**
     * Constructs the 32-bit TXD descriptor word matching mt7601u_dma_skb_wrap_cmd():
     *   MT_TXD_INFO_TYPE     (31..30) = DMA_COMMAND (1)
     *   MT_TXD_INFO_D_PORT   (29..27) = CPU_TX_PORT (2)
     *   MT_TXD_CMD_INFO_TYPE (26..20) = cmd
     *   MT_TXD_CMD_INFO_SEQ  (19..16) = seq
     *   MT_TXD_INFO_LEN      (15..0)  = roundUp4(payloadLen)
     */
    fun buildCmdTxDescriptor(
        payloadLen: Int,
        seq: Int,
        cmd: Int = CMD_FUN_SET_OP,
        dPort: Int = Mt7601uProtocol.CPU_TX_PORT,
        infoType: Int = DMA_COMMAND,
    ): Int {
        val alignedLen = Mt7601uProtocol.roundUp4(payloadLen)
        return ((infoType and MT_TXD_INFO_TYPE_MASK) shl MT_TXD_INFO_TYPE_SHIFT) or
            ((dPort and MT_TXD_INFO_DPORT_MASK) shl MT_TXD_INFO_DPORT_SHIFT) or
            ((cmd and MT_TXD_CMD_INFO_TYPE_MASK) shl MT_TXD_CMD_INFO_TYPE_SHIFT) or
            ((seq and MT_TXD_CMD_INFO_SEQ_MASK) shl MT_TXD_CMD_INFO_SEQ_SHIFT) or
            (alignedLen and MT_TXD_INFO_LEN_MASK)
    }

    /**
     * Builds the framed MCU command packet matching mt7601u_dma_skb_wrap_cmd():
     *   [4-byte LE TXD] + [payload] + [zero pad to 4B] + [4 trailing zero bytes]
     */
    fun buildMcuCommandPacket(
        payload: ByteArray,
        seq: Int,
        cmd: Int = CMD_FUN_SET_OP,
    ): ByteArray {
        val alignedPayloadLen = Mt7601uProtocol.roundUp4(payload.size)
        val totalLen = Mt7601uProtocol.MT_DMA_HDR_LEN + alignedPayloadLen + 4
        val packet = ByteArray(totalLen)
        val txd = buildCmdTxDescriptor(payloadLen = payload.size, seq = seq, cmd = cmd)
        Mt7601uProtocol.writeLe32(packet, 0, txd)
        payload.copyInto(packet, destinationOffset = Mt7601uProtocol.MT_DMA_HDR_LEN)
        return packet
    }

    /**
     * Builds CMD_FUN_SET_OP payload for mt7601u_mcu_function_select(dev, funcId, value):
     *   struct { __le32 id; __le32 value; } __packed __aligned(4)
     */
    fun buildFunctionSelectPayload(
        funcId: Int = Q_SELECT,
        value: Int = 1,
    ): ByteArray {
        val payload = ByteArray(8)
        Mt7601uProtocol.writeLe32(payload, 0, funcId)
        Mt7601uProtocol.writeLe32(payload, 4, value)
        return payload
    }

    fun buildFunctionSelectPacket(
        seq: Int,
        funcId: Int = Q_SELECT,
        value: Int = 1,
    ): ByteArray = buildMcuCommandPacket(
        payload = buildFunctionSelectPayload(funcId = funcId, value = value),
        seq = seq,
        cmd = CMD_FUN_SET_OP,
    )

    data class ParsedMcuResponseHeader(
        val rxfce: Int,
        val len: Int,
        val seq: Int,
        val evtType: Int,
        val isCmdDone: Boolean,
    )

    fun parseResponseHeader(bytes: ByteArray): ParsedMcuResponseHeader? {
        if (bytes.size < 4) return null
        val rxfce = Mt7601uProtocol.decodeLe32(bytes, 0)
        val len = rxfce and MT_RXD_CMD_INFO_LEN_MASK
        val seq = (rxfce ushr MT_RXD_CMD_INFO_CMD_SEQ_SHIFT) and MT_RXD_CMD_INFO_CMD_SEQ_MASK
        val evtType = (rxfce ushr MT_RXD_CMD_INFO_EVT_TYPE_SHIFT) and MT_RXD_CMD_INFO_EVT_TYPE_MASK
        return ParsedMcuResponseHeader(
            rxfce = rxfce,
            len = len,
            seq = seq,
            evtType = evtType,
            isCmdDone = evtType == CMD_DONE,
        )
    }

    private class UsbFailFastException(
        val operation: String,
        val detail: String,
    ) : Exception("$operation: $detail")

    sealed interface McuTestOutcome {
        data class Completed(val result: Mt7601uMcuTestResult) : McuTestOutcome
        data class FirmwareNotRunning(val comReg0Value: Int?) : McuTestOutcome
        data class FailFastError(
            val operation: String,
            val detail: String,
            val message: String = REPLUG_AND_RELOAD_MESSAGE,
        ) : McuTestOutcome
    }

    suspend fun runMcuCommandTest(
        manager: UsbManager,
        device: UsbDevice,
        log: (LogLevel, String, String?) -> Unit,
    ): McuTestOutcome = withContext(Dispatchers.IO) {
        var connection: UsbDeviceConnection? = null
        var claimedInterface: UsbInterface? = null

        try {
            if (device.interfaceCount == 0) {
                return@withContext McuTestOutcome.FailFastError(
                    operation = "USB interface check",
                    detail = "148F:7601 reports 0 USB interfaces",
                )
            }

            val intf0 = device.getInterface(0)
            val epOut = findInbandCmdOutEndpoint(intf0)
            val epIn = findCmdRespInEndpoint(intf0)
            if (epOut == null || epIn == null) {
                val msg = "Missing required endpoints on interface 0: OUT=${epOut?.address?.let { "0x%02X".format(it) }}, IN=${epIn?.address?.let { "0x%02X".format(it) }}"
                log(LogLevel.ERROR, msg, REPLUG_AND_RELOAD_MESSAGE)
                return@withContext McuTestOutcome.FailFastError(
                    operation = "Endpoint lookup",
                    detail = msg,
                )
            }

            log(
                LogLevel.STEP,
                "Step 5.1: Opening 148F:7601 & claiming interface 0 (force=true)...",
                "OUT=0x%02X (${epOut.maxPacketSize}B) | IN_RESP=0x%02X (${epIn.maxPacketSize}B) | fail-fast active".format(
                    epOut.address,
                    epIn.address,
                ),
            )

            connection = manager.openDevice(device)
            if (connection == null) {
                return@withContext McuTestOutcome.FailFastError(
                    operation = "openDevice()",
                    detail = "openDevice() returned null",
                )
            }
            val claimed = connection.claimInterface(intf0, true)
            log(LogLevel.INFO, "claimInterface(0, force=true) -> $claimed", null)
            if (!claimed) {
                return@withContext McuTestOutcome.FailFastError(
                    operation = "claimInterface(0, force=true)",
                    detail = "Returned false",
                )
            }
            claimedInterface = intf0

            // Step 5.2: Verify COM_REG0 == 1 before doing anything else
            log(
                LogLevel.STEP,
                "Step 5.2: Verifying firmware running (MT_MCU_COM_REG0 == 0x00000001)...",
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
                    "Run Step 3 (Upload firmware) before Step 5.",
                )
                return@withContext McuTestOutcome.FirmwareNotRunning(comReg0)
            }
            log(LogLevel.SUCCESS, "Firmware confirmed running: MT_MCU_COM_REG0 = 0x00000001", null)

            // Step 5.3: Same minimal checks as Step 4 (power-on checks, DMA config) without altering Step 3 running state
            log(
                LogLevel.STEP,
                "Step 5.3: Minimal power-on & DMA config check (without disturbing Step 3 state)...",
                null,
            )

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
                throw UsbFailFastException(
                    "MT_MAC_CSR0",
                    "Not ready (${Mt7601uProtocol.formatU32Hex(macCsr0)}, ASIC=${Mt7601uProtocol.formatU32Hex(asicVer)})",
                )
            }

            val funCtrl = readRegisterFailFast(
                connection = connection,
                registerName = "MT_WLAN_FUN_CTRL",
                offset = Mt7601uProtocol.MT_WLAN_FUN_CTRL,
                log = log,
            )
            val neededWlanBits = Mt7601uProtocol.MT_WLAN_FUN_CTRL_WLAN_EN or
                Mt7601uProtocol.MT_WLAN_FUN_CTRL_WLAN_CLK_EN
            if ((funCtrl and neededWlanBits) != neededWlanBits) {
                writeReg32FailFast(
                    connection = connection,
                    registerName = "MT_WLAN_FUN_CTRL (+WLAN_EN|CLK_EN)",
                    offset = Mt7601uProtocol.MT_WLAN_FUN_CTRL,
                    value = funCtrl or neededWlanBits,
                    log = log,
                )
                delay(1)
            } else {
                log(
                    LogLevel.INFO,
                    "MT_WLAN_FUN_CTRL already has WLAN_EN | WLAN_CLK_EN (${Mt7601uProtocol.formatU32Hex(funCtrl)})",
                    null,
                )
            }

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

            readRegisterFailFast(
                connection = connection,
                registerName = "MT_MAC_CSR0 (asic_ready)",
                offset = Mt7601uProtocol.MT_MAC_CSR0,
                log = log,
            )

            // DMA config checks: WPDMA idle + USB_DMA_CFG + read-only FCE_PSE_CTRL / PBF_CFG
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
                throw UsbFailFastException(
                    "MT_WPDMA_GLO_CFG",
                    "TX/RX DMA remained busy after 50 polls",
                )
            }

            val usbDmaCfg = readRegisterFailFast(
                connection = connection,
                registerName = "MT_USB_DMA_CFG",
                offset = Mt7601uProtocol.MT_USB_DMA_CFG,
                log = log,
            )
            val neededBulkBits = Mt7601uProtocol.MT_USB_DMA_CFG_RX_BULK_EN or
                Mt7601uProtocol.MT_USB_DMA_CFG_TX_BULK_EN
            if ((usbDmaCfg and neededBulkBits) != neededBulkBits ||
                (usbDmaCfg and Mt7601uProtocol.MT_USB_DMA_CFG_TX_CLR) != 0
            ) {
                writeReg32FailFast(
                    connection = connection,
                    registerName = "MT_USB_DMA_CFG (+RX_BULK_EN|TX_BULK_EN, -TX_CLR)",
                    offset = Mt7601uProtocol.MT_USB_DMA_CFG,
                    value = (usbDmaCfg or neededBulkBits) and Mt7601uProtocol.MT_USB_DMA_CFG_TX_CLR.inv(),
                    log = log,
                )
            } else {
                log(
                    LogLevel.INFO,
                    "MT_USB_DMA_CFG RX_BULK_EN | TX_BULK_EN already set (${Mt7601uProtocol.formatU32Hex(usbDmaCfg)}) — left untouched",
                    null,
                )
            }

            readRegisterFailFast(
                connection = connection,
                registerName = "MT_FCE_PSE_CTRL",
                offset = Mt7601uProtocol.MT_FCE_PSE_CTRL,
                log = log,
            )
            readRegisterFailFast(
                connection = connection,
                registerName = "MT_PBF_CFG",
                offset = Mt7601uProtocol.MT_PBF_CFG,
                log = log,
            )

            // Drain any stale buffered events on EP 0x85 from prior sessions before sending CMD_FUN_SET_OP
            val staleDrained = Mt7601uUsbRecoveryHelper.drainBulkInPipe(connection, epIn)
            if (staleDrained > 0) {
                log(
                    LogLevel.INFO,
                    "Drained $staleDrained stale response packet(s) from ep 0x%02X before CMD_FUN_SET_OP".format(epIn.address),
                    null,
                )
            }

            // Step 5.4: Build and transmit CMD_FUN_SET_OP (cmd=1, Q_SELECT=1, val=1)
            val seq = nextSeqNumber()
            val txPacket = buildFunctionSelectPacket(
                seq = seq,
                funcId = Q_SELECT,
                value = 1,
            )
            val txHex = ScsiBotProtocol.formatHex(txPacket)
            val txdWord = Mt7601uProtocol.decodeLe32(txPacket, 0)

            log(
                LogLevel.STEP,
                "Step 5.4: Sending CMD_FUN_SET_OP (cmd=1, Q_SELECT=1, val=1, seq=$seq) -> ep 0x%02X".format(
                    epOut.address,
                ),
                "TXD=${Mt7601uProtocol.formatU32Hex(txdWord)} (${txPacket.size}B total = 4B TXD + 8B payload + 4B tail zeros)\nTX Raw (${txPacket.size}B): $txHex",
            )

            val outRet = connection.bulkTransfer(epOut, txPacket, txPacket.size, MCU_CMD_TIMEOUT_MS)
            log(
                if (outRet == txPacket.size) LogLevel.TX else LogLevel.ERROR,
                "bulkTransfer OUT ep 0x%02X -> $outRet / ${txPacket.size} B".format(epOut.address),
                "TX Raw: $txHex",
            )
            if (outRet < 0 || outRet != txPacket.size) {
                throw UsbFailFastException(
                    "bulkTransfer OUT ep 0x%02X".format(epOut.address),
                    "Returned $outRet (expected ${txPacket.size})",
                )
            }

            // Step 5.5: Wait for MCU response on EP 0x85 (1000 ms timeout)
            val rxBuffer = ByteArray(maxOf(MCU_RESP_URB_SIZE, epIn.maxPacketSize))
            log(
                LogLevel.STEP,
                "Step 5.5: Waiting for MCU response on ep 0x%02X (timeout=${MCU_CMD_TIMEOUT_MS}ms)...".format(
                    epIn.address,
                ),
                null,
            )

            val startNs = System.nanoTime()
            val deadlineNs = startNs + MCU_CMD_TIMEOUT_MS * 1_000_000L
            var finalInRet = -1
            var finalRxSlice: ByteArray? = null
            var finalHeader: ParsedMcuResponseHeader? = null
            var reads = 0
            while (reads < 8) {
                reads++
                val remMs = ((deadlineNs - System.nanoTime()) / 1_000_000L).toInt()
                if (remMs <= 0) break
                val callStartNs = System.nanoTime()
                val inRet = connection.bulkTransfer(epIn, rxBuffer, rxBuffer.size, remMs)
                val callElapsedMs = ((System.nanoTime() - callStartNs) / 1_000_000L).coerceAtLeast(0L)
                finalInRet = inRet
                if (inRet < 0) {
                    val totalElapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
                    val isLikelyTimeout = callElapsedMs >= (remMs * 3L / 4L).coerceAtLeast(100L) || totalElapsedMs >= 850L
                    if (!isLikelyTimeout) {
                        log(
                            LogLevel.ERROR,
                            "No MCU response — bulkTransfer IN ep 0x%02X returned $inRet after ${totalElapsedMs}ms".format(
                                epIn.address,
                            ),
                            "Command sent (seq=$seq): $txHex\nResponse (0 B): <usb error ret=$inRet>",
                        )
                        throw UsbFailFastException(
                            "bulkTransfer IN ep 0x%02X".format(epIn.address),
                            "Returned $inRet immediately after ${totalElapsedMs}ms",
                        )
                    }
                    break
                }
                if (inRet == 0) {
                    continue
                }
                val slice = rxBuffer.copyOfRange(0, inRet.coerceAtMost(rxBuffer.size))
                val header = parseResponseHeader(slice)
                finalRxSlice = slice
                finalHeader = header
                if (header != null && header.seq == seq) {
                    break
                }
                // Discard stale packet with mismatched seq if substantial time remains
                val leftMs = (deadlineNs - System.nanoTime()) / 1_000_000L
                if (leftMs < 50L) break
                log(
                    LogLevel.INFO,
                    "Ignoring stale EP 0x%02X packet (rx_seq=${header?.seq}, expected=$seq); continuing wait...".format(epIn.address),
                    null,
                )
            }

            val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
            val rxSlice = finalRxSlice
            if (rxSlice == null) {
                log(
                    LogLevel.WARN,
                    "No MCU response — bulkTransfer IN ep 0x%02X returned $finalInRet after ${elapsedMs}ms".format(
                        epIn.address,
                    ),
                    "Command sent (seq=$seq): $txHex\nResponse (0 B): <timeout / none>",
                )
                return@withContext McuTestOutcome.Completed(
                    Mt7601uMcuTestResult(
                        responded = false,
                        seq = seq,
                        txHex = txHex,
                        rxHex = if (finalInRet == 0) "" else null,
                        rxBytesCount = 0,
                        rxReturnCode = finalInRet,
                        elapsedMs = elapsedMs,
                        parsedRxSeq = null,
                        parsedEvtType = null,
                        seqAndCmdDoneMatch = false,
                        summaryHeadline = "No MCU response",
                    ),
                )
            }

            val rxHex = ScsiBotProtocol.formatHex(rxSlice)
            val header = finalHeader
            val matched = header != null && header.seq == seq && header.isCmdDone
            val headline = if (matched) {
                "MCU responded (CMD_DONE, seq=$seq matched)"
            } else {
                "MCU responded"
            }

            val detail = buildString {
                appendLine("TX Raw (${txPacket.size} B): $txHex")
                append("RX Raw (${rxSlice.size} B in ${elapsedMs}ms): $rxHex")
                if (header != null) {
                    appendLine()
                    append(
                        "RXFCE=${Mt7601uProtocol.formatU32Hex(header.rxfce)} | evt=${header.evtType} (${if (header.isCmdDone) "CMD_DONE" else "EVT"}) | rx_seq=${header.seq} (tx_seq=$seq) | len=${header.len}",
                    )
                }
            }

            log(
                LogLevel.SUCCESS,
                "$headline (${rxSlice.size} B on ep 0x%02X in ${elapsedMs}ms)".format(epIn.address),
                detail,
            )

            McuTestOutcome.Completed(
                Mt7601uMcuTestResult(
                    responded = true,
                    seq = seq,
                    txHex = txHex,
                    rxHex = rxHex,
                    rxBytesCount = rxSlice.size,
                    rxReturnCode = rxSlice.size,
                    elapsedMs = elapsedMs,
                    parsedRxSeq = header?.seq,
                    parsedEvtType = header?.evtType,
                    seqAndCmdDoneMatch = matched,
                    summaryHeadline = headline,
                ),
            )
        } catch (e: UsbFailFastException) {
            log(
                LogLevel.ERROR,
                "FAIL-FAST: ${e.operation} failed — ${e.detail}",
                REPLUG_AND_RELOAD_MESSAGE,
            )
            McuTestOutcome.FailFastError(
                operation = e.operation,
                detail = e.detail,
                message = REPLUG_AND_RELOAD_MESSAGE,
            )
        } catch (e: Exception) {
            val detail = e.message ?: e::class.java.simpleName
            log(
                LogLevel.ERROR,
                "Step 5 exception: $detail",
                REPLUG_AND_RELOAD_MESSAGE,
            )
            McuTestOutcome.FailFastError(
                operation = "Exception",
                detail = detail,
                message = REPLUG_AND_RELOAD_MESSAGE,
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

    private fun findInbandCmdOutEndpoint(intf: UsbInterface): UsbEndpoint? {
        var firstOut: UsbEndpoint? = null
        for (i in 0 until intf.endpointCount) {
            val ep = intf.getEndpoint(i)
            if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK &&
                ep.direction == UsbConstants.USB_DIR_OUT
            ) {
                if (ep.address == MT_EP_OUT_INBAND_CMD_ADDR) return ep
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
                if (ep.address == MT_EP_IN_CMD_RESP_ADDR) return ep
                bulkIns += ep
            }
        }
        // usb.h: MT_EP_IN_PKT_RX = 0, MT_EP_IN_CMD_RESP = 1
        return bulkIns.getOrNull(1) ?: bulkIns.firstOrNull()
    }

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
            throw UsbFailFastException(
                "$registerName (0x%04X) read".format(offset),
                "controlTransfer IN returned $ret",
            )
        }
        val rawSlice = buf.copyOfRange(0, ret.coerceAtMost(buf.size))
        if (ret != Mt7601uProtocol.MT_VEND_BUF_SIZE) {
            log(
                LogLevel.ERROR,
                "controlTransfer IN: $registerName (0x%04X) short read ret=$ret (expected 4)".format(offset),
                "Raw=${ScsiBotProtocol.formatHex(rawSlice)}",
            )
            throw UsbFailFastException(
                "$registerName (0x%04X) read".format(offset),
                "Short control read ret=$ret",
            )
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
            wValue = lo,
            wIndex = offset,
            log = log,
            fullValueHex = Mt7601uProtocol.formatU32Hex(value),
        )
        writeVendorSingleFailFast(
            connection = connection,
            label = "WRITE $registerName[hi]",
            wValue = hi,
            wIndex = offset + 2,
            log = log,
            fullValueHex = Mt7601uProtocol.formatU32Hex(value),
        )
    }

    private fun writeVendorSingleFailFast(
        connection: UsbDeviceConnection,
        label: String,
        wValue: Int,
        wIndex: Int,
        log: (LogLevel, String, String?) -> Unit,
        fullValueHex: String,
    ) {
        val ret = connection.controlTransfer(
            Mt7601uProtocol.BM_REQUEST_TYPE_VENDOR_OUT,
            Mt7601uProtocol.MT_VEND_WRITE,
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
                "bmRequestType=0x40, bRequest=0x02, wValue=0x%04X, wIndex=0x%04X, len=0".format(wValue, wIndex),
            )
            throw UsbFailFastException(
                "$label (0x%04X)".format(wIndex),
                "controlTransfer OUT returned $ret",
            )
        }
        log(
            LogLevel.TX,
            "$label (addr=0x%04X, val=$fullValueHex) -> ret=$ret".format(wIndex),
            "bmRequestType=0x40, bRequest=0x02, wValue=0x%04X, wIndex=0x%04X, len=0".format(wValue, wIndex),
        )
    }
}
