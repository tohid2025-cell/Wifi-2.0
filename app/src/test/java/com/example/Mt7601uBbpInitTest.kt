package com.example

import com.example.usb.Mt7601uBbpInitializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Mt7601uBbpInitTest {

    @Test
    fun bbpTablesMatchLinuxInitvalsCountsAndBoundaryEntries() {
        assertEquals(16, Mt7601uBbpInitializer.BBP_COMMON_VALS.size)
        assertEquals(150, Mt7601uBbpInitializer.BBP_CHIP_VALS.size)
        assertEquals(166, Mt7601uBbpInitializer.BBP_INIT_TABLE.size)

        // bbp_common_vals first and last
        assertEquals(65, Mt7601uBbpInitializer.BBP_COMMON_VALS.first().reg)
        assertEquals(0x2C, Mt7601uBbpInitializer.BBP_COMMON_VALS.first().value)
        assertEquals(106, Mt7601uBbpInitializer.BBP_COMMON_VALS.last().reg)
        assertEquals(0x35, Mt7601uBbpInitializer.BBP_COMMON_VALS.last().value)

        // bbp_chip_vals first and last
        assertEquals(1, Mt7601uBbpInitializer.BBP_CHIP_VALS.first().reg)
        assertEquals(0x04, Mt7601uBbpInitializer.BBP_CHIP_VALS.first().value)
        assertEquals(196, Mt7601uBbpInitializer.BBP_CHIP_VALS.last().reg)
        assertEquals(0x5A, Mt7601uBbpInitializer.BBP_CHIP_VALS.last().value)

        // All BBP register numbers and values fit in u8
        assertTrue(Mt7601uBbpInitializer.BBP_INIT_TABLE.all { it.reg in 0..255 && it.value in 0..255 })
    }

    @Test
    fun serialWriteAndReadCsrCommandsEncodeBusyAndRegBitsCorrectly() {
        // write = BUSY (0x00020000) | (65 << 8) | 0x2C == 0x0002412C
        assertEquals(0x0002412C, Mt7601uBbpInitializer.buildBbpSerialWriteCommand(65, 0x2C))
        // read  = 0x00030000 | (65 << 8) == 0x00034100
        assertEquals(0x00034100, Mt7601uBbpInitializer.buildBbpSerialReadCommand(65))
        assertTrue(Mt7601uBbpInitializer.isBbpBusy(0x0002412C))
        assertTrue(Mt7601uBbpInitializer.isBbpBusy(0x00034100))
        assertFalse(Mt7601uBbpInitializer.isBbpBusy(0x0001412C))
        assertEquals(0x2C, Mt7601uBbpInitializer.extractBbpValue(0x0001412C))
    }

    @Test
    fun compactRegLineFormatsOkAndMismatchClearly() {
        val okLine = Mt7601uBbpInitializer.formatCompactRegLine(
            index1Based = 12,
            totalCount = 166,
            bbpReg = 65,
            writtenValue = 0x2C,
            readBackValue = 0x2C,
        )
        assertEquals("[12/166] BBP R65 <= 0x2C OK", okLine)

        val mismatchLine = Mt7601uBbpInitializer.formatCompactRegLine(
            index1Based = 20,
            totalCount = 166,
            bbpReg = 47,
            writtenValue = 0x80,
            readBackValue = 0x00,
        )
        assertTrue(mismatchLine.contains("BBP R47 <= 0x80 MISMATCH"))
        assertTrue(mismatchLine.contains("read=0x00"))
    }
}
