package com.example

import com.example.usb.LogEntry
import com.example.usb.LogLevel
import com.example.usb.Mt7601uCalibrator
import com.example.usb.Mt7601uEepromReader
import com.example.usb.Mt7601uMcuTester
import com.example.usb.Mt7601uProtocol
import com.example.usb.RunAllState
import com.example.usb.StepLogFormatter
import com.example.usb.StepRunStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Mt7601uCalibratorTest {

    @Test
    fun `parseCalibrationEeprom parses TSSI enabled fields and masks low byte 0xFF`() {
        val eeprom = ByteArray(Mt7601uEepromReader.MT7601U_EEPROM_SIZE)
        // NIC_CONF_1 = 0x20FF -> low byte 0xFF gets masked to 0x2000; BIT(13) TX_ALC_EN is set, BIT(1) TEMP_TX_ALC is 0 -> tssiEnabled=true
        eeprom[Mt7601uCalibrator.MT_EE_NIC_CONF_1] = 0xFF.toByte()
        eeprom[Mt7601uCalibrator.MT_EE_NIC_CONF_1 + 1] = 0x20.toByte()

        eeprom[Mt7601uCalibrator.MT_EE_REF_TEMP] = (-5).toByte()
        eeprom[Mt7601uCalibrator.MT_EE_LNA_GAIN] = (-12).toByte()
        eeprom[Mt7601uCalibrator.MT_EE_RSSI_OFFSET] = (-8).toByte()
        eeprom[Mt7601uCalibrator.MT_EE_RSSI_OFFSET + 1] = 15.toByte() // out of [-10, 10] -> clamped to 0

        eeprom[Mt7601uCalibrator.MT_EE_TX_TSSI_SLOPE] = 0x42.toByte()
        eeprom[Mt7601uCalibrator.MT_EE_TX_TSSI_OFFSET] = 3.toByte()
        eeprom[Mt7601uCalibrator.MT_EE_TX_TSSI_OFFSET_GROUP] = 10.toByte()
        eeprom[Mt7601uCalibrator.MT_EE_TX_TSSI_OFFSET_GROUP + 1] = 20.toByte()
        eeprom[Mt7601uCalibrator.MT_EE_TX_TSSI_OFFSET_GROUP + 2] = 30.toByte()

        val parsed = Mt7601uCalibrator.parseCalibrationEeprom(eeprom)
        assertEquals(0x2000, parsed.nicConf1)
        assertTrue(parsed.hasTssi)
        assertTrue(parsed.tssiEnabled)
        assertEquals(-5, parsed.refTemp)
        assertEquals(-12, parsed.lnaGain)
        assertEquals(-8, parsed.rssiOffset0)
        assertEquals(0, parsed.rssiOffset1)
        assertEquals(0x42, parsed.tssiSlope)
        assertEquals(3072, parsed.tssiTx0DeltaOffset)
        assertEquals(10, parsed.tssiOffset0)
        assertEquals(20, parsed.tssiOffset1)
        assertEquals(30, parsed.tssiOffset2)
    }

    @Test
    fun `parseCalibrationEeprom zeroes TSSI params when TSSI disabled or EEPROM 0xFFFF`() {
        val eepromDisabled = ByteArray(Mt7601uEepromReader.MT7601U_EEPROM_SIZE)
        // TX_ALC_EN = 0 or TEMP_TX_ALC = 1
        eepromDisabled[Mt7601uCalibrator.MT_EE_NIC_CONF_1] = 0x02.toByte()
        eepromDisabled[Mt7601uCalibrator.MT_EE_NIC_CONF_1 + 1] = 0x20.toByte()
        eepromDisabled[Mt7601uCalibrator.MT_EE_TX_TSSI_SLOPE] = 0x55.toByte()
        eepromDisabled[Mt7601uCalibrator.MT_EE_TX_TSSI_OFFSET_GROUP] = 0x11.toByte()

        val parsedDisabled = Mt7601uCalibrator.parseCalibrationEeprom(eepromDisabled)
        assertTrue(parsedDisabled.hasTssi)
        assertFalse(parsedDisabled.tssiEnabled)
        assertEquals(0, parsedDisabled.tssiSlope)
        assertEquals(0, parsedDisabled.tssiTx0DeltaOffset)
        assertEquals(0, parsedDisabled.tssiOffset0)

        val eepromFfff = ByteArray(Mt7601uEepromReader.MT7601U_EEPROM_SIZE) { 0xFF.toByte() }
        val parsedFfff = Mt7601uCalibrator.parseCalibrationEeprom(eepromFfff)
        assertFalse(parsedFfff.hasTssi)
        assertFalse(parsedFfff.tssiEnabled)
        assertEquals(-1, parsedFfff.rssiOffset0)
        assertEquals(-1, parsedFfff.rssiOffset1)

        val eepromOor = ByteArray(Mt7601uEepromReader.MT7601U_EEPROM_SIZE)
        eepromOor[Mt7601uCalibrator.MT_EE_RSSI_OFFSET] = 0x7F.toByte()
        eepromOor[Mt7601uCalibrator.MT_EE_RSSI_OFFSET + 1] = 0x80.toByte()
        val parsedOor = Mt7601uCalibrator.parseCalibrationEeprom(eepromOor)
        assertEquals(0, parsedOor.rssiOffset0)
        assertEquals(0, parsedOor.rssiOffset1)
    }

    @Test
    fun `lin2dBd and intToS6 match Linux phy_c and eeprom_h arithmetic`() {
        assertEquals(-10000, Mt7601uCalibrator.lin2dBd(0))
        // High-word masked to 16 bits (0x10000 -> 0 -> -10000)
        assertEquals(-10000, Mt7601uCalibrator.lin2dBd(0x10000))

        // Branch mantisa <= 0xB800 (e.g. linear = 1 -> exp = -15, mantisa = 0x8000 <= 0xB800)
        // app = 0x8000 + 0x1000 + 0x0800 - 0x9600 = 0x0200 (512)
        // dBd = 0 + 512 -> (512*4 + 512*2 + 8 + 4) >> 10 = 3084 >> 10 = 3
        assertEquals(3, Mt7601uCalibrator.lin2dBd(1))

        // Branch mantisa > 0xB800 (e.g. linear = 0xF000 -> exp = 0, mantisa = 0xF000 > 0xB800)
        // app = 0xF000 - 0x1E00 - 0x03C0 - 0x5A00 = 0x7440 (29760)
        // dBd = (15 << 15) + 29760 = 521280
        // (521280*4 + 521280*2 + 8145 + 4072) >> 10 = 3139897 >> 10 = 3066
        assertEquals(3066, Mt7601uCalibrator.lin2dBd(0xF000))

        assertEquals(0x20, Mt7601uCalibrator.intToS6(-33))
        assertEquals(0x20, Mt7601uCalibrator.intToS6(-32))
        assertEquals(0x3F, Mt7601uCalibrator.intToS6(-1))
        assertEquals(0x00, Mt7601uCalibrator.intToS6(0))
        assertEquals(0x1F, Mt7601uCalibrator.intToS6(31))
        assertEquals(0x1F, Mt7601uCalibrator.intToS6(50))
    }

    @Test
    fun `CMD_CALIBRATION_OP packet framing and CMD_DONE sequence matching follow Step 5 TXD`() {
        val payload = Mt7601uCalibrator.buildCalibrationPayload(
            calId = Mt7601uCalibrator.MCU_CAL_DPD,
            value = -117,
        )
        assertEquals(8, payload.size)
        assertEquals(Mt7601uCalibrator.MCU_CAL_DPD, Mt7601uProtocol.decodeLe32(payload, 0))
        assertEquals(-117, Mt7601uProtocol.decodeLe32(payload, 4))

        val packet = Mt7601uMcuTester.buildMcuCommandPacket(
            payload = payload,
            seq = 7,
            cmd = Mt7601uCalibrator.CMD_CALIBRATION_OP,
        )
        // 4B TXD + 8B payload + 4B trailing zeros = 16 bytes
        assertEquals(16, packet.size)
        val txd = Mt7601uProtocol.decodeLe32(packet, 0)
        assertEquals(Mt7601uMcuTester.DMA_COMMAND, (txd ushr 30) and 0x03)
        assertEquals(Mt7601uProtocol.CPU_TX_PORT, (txd ushr 27) and 0x07)
        assertEquals(Mt7601uCalibrator.CMD_CALIBRATION_OP, (txd ushr 20) and 0x7F)
        assertEquals(7, (txd ushr 16) and 0x0F)
        assertEquals(8, txd and 0xFFFF)
        assertEquals(0, Mt7601uProtocol.decodeLe32(packet, 12))

        // Response header: evtType = CMD_DONE (0) at bits 23..20, seq = 7 at bits 19..16
        val doneResp = ByteArray(4)
        Mt7601uProtocol.writeLe32(doneResp, 0, (0 shl 20) or (7 shl 16) or 0x0004)
        assertTrue(Mt7601uCalibrator.isCmdDoneMatchingSeq(doneResp, expectedSeq = 7))
        assertFalse(Mt7601uCalibrator.isCmdDoneMatchingSeq(doneResp, expectedSeq = 8))

        val wrongEvtResp = ByteArray(4)
        Mt7601uProtocol.writeLe32(wrongEvtResp, 0, (1 shl 20) or (7 shl 16) or 0x0004)
        assertFalse(Mt7601uCalibrator.isCmdDoneMatchingSeq(wrongEvtResp, expectedSeq = 7))
    }

    @Test
    fun `temp comp tables, thresholds, and CMD_RANDOM_WRITE payload match Linux initvals_phy_h`() {
        assertEquals(39 * 3, Mt7601uCalibrator.computeBootupTemp(rawTempS8 = 10, refTempS8 = 7))
        assertEquals(Mt7601uCalibrator.TEMP_MODE_NORMAL, Mt7601uCalibrator.determineTempMode(350, on = true))
        assertEquals(Mt7601uCalibrator.TEMP_MODE_HIGH, Mt7601uCalibrator.determineTempMode(351, on = true))
        assertEquals(Mt7601uCalibrator.TEMP_MODE_NORMAL, Mt7601uCalibrator.determineTempMode(-249, on = true))
        assertEquals(Mt7601uCalibrator.TEMP_MODE_LOW, Mt7601uCalibrator.determineTempMode(-250, on = true))

        assertEquals(5, Mt7601uCalibrator.BBP_HIGH_TEMP.size)
        assertEquals(10, Mt7601uCalibrator.BBP_HIGH_TEMP_BW20.size)
        assertEquals(1, Mt7601uCalibrator.BBP_LOW_TEMP.size)
        assertEquals(14, Mt7601uCalibrator.BBP_LOW_TEMP_BW20.size)

        val payload = Mt7601uCalibrator.buildRandomWriteBbpPayload(Mt7601uCalibrator.BBP_HIGH_TEMP)
        assertEquals(5 * 8, payload.size)
        assertEquals(Mt7601uCalibrator.MT_MCU_MEMMAP_BBP + 75, Mt7601uProtocol.decodeLe32(payload, 0))
        assertEquals(0x60, Mt7601uProtocol.decodeLe32(payload, 4))
        assertEquals(Mt7601uCalibrator.MT_MCU_MEMMAP_BBP + 196, Mt7601uProtocol.decodeLe32(payload, 4 * 8))
        assertEquals(0x60, Mt7601uProtocol.decodeLe32(payload, 4 * 8 + 4))
    }

    @Test
    fun `buildCopySummaryText keeps 5-line summary, WARN ERROR first detail lines, and caps at 40 lines`() {
        val logs = mutableListOf(
            LogEntry(1L, "01:00:00.000", LogLevel.STEP, "RUN ALL started (Steps 1–10)", null),
            LogEntry(2L, "01:00:00.010", LogLevel.INFO, "Should be omitted INFO", "detail"),
            LogEntry(3L, "01:00:00.020", LogLevel.TX, "Should be omitted TX", "raw tx"),
            LogEntry(4L, "01:00:00.030", LogLevel.WARN, "BBP R47 bit4 slow", "First detail only\nSecond detail ignored"),
        )
        for (i in 1..25) {
            logs += LogEntry(
                id = 10L + i,
                timestamp = "01:00:01.%03d".format(i),
                level = LogLevel.ERROR,
                title = "Error item #$i",
                detail = "Detail #$i line 1\nDetail #$i line 2",
            )
        }
        val summary5 = "=== STEP 10 SUMMARY: FAIL ===\nItemsDone=5/12 (e,k skipped) | FailedItem=[g] CAL_LOFT\nTimeout seq=9\nMAC_SYS_CTRL=0x00000000 | BBP_R0=0x76\nError: MCU_TIMEOUT"
        logs += LogEntry(99L, "01:00:02.000", LogLevel.ERROR, "=== STEP 10 SUMMARY: FAIL ===", summary5.substringAfter("\n"))
        logs += LogEntry(100L, "01:00:02.001", LogLevel.ERROR, "RUN ALL STOPPED at Step 10: timeout", null)

        val runAllState = RunAllState(
            stepStatuses = listOf(
                StepRunStatus.PASS,
                StepRunStatus.PASS,
                StepRunStatus.PASS,
                StepRunStatus.PASS,
                StepRunStatus.PASS,
                StepRunStatus.PASS,
                StepRunStatus.PASS,
                StepRunStatus.PASS,
                StepRunStatus.PASS,
                StepRunStatus.FAIL,
            ),
            failedStep = 10,
            failedStepName = "Calibration (Step 10)",
            failedSummary5Lines = summary5,
            macAddress = "00:11:22:33:44:55",
            bbpR0Byte = 0x76,
            completed = true,
            allPassed = false,
        )

        val text = StepLogFormatter.buildCopySummaryText(logs, runAllState, maxLines = 40)
        val lines = text.lines()

        assertTrue("Expected <= 40 lines, got ${lines.size}", lines.size <= 40)
        assertTrue(lines[0].startsWith("Final: 1:PASS"))
        assertTrue(lines[0].contains("10:FAIL"))
        assertTrue(lines[0].contains("MAC=00:11:22:33:44:55"))
        assertTrue(lines[0].contains("BBP R0=0x76"))
        assertTrue(lines.contains("=== STEP 10 SUMMARY: FAIL ==="))
        assertTrue(lines.contains("[WARN] BBP R47 bit4 slow"))
        assertTrue(lines.contains("  First detail only"))
        assertFalse(text.contains("Second detail ignored"))
        assertFalse(text.contains("Should be omitted INFO"))
        assertFalse(text.contains("Should be omitted TX"))
        assertFalse(text.contains("RUN ALL STOPPED at Step 10"))
    }
}
