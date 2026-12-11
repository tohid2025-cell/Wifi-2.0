package com.example

import com.example.usb.Mt7601uBbpWcidInitializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Mt7601uBbpWcidTest {

    @Test
    fun bbpCsrReadRequestAndBusyHelpersSupportSerialAndParallelModes() {
        val reqSerialR0 = Mt7601uBbpWcidInitializer.buildBbpReadRequestValue(0, Mt7601uBbpWcidInitializer.BbpReadMode.SERIAL)
        // BIT(17) BUSY | BIT(16) READ | (0 << 8) == 0x00030000
        assertEquals(0x00030000, reqSerialR0)
        assertTrue(Mt7601uBbpWcidInitializer.isBbpBusy(reqSerialR0))

        val reqParallelR0 = Mt7601uBbpWcidInitializer.buildBbpReadRequestValue(0, Mt7601uBbpWcidInitializer.BbpReadMode.PARALLEL)
        // BIT(19) RW_MODE | BIT(17) BUSY | BIT(16) READ | (0 << 8) == 0x000B0000
        assertEquals(0x000B0000, reqParallelR0)
        assertTrue(Mt7601uBbpWcidInitializer.isBbpBusy(reqParallelR0))

        val reqSerialR12 = Mt7601uBbpWcidInitializer.buildBbpReadRequestValue(0x12)
        assertEquals(0x00031200, reqSerialR12)
        val reqParallelR12 = Mt7601uBbpWcidInitializer.buildBbpReadRequestValue(0x12, Mt7601uBbpWcidInitializer.BbpReadMode.PARALLEL)
        assertEquals(0x000B1200, reqParallelR12)

        // BIT(31) is NOT the BUSY bit on MT7601U; bit 17 cleared means not busy
        assertFalse(Mt7601uBbpWcidInitializer.isBbpBusy(0x80090076L.toInt()))
        val doneCsr = 0x00010076
        assertFalse(Mt7601uBbpWcidInitializer.isBbpBusy(doneCsr))
        assertEquals(0x76, Mt7601uBbpWcidInitializer.extractBbpReadValue(doneCsr))

        // 10 tries per mode + fallback reset: MT_MAC_SYS_CTRL (0x1004) = 0x03 (MAC_SRST | BBP_HRST, no RX/TX)
        assertEquals(10, Mt7601uBbpWcidInitializer.BBP_READY_MAX_TRIES)
        assertEquals(0x03, Mt7601uBbpWcidInitializer.MT_MAC_SYS_CTRL_RESET_BITS)
        assertEquals(1L, Mt7601uBbpWcidInitializer.BBP_FALLBACK_RESET_ASSERT_DELAY_MS)
        assertEquals(10L, Mt7601uBbpWcidInitializer.BBP_FALLBACK_RESET_SETTLE_DELAY_MS)
    }

    @Test
    fun bbpVersionReadyChecksNonZeroAndNonFf() {
        assertFalse(Mt7601uBbpWcidInitializer.isBbpVersionReady(0x00))
        assertFalse(Mt7601uBbpWcidInitializer.isBbpVersionReady(0xFF))
        assertTrue(Mt7601uBbpWcidInitializer.isBbpVersionReady(0x05))
        assertTrue(Mt7601uBbpWcidInitializer.isBbpVersionReady(0x76))
    }

    @Test
    fun wcidKeyAndAttrMemoryTablesMatchLinuxInit() {
        val wcidWrites = Mt7601uBbpWcidInitializer.buildWcidMemWrites()
        assertEquals(256, wcidWrites.size)
        assertEquals(0x1800, wcidWrites.first().offset)
        assertEquals(-1, wcidWrites.first().value)
        assertEquals(0x1804, wcidWrites[1].offset)
        assertEquals(0x00FFFFFF, wcidWrites[1].value)
        assertEquals(0x1BFC, wcidWrites.last().offset)
        assertEquals(0x00FFFFFF, wcidWrites.last().value)

        val keyWrites = Mt7601uBbpWcidInitializer.buildKeyMemWrites()
        assertEquals(4, keyWrites.size)
        assertEquals(0xB000, keyWrites.first().offset)
        assertEquals(0xB00C, keyWrites.last().offset)
        assertTrue(keyWrites.all { it.value == 0x00000000 })

        val attrWrites = Mt7601uBbpWcidInitializer.buildWcidAttrMemWrites()
        assertEquals(256, attrWrites.size)
        assertEquals(0xA800, attrWrites.first().offset)
        assertEquals(0xABFC, attrWrites.last().offset)
        assertTrue(attrWrites.all { it.value == 0x00000001 })
    }

    @Test
    fun counterRegistersCoverRxAndTxStaCnt0To2() {
        val expectedOffsets = listOf(0x1700, 0x1704, 0x1708, 0x170C, 0x1710, 0x1714)
        assertEquals(expectedOffsets, Mt7601uBbpWcidInitializer.COUNTER_REGISTERS.map { it.second })
    }
}
