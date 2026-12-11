package com.example

import com.example.usb.Mt7601uRfInitializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Mt7601uRfInitTest {

    @Test
    fun `rf init tables match exact mainline Linux initvals_phy_h counts and boundary entries`() {
        assertEquals(44, Mt7601uRfInitializer.RF_CENTRAL_VALS.size)
        assertEquals(60, Mt7601uRfInitializer.RF_CHANNEL_VALS.size)
        assertEquals(59, Mt7601uRfInitializer.RF_VGA_VALS.size)
        assertEquals(164, Mt7601uRfInitializer.TOTAL_RF_INIT_ENTRIES)

        val seq = Mt7601uRfInitializer.buildRfInitSequence(0x0B)
        assertEquals(164, seq.size)
        // First entry is B0 R12 = rf_freq_off
        assertEquals(Mt7601uRfInitializer.RfRegEntry(0, 12, 0x0B, "eeprom_rf_freq_off"), seq.first())
        // rf_central boundaries & gap around R12
        assertEquals(Mt7601uRfInitializer.RfRegEntry(0, 0, 0x02, "rf_central"), Mt7601uRfInitializer.RF_CENTRAL_VALS.first())
        assertEquals(Mt7601uRfInitializer.RfRegEntry(0, 11, 0x21, "rf_central"), Mt7601uRfInitializer.RF_CENTRAL_VALS[11])
        assertEquals(Mt7601uRfInitializer.RfRegEntry(0, 13, 0x00, "rf_central"), Mt7601uRfInitializer.RF_CENTRAL_VALS[12])
        assertEquals(Mt7601uRfInitializer.RfRegEntry(0, 44, 0x00, "rf_central"), Mt7601uRfInitializer.RF_CENTRAL_VALS.last())
        // rf_channel boundaries & gap R49 -> R54
        assertEquals(Mt7601uRfInitializer.RfRegEntry(4, 0, 0x01, "rf_channel"), Mt7601uRfInitializer.RF_CHANNEL_VALS.first())
        assertEquals(Mt7601uRfInitializer.RfRegEntry(4, 49, 0x1A, "rf_channel"), Mt7601uRfInitializer.RF_CHANNEL_VALS[49])
        assertEquals(Mt7601uRfInitializer.RfRegEntry(4, 54, 0x07, "rf_channel"), Mt7601uRfInitializer.RF_CHANNEL_VALS[50])
        assertEquals(Mt7601uRfInitializer.RfRegEntry(4, 63, 0x00, "rf_channel"), Mt7601uRfInitializer.RF_CHANNEL_VALS.last())
        // rf_vga boundaries & gap R35 -> R41
        assertEquals(Mt7601uRfInitializer.RfRegEntry(5, 0, 0x47, "rf_vga"), Mt7601uRfInitializer.RF_VGA_VALS.first())
        assertEquals(Mt7601uRfInitializer.RfRegEntry(5, 35, 0x01, "rf_vga"), Mt7601uRfInitializer.RF_VGA_VALS[35])
        assertEquals(Mt7601uRfInitializer.RfRegEntry(5, 41, 0x00, "rf_vga"), Mt7601uRfInitializer.RF_VGA_VALS[36])
        assertEquals(Mt7601uRfInitializer.RfRegEntry(5, 63, 0x00, "rf_vga"), Mt7601uRfInitializer.RF_VGA_VALS.last())
    }

    @Test
    fun `MT_RF_CSR_CFG 0x0500 bit layout matches Linux regs_h and phy_c`() {
        assertEquals(0x0500, Mt7601uRfInitializer.MT_RF_CSR_CFG)

        // Write B4 R49 <= 0x1A:
        //   DATA = 0x1A
        //   REG_ID = 49 << 8 = 0x3100
        //   REG_BANK = 4 << 14 = 0x10000
        //   WR = BIT(30) = 0x40000000
        //   KICK = BIT(31) = 0x80000000
        val wrCmd = Mt7601uRfInitializer.buildRfCsrWriteCommand(bank = 4, offset = 49, value = 0x1A)
        assertEquals(0xC001311A.toInt(), wrCmd)
        assertTrue(Mt7601uRfInitializer.isRfKickBusy(wrCmd))
        assertEquals(4, Mt7601uRfInitializer.extractRfBank(wrCmd))
        assertEquals(49, Mt7601uRfInitializer.extractRfRegId(wrCmd))
        assertEquals(0x1A, Mt7601uRfInitializer.extractRfData(wrCmd))

        // Read B5 R35:
        //   REG_ID = 35 << 8 = 0x2300
        //   REG_BANK = 5 << 14 = 0x14000
        //   KICK = BIT(31) = 0x80000000 (WR=0)
        val rdCmd = Mt7601uRfInitializer.buildRfCsrReadCommand(bank = 5, offset = 35)
        assertEquals(0x80016300.toInt(), rdCmd)
        assertTrue(Mt7601uRfInitializer.isRfKickBusy(rdCmd))
        assertEquals(0, wrCmd and (1 shl 29))
        assertEquals(0, rdCmd and Mt7601uRfInitializer.MT_RF_CSR_CFG_WR)

        val doneCsr = (5 shl 14) or (35 shl 8) or 0x01
        assertFalse(Mt7601uRfInitializer.isRfKickBusy(doneCsr))
        assertEquals(5, Mt7601uRfInitializer.extractRfBank(doneCsr))
        assertEquals(35, Mt7601uRfInitializer.extractRfRegId(doneCsr))
        assertEquals(0x01, Mt7601uRfInitializer.extractRfData(doneCsr))
    }

    @Test
    fun `computeRfFreqOffset matches Linux eeprom_c arithmetic`() {
        assertEquals(0x0B, Mt7601uRfInitializer.computeRfFreqOffset(0x0B, 0xFF))
        assertEquals(0x0E, Mt7601uRfInitializer.computeRfFreqOffset(0x0B, 0x03))
        assertEquals(0x08, Mt7601uRfInitializer.computeRfFreqOffset(0x0B, 0x83))
        assertEquals(0x00, Mt7601uRfInitializer.computeRfFreqOffset(0xFF, 0xFF))
    }

    @Test
    fun `compact log formatting produces exact OK and MISMATCH lines`() {
        assertEquals(
            "[12/164] RF B0 R12 <= 0x0B OK",
            Mt7601uRfInitializer.formatCompactRegLine(12, 164, 0, 12, 0x0B, 0x0B),
        )
        assertEquals(
            "[46/164] RF B4 R0 <= 0x01 MISMATCH (read=0x00, ignored)",
            Mt7601uRfInitializer.formatCompactRegLine(46, 164, 4, 0, 0x01, 0x00),
        )
    }
}
