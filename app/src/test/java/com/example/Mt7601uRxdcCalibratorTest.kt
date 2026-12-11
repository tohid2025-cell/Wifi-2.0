package com.example

import com.example.usb.LogEntry
import com.example.usb.LogLevel
import com.example.usb.Mt7601uCalibrator
import com.example.usb.Mt7601uMcuTester
import com.example.usb.Mt7601uProtocol
import com.example.usb.Mt7601uRxdcCalibrator
import com.example.usb.RunAllState
import com.example.usb.StepLogFormatter
import com.example.usb.StepRunStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Mt7601uRxdcCalibratorTest {

    @Test
    fun `Linux rxdc_cal constants and intro outro BBP pairs match phy_c and regs_h exactly`() {
        assertEquals(0x1004, Mt7601uRxdcCalibrator.MT_MAC_SYS_CTRL)
        assertEquals(0x00000008, Mt7601uRxdcCalibrator.MT_MAC_SYS_CTRL_ENABLE_RX)
        assertEquals(20, Mt7601uRxdcCalibrator.RXDC_CAL_MAX_POLLS)
        assertEquals(158, Mt7601uRxdcCalibrator.RXDC_BBP_REG_SELECT)
        assertEquals(159, Mt7601uRxdcCalibrator.RXDC_BBP_REG_VALUE)
        assertEquals(0x8C, Mt7601uRxdcCalibrator.RXDC_BBP158_POLL_SEL)
        assertEquals(0x0C, Mt7601uRxdcCalibrator.RXDC_BBP159_DONE_VAL)
        assertEquals(14, Mt7601uRxdcCalibrator.TOTAL_INIT_CAL_ITEMS)

        assertEquals(
            listOf(
                158 to 0x8D,
                159 to 0xFC,
                158 to 0x8C,
                159 to 0x4C,
            ),
            Mt7601uRxdcCalibrator.RXDC_INTRO_PAIRS,
        )
        assertEquals(
            listOf(
                158 to 0x8D,
                159 to 0xE0,
            ),
            Mt7601uRxdcCalibrator.RXDC_OUTRO_PAIRS,
        )
    }

    @Test
    fun `rxdc intro and outro CMD_RANDOM_WRITE payloads encode MT_MCU_MEMMAP_BBP plus reg and values LE32`() {
        val intro = Mt7601uRxdcCalibrator.buildRxdcIntroPayload()
        assertEquals(4 * 8, intro.size)
        assertEquals(Mt7601uCalibrator.MT_MCU_MEMMAP_BBP + 158, Mt7601uProtocol.decodeLe32(intro, 0))
        assertEquals(0x8D, Mt7601uProtocol.decodeLe32(intro, 4))
        assertEquals(Mt7601uCalibrator.MT_MCU_MEMMAP_BBP + 159, Mt7601uProtocol.decodeLe32(intro, 8))
        assertEquals(0xFC, Mt7601uProtocol.decodeLe32(intro, 12))
        assertEquals(Mt7601uCalibrator.MT_MCU_MEMMAP_BBP + 158, Mt7601uProtocol.decodeLe32(intro, 16))
        assertEquals(0x8C, Mt7601uProtocol.decodeLe32(intro, 20))
        assertEquals(Mt7601uCalibrator.MT_MCU_MEMMAP_BBP + 159, Mt7601uProtocol.decodeLe32(intro, 24))
        assertEquals(0x4C, Mt7601uProtocol.decodeLe32(intro, 28))

        val outro = Mt7601uRxdcCalibrator.buildRxdcOutroPayload()
        assertEquals(2 * 8, outro.size)
        assertEquals(Mt7601uCalibrator.MT_MCU_MEMMAP_BBP + 158, Mt7601uProtocol.decodeLe32(outro, 0))
        assertEquals(0x8D, Mt7601uProtocol.decodeLe32(outro, 4))
        assertEquals(Mt7601uCalibrator.MT_MCU_MEMMAP_BBP + 159, Mt7601uProtocol.decodeLe32(outro, 8))
        assertEquals(0xE0, Mt7601uProtocol.decodeLe32(outro, 12))

        // Verify TXD framing uses CMD_RANDOM_WRITE (12) and CPU_TX_PORT (2)
        val packet = Mt7601uMcuTester.buildMcuCommandPacket(
            payload = outro,
            seq = 5,
            cmd = Mt7601uCalibrator.CMD_RANDOM_WRITE,
        )
        assertEquals(4 + outro.size + 4, packet.size)
        val txd = Mt7601uProtocol.decodeLe32(packet, 0)
        assertEquals(Mt7601uCalibrator.CMD_RANDOM_WRITE, (txd ushr 20) and 0x7F)
        assertEquals(5, (txd ushr 16) and 0x0F)
        assertEquals(outro.size, txd and 0xFFFF)
    }

    @Test
    fun `buildCopySummaryText anchors on Step 11 and includes 11-step Final summary on Step 11 failure`() {
        val summary5 =
            "=== STEP 11 SUMMARY: FAIL ===\nCallsRan=e (1/2) | FailedAt=[k] rxdc_cal\nPolls(e=4/20, k=20/20) | BBP R159 did not reach 0x0C\nMAC_SYS_CTRL=0x00000000 | BBP_R0=0x76\nError: RXDC_CAL_TIMEOUT(k)"
        val logs = listOf(
            LogEntry(1L, "01:00:00.000", LogLevel.WARN, "Old pre-Step11 warning", "Should be ignored"),
            LogEntry(2L, "01:00:01.000", LogLevel.STEP, "Step 11: RXDC Calibration", null),
            LogEntry(3L, "01:00:01.100", LogLevel.SUCCESS, "[e] rxdc_cal OK (R158/R159 polls=4, MAC_SYS_CTRL=0x00000000)", null),
            LogEntry(4L, "01:00:01.200", LogLevel.ERROR, "Step 11 FAIL at [k] rxdc_cal: timeout", "Unplug and replug the dongle"),
            LogEntry(5L, "01:00:01.210", LogLevel.ERROR, "=== STEP 11 SUMMARY: FAIL ===", summary5.substringAfter("\n")),
        )
        val runAllState = RunAllState(
            stepStatuses = List(10) { StepRunStatus.PASS } + listOf(StepRunStatus.FAIL),
            failedStep = 11,
            failedStepName = "RXDC Cal",
            failedSummary5Lines = summary5,
            macAddress = "AA:BB:CC:DD:EE:FF",
            bbpR0Byte = 0x76,
            completed = true,
            allPassed = false,
        )

        val copied = StepLogFormatter.buildCopySummaryText(logs, runAllState, maxLines = 40)
        val lines = copied.lines()
        assertTrue(lines[0].startsWith("Final: 1:PASS"))
        assertTrue(lines[0].contains("11:FAIL"))
        assertTrue(lines[0].contains("MAC=AA:BB:CC:DD:EE:FF"))
        assertTrue(lines[0].contains("BBP R0=0x76"))
        assertTrue(lines.contains("=== STEP 11 SUMMARY: FAIL ==="))
        assertTrue(lines.contains("Error: RXDC_CAL_TIMEOUT(k)"))
        assertTrue(lines.contains("[ERROR] Step 11 FAIL at [k] rxdc_cal: timeout"))
        assertFalse(copied.contains("Old pre-Step11 warning"))
    }
}
