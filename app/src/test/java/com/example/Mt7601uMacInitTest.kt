package com.example

import com.example.usb.Mt7601uMacInitializer
import com.example.usb.Mt7601uProtocol
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Mt7601uMacInitTest {

    @Test
    fun macAddressEncodingMatchesLinuxSetMacAddr() {
        val mac = byteArrayOf(0x00, 0x0C, 0x43, 0x76, 0x01, 0x2A)
        assertTrue(Mt7601uMacInitializer.isValidUnicastMac(mac))

        val dw0 = Mt7601uMacInitializer.buildMacAddrDw0(mac)
        val dw1 = Mt7601uMacInitializer.buildMacAddrDw1(mac)

        assertEquals(0x76430C00, dw0)
        // U2ME_MASK (0xFF << 16) | LE16(0x01, 0x2A) = 0x00FF2A01
        assertEquals(0x00FF2A01, dw1)
        assertEquals("00:0C:43:76:01:2A", Mt7601uMacInitializer.formatMacBytes(mac))
    }

    @Test
    fun invalidOrMulticastMacFallsBackToUnicastLocallyAdministered() {
        val allZeros = ByteArray(6)
        val (sanitizedZero, wasValidZero) = Mt7601uMacInitializer.sanitizeOrFallbackMac(allZeros)
        assertFalse(wasValidZero)
        assertTrue(Mt7601uMacInitializer.isValidUnicastMac(sanitizedZero))

        val multicast = byteArrayOf(0x01, 0x11, 0x22, 0x33, 0x44, 0x55)
        val (sanitizedMcast, wasValidMcast) = Mt7601uMacInitializer.sanitizeOrFallbackMac(multicast)
        assertFalse(wasValidMcast)
        assertTrue(Mt7601uMacInitializer.isValidUnicastMac(sanitizedMcast))
        assertArrayEquals(
            byteArrayOf(0x02, 0x11, 0x22, 0x33, 0x44, 0x55),
            sanitizedMcast,
        )
    }

    @Test
    fun macInitTableMatchesLinuxInitvalsAndLeavesRxTxDisabled() {
        assertEquals(25, Mt7601uMacInitializer.MAC_COMMON_VALS.size)
        assertEquals(17, Mt7601uMacInitializer.MAC_CHIP_VALS.size)
        assertEquals(43, Mt7601uMacInitializer.MAC_INIT_TABLE.size)

        val sysCtrl = Mt7601uMacInitializer.MAC_INIT_TABLE.first {
            it.offset == Mt7601uMacInitializer.MT_MAC_SYS_CTRL
        }
        assertEquals(0x00000000, sysCtrl.value)

        val bcn0 = Mt7601uMacInitializer.MAC_INIT_TABLE.first { it.name == "MT_BCN_OFFSET(0)" }
        val bcn1 = Mt7601uMacInitializer.MAC_INIT_TABLE.first { it.name == "MT_BCN_OFFSET(1)" }
        assertEquals(0x041C, bcn0.offset)
        assertEquals(0x0420, bcn1.offset)
        assertEquals(0x18100800, bcn0.value)
        assertEquals(0x38302820, bcn1.value)

        val auxClk = Mt7601uMacInitializer.MAC_INIT_TABLE.last()
        assertEquals(Mt7601uMacInitializer.MT_AUX_CLK_CFG, auxClk.offset)
        assertEquals(0x00000000, auxClk.value)
    }

    @Test
    fun usbRxDmaConfigEnablesBulkAndClearsAggregationAndDropPad() {
        val initial = Mt7601uMacInitializer.MT_USB_DMA_CFG_RX_BULK_AGG_EN or
            Mt7601uMacInitializer.MT_USB_DMA_CFG_RX_DROP_OR_PAD or
            0x00002080

        val configured = Mt7601uMacInitializer.buildUsbRxDmaConfigValue(initial)
        assertTrue((configured and Mt7601uProtocol.MT_USB_DMA_CFG_RX_BULK_EN) != 0)
        assertTrue((configured and Mt7601uProtocol.MT_USB_DMA_CFG_TX_BULK_EN) != 0)
        assertEquals(0, configured and Mt7601uMacInitializer.MT_USB_DMA_CFG_RX_BULK_AGG_EN)
        assertEquals(0, configured and Mt7601uMacInitializer.MT_USB_DMA_CFG_RX_DROP_OR_PAD)
        assertEquals(0x00C02080, configured)
    }
}
