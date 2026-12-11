package com.example

import com.example.usb.CompactLogProcessor
import com.example.usb.LogLevel
import com.example.usb.StepLogFormatter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CompactLogProcessorTest {

    private data class Emitted(
        val level: LogLevel,
        val title: String,
        val detail: String?,
    )

    @Test
    fun step6RegisterLoopCompactsToOneLinePerRegisterWithDetailOnlyOnEdgesOrMismatch() {
        val processor = CompactLogProcessor()
        val out = mutableListOf<Emitted>()
        val emit: (LogLevel, String, String?) -> Unit = { l, t, d -> out += Emitted(l, t, d) }

        // Entry #1 (first try -> keeps raw USB detail)
        processor.process(LogLevel.STEP, "[01/43] (mac_common_vals) MT_LEGACY_BASIC_RATE (0x1408) <= 0x0000015F", null, emit)
        processor.process(LogLevel.TX, "WRITE MT_LEGACY_BASIC_RATE[lo] (addr=0x1408, val=0x015F) -> ret=0", "lo raw", emit)
        processor.process(LogLevel.TX, "WRITE MT_LEGACY_BASIC_RATE[hi] (addr=0x140A, val=0x0000) -> ret=0", "hi raw", emit)
        processor.process(LogLevel.RX, "MT_LEGACY_BASIC_RATE [read-back] (0x1408) = 0x0000015F (ret=4)", "rb raw", emit)
        processor.process(LogLevel.INFO, "VERIFIED MT_LEGACY_BASIC_RATE (0x1408) == 0x0000015F", null, emit)

        // Entry #7 (middle entry -> 1 line, NO raw detail)
        processor.process(LogLevel.STEP, "[07/43] (mac_common_vals) MT_TX_RTS_CFG (0x1344) <= 0x00092B20", null, emit)
        processor.process(LogLevel.TX, "WRITE MT_TX_RTS_CFG[lo] (addr=0x1344, val=0x2B20) -> ret=0", "lo raw", emit)
        processor.process(LogLevel.TX, "WRITE MT_TX_RTS_CFG[hi] (addr=0x1346, val=0x0009) -> ret=0", "hi raw", emit)
        processor.process(LogLevel.RX, "MT_TX_RTS_CFG [read-back] (0x1344) = 0x00092B20 (ret=4)", "rb raw", emit)
        processor.process(LogLevel.INFO, "VERIFIED MT_TX_RTS_CFG (0x1344) == 0x00092B20", null, emit)

        // Entry #8 (read-back mismatch -> WARN with raw detail)
        processor.process(LogLevel.STEP, "[08/43] (mac_common_vals) MT_MAX_LEN_CFG (0x1018) <= 0x00003E3F", null, emit)
        processor.process(LogLevel.TX, "WRITE MT_MAX_LEN_CFG[lo] (addr=0x1018, val=0x3E3F) -> ret=0", "lo raw", emit)
        processor.process(LogLevel.TX, "WRITE MT_MAX_LEN_CFG[hi] (addr=0x101A, val=0x0000) -> ret=0", "hi raw", emit)
        processor.process(LogLevel.RX, "MT_MAX_LEN_CFG [read-back] (0x1018) = 0x00003E3E (ret=4)", "rb raw", emit)
        processor.process(
            LogLevel.WARN,
            "READ-BACK DIFF: MT_MAX_LEN_CFG (0x1018) wrote=0x00003E3F, read=0x00003E3E",
            "Expected 0x00003E3F, actual 0x00003E3E",
            emit,
        )
        processor.flush(emit)

        assertEquals(3, out.size)
        assertEquals("[01/43] LEGACY_BASIC_RATE 0x1408 <= 0x0000015F OK", out[0].title)
        assertTrue(!out[0].detail.isNullOrBlank())

        assertEquals("[07/43] TX_RTS_CFG 0x1344 <= 0x00092B20 OK", out[1].title)
        assertNull(out[1].detail)

        assertEquals("[08/43] MAX_LEN_CFG 0x1018 <= 0x00003E3F DIFF (read=0x00003E3E)", out[2].title)
        assertEquals(LogLevel.WARN, out[2].level)
        assertTrue(!out[2].detail.isNullOrBlank())
    }

    @Test
    fun retryLoopLogsOnlyFirstLastAndSummary() {
        val processor = CompactLogProcessor()
        val out = mutableListOf<Emitted>()
        val emit: (LogLevel, String, String?) -> Unit = { l, t, d -> out += Emitted(l, t, d) }

        for (attempt in 1..4) {
            processor.process(
                LogLevel.WARN,
                "controlTransfer IN: MT_MAC_CSR0 attempt $attempt/10 -> ret=-1",
                "bmRequestType=0xC0, bRequest=0x07, wIndex=0x1000",
                emit,
            )
        }
        processor.process(
            LogLevel.RX,
            "controlTransfer IN: MT_MAC_CSR0 (0x1000) = 0x76010500 (ret=4)",
            "Raw LE: 00 05 01 76",
            emit,
        )
        processor.flush(emit)

        assertEquals(4, out.size)
        assertTrue(out[0].title.contains("attempt 1/10"))
        assertTrue(out[1].title.contains("attempt 4/10"))
        assertTrue(out[2].title.contains("Retry summary"))
        assertTrue(out[2].title.contains("4 failed attempt(s) -> OK"))
        assertEquals("MT_MAC_CSR0 0x1000 => 0x76010500 OK", out[3].title)
        assertNull(out[3].detail)
    }

    @Test
    fun fiveLineStepSummaryContainsExactlyFiveLines() {
        val (title, detail) = StepLogFormatter.formatFiveLineStepSummary(
            step = 7,
            passed = true,
            keyLine2 = "BBP_R0=0x76 | 0x101C=0x00010076 | try=1/20 | fallback=NO",
            keyLine3 = "Cleared 516 words (WCID=256, Key=4, Attr=256) | counters=6",
            statusLine4 = "diffs=0 | MAC_SYS_CTRL=0x00000000 (RX/TX off)",
            errorCode = "NONE",
        )
        val combined = "$title\n$detail"
        val lines = combined.lines()
        assertEquals(5, lines.size)
        assertEquals("=== STEP 7 SUMMARY: PASS ===", lines[0])
        assertEquals("Error: NONE", lines[4])
    }
}
