package com.example

import com.example.usb.Mt7601uProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Mt7601uProtocolTest {

    @Test
    fun `decodeLe32 decodes MT_ASIC_VERSION and checks 7601 upper half`() {
        // 0x76010001 in little-endian: 01 00 01 76
        val bytes = byteArrayOf(0x01, 0x00, 0x01, 0x76)
        val decoded = Mt7601uProtocol.decodeLe32(bytes)
        assertEquals(0x76010001, decoded)
        assertTrue(Mt7601uProtocol.isExpectedMt7601uAsic(decoded))
        assertEquals("0x76010001", Mt7601uProtocol.formatU32Hex(decoded))
    }

    @Test
    fun `isExpectedMt7601uAsic returns false for non-7601 value`() {
        val decoded = Mt7601uProtocol.decodeLe32(byteArrayOf(0x00, 0x00, 0x72, 0x76))
        assertFalse(Mt7601uProtocol.isExpectedMt7601uAsic(decoded))
    }

    @Test
    fun `constants match Linux mt7601u driver values`() {
        assertEquals(0xC0, Mt7601uProtocol.BM_REQUEST_TYPE_VENDOR_IN)
        assertEquals(0x40, Mt7601uProtocol.BM_REQUEST_TYPE_VENDOR_OUT)
        assertEquals(0x01, Mt7601uProtocol.MT_VEND_DEV_MODE)
        assertEquals(0x02, Mt7601uProtocol.MT_VEND_WRITE)
        assertEquals(0x07, Mt7601uProtocol.MT_VEND_MULTI_READ)
        assertEquals(0x42, Mt7601uProtocol.MT_VEND_WRITE_FCE)
        assertEquals(0x0000, Mt7601uProtocol.MT_ASIC_VERSION)
        assertEquals(0x0020, Mt7601uProtocol.MT_CMB_CTRL)
        assertEquals(0x0080, Mt7601uProtocol.MT_WLAN_FUN_CTRL)
        assertEquals(0x0230, Mt7601uProtocol.MT_FCE_DMA_ADDR)
        assertEquals(0x0234, Mt7601uProtocol.MT_FCE_DMA_LEN)
        assertEquals(0x0238, Mt7601uProtocol.MT_USB_DMA_CFG)
        assertEquals(0x0400, Mt7601uProtocol.MT_PBF_SYS_CTRL)
        assertEquals(0x0404, Mt7601uProtocol.MT_PBF_CFG)
        assertEquals(0x0730, Mt7601uProtocol.MT_MCU_COM_REG0)
        assertEquals(0x0734, Mt7601uProtocol.MT_MCU_COM_REG1)
        assertEquals(0x0800, Mt7601uProtocol.MT_FCE_PSE_CTRL)
        assertEquals(0x09A0, Mt7601uProtocol.MT_TX_CPU_FROM_FCE_BASE_PTR)
        assertEquals(0x09A4, Mt7601uProtocol.MT_TX_CPU_FROM_FCE_MAX_COUNT)
        assertEquals(0x09A8, Mt7601uProtocol.MT_TX_CPU_FROM_FCE_CPU_DESC_IDX)
        assertEquals(0x09C4, Mt7601uProtocol.MT_FCE_PDMA_GLOBAL_CONF)
        assertEquals(0x0A6C, Mt7601uProtocol.MT_FCE_SKIP_FS)
        assertEquals(0x1000, Mt7601uProtocol.MT_MAC_CSR0)
        assertEquals(0x80000, Mt7601uProtocol.MT_MCU_DLM_OFFSET)
        assertEquals(300, Mt7601uProtocol.MT_VEND_REQ_TOUT_MS)
        assertEquals(5L, Mt7601uProtocol.MT_VEND_RETRY_DELAY_MS)
        assertEquals(2, Mt7601uProtocol.CPU_TX_PORT)
        assertEquals(0, Mt7601uProtocol.DMA_PACKET)
        assertEquals(0x3800, Mt7601uProtocol.MCU_FW_URB_MAX_PAYLOAD)
        assertEquals(0x1000, Mt7601uProtocol.DEFAULT_FW_CHUNK_SIZE)
    }

    @Test
    fun `parseFirmwareImage parses valid 32B header, 64B IVB, ILM, and DLM`() {
        val ilmLen = 64 + 16
        val dlmLen = 12
        val total = Mt7601uProtocol.MT_FW_HEADER_SIZE + ilmLen + dlmLen
        val blob = ByteArray(total)
        Mt7601uProtocol.writeLe32(blob, 0, ilmLen)
        Mt7601uProtocol.writeLe32(blob, 4, dlmLen)
        // build_ver = 0x0102, fw_ver = 0x0304
        blob[8] = 0x02
        blob[9] = 0x01
        blob[10] = 0x04
        blob[11] = 0x03
        "201308291727".toByteArray(Charsets.US_ASCII).copyInto(blob, destinationOffset = 16)
        blob[Mt7601uProtocol.MT_FW_HEADER_SIZE] = 0x5A.toByte() // first IVB byte
        blob[Mt7601uProtocol.MT_FW_HEADER_SIZE + 64] = 0xA5.toByte() // first ILM body byte
        blob[Mt7601uProtocol.MT_FW_HEADER_SIZE + ilmLen] = 0x7E.toByte() // first DLM byte

        val parsed = Mt7601uProtocol.parseFirmwareImage(blob)
        assertTrue(parsed.isSuccess)
        val img = parsed.getOrThrow()
        assertEquals(total, img.totalSize)
        assertEquals(ilmLen, img.ilmLen)
        assertEquals(dlmLen, img.dlmLen)
        assertEquals(0x0102, img.buildVer)
        assertEquals(0x0304, img.fwVer)
        assertEquals("201308291727", img.buildTime)
        assertEquals(64, img.ivb.size)
        assertEquals(0x5A.toByte(), img.ivb[0])
        assertEquals(16, img.ilmBody.size)
        assertEquals(0xA5.toByte(), img.ilmBody[0])
        assertEquals(12, img.dlmBody.size)
        assertEquals(0x7E.toByte(), img.dlmBody[0])
    }

    @Test
    fun `parseFirmwareImage rejects empty file and HTML error pages`() {
        assertTrue(Mt7601uProtocol.parseFirmwareImage(ByteArray(0)).isFailure)
        val html = "<!DOCTYPE html><html><title>404 Not Found</title></html>".toByteArray()
        assertTrue(Mt7601uProtocol.looksLikeHtmlError(html))
        assertTrue(Mt7601uProtocol.parseFirmwareImage(html).isFailure)
    }

    @Test
    fun `buildDmaFwChunkPacket prepends LE TXD and pads to 4-byte boundary plus 4 trailing bytes`() {
        val payload = byteArrayOf(0x11, 0x22, 0x33, 0x44, 0x55) // 5 bytes -> rounded up to 8
        val packet = Mt7601uProtocol.buildDmaFwChunkPacket(payload)
        // Total: 4 (TXD) + 8 (roundUp4(5)) + 4 (trailing pad) = 16
        assertEquals(16, packet.size)
        val expectedTxd = Mt7601uProtocol.buildDmaTxDescriptor(len = 5)
        assertEquals(expectedTxd, Mt7601uProtocol.decodeLe32(packet, 0))
        assertEquals(0x11.toByte(), packet[4])
        assertEquals(0x55.toByte(), packet[8])
        assertEquals(0.toByte(), packet[9])
        assertEquals(0.toByte(), packet[15])
    }

    @Test
    fun `eeprom reader constants and kick word match Linux mt7601u eeprom_c`() {
        assertEquals(0x0024, com.example.usb.Mt7601uEepromReader.MT_EFUSE_CTRL)
        assertEquals(0x0028, com.example.usb.Mt7601uEepromReader.mtEfuseDataOffset(0))
        assertEquals(0x002C, com.example.usb.Mt7601uEepromReader.mtEfuseDataOffset(1))
        assertEquals(0x0030, com.example.usb.Mt7601uEepromReader.mtEfuseDataOffset(2))
        assertEquals(0x0034, com.example.usb.Mt7601uEepromReader.mtEfuseDataOffset(3))
        assertEquals(0x0208, com.example.usb.Mt7601uEepromReader.MT_WPDMA_GLO_CFG)
        assertEquals(256, com.example.usb.Mt7601uEepromReader.MT7601U_EEPROM_SIZE)

        // Preserve MT_EFUSE_CTRL_SEL (bit 31), clear AIN & MODE, set addr=0x30 in [25:16], mode=0 in [7:6], KICK=bit 30
        val currentCtrl = com.example.usb.Mt7601uEepromReader.MT_EFUSE_CTRL_SEL or 0x00F000C0
        val kick = com.example.usb.Mt7601uEepromReader.buildEfuseCtrlKickValue(
            currentCtrl = currentCtrl,
            addr = 0x34,
            mode = com.example.usb.Mt7601uEepromReader.MT_EE_READ,
        )
        assertEquals(
            com.example.usb.Mt7601uEepromReader.MT_EFUSE_CTRL_SEL or
                com.example.usb.Mt7601uEepromReader.MT_EFUSE_CTRL_KICK or
                (0x30 shl 16),
            kick,
        )
    }

    @Test
    fun `parseEepromBytes extracts chipId, EEPROM ver, FAE, MAC address, and 64B dump`() {
        val raw = ByteArray(256) { it.toByte() }
        raw[0] = 0x01
        raw[1] = 0x76 // 0x7601 LE
        raw[2] = 0x0A // FAE
        raw[3] = 0x0C // EEPROM ver
        raw[4] = 0x7C.toByte()
        raw[5] = 0xDD.toByte()
        raw[6] = 0x90.toByte()
        raw[7] = 0x12
        raw[8] = 0x34
        raw[9] = 0x56

        val parsed = com.example.usb.Mt7601uEepromReader.parseEepromBytes(raw, efuseSelPresent = true)
        assertEquals(0x7601, parsed.chipId)
        assertEquals(0x0A, parsed.faeVersion)
        assertEquals(0x0C, parsed.eepromVersion)
        assertEquals("7C:DD:90:12:34:56", parsed.macAddress)
        assertTrue(parsed.efuseSelPresent)

        val dump = parsed.first64HexDump()
        assertTrue(dump.startsWith("0x0000: 01 76 0A 0C 7C DD 90 12 34 56"))
        assertTrue(dump.contains("0x0030:"))
    }
}
