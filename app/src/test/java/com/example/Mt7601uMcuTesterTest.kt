package com.example

import com.example.usb.Mt7601uMcuTester
import com.example.usb.Mt7601uProtocol
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Mt7601uMcuTesterTest {

    @Test
    fun `CMD_FUN_SET_OP Q_SELECT packet matches Linux mt7601u mcu_c and dma_h`() {
        val packet = Mt7601uMcuTester.buildFunctionSelectPacket(
            seq = 1,
            funcId = Mt7601uMcuTester.Q_SELECT,
            value = 1,
        )

        // Total = 4B TXD + 8B payload (id=1, val=1) + 4B trailing zeros = 16 bytes
        assertEquals(16, packet.size)

        // Expected TXD:
        // INFO_TYPE = DMA_COMMAND (1) << 30 = 0x40000000
        // D_PORT    = CPU_TX_PORT (2) << 27 = 0x10000000
        // CMD_TYPE  = CMD_FUN_SET_OP (1) << 20 = 0x00100000
        // CMD_SEQ   = 1 << 16 = 0x00010000
        // LEN       = 8
        // -> 0x50110008 -> LE: 08 00 11 50
        assertEquals(0x50110008, Mt7601uProtocol.decodeLe32(packet, 0))

        val expectedBytes = byteArrayOf(
            0x08, 0x00, 0x11, 0x50, // TXD
            0x01, 0x00, 0x00, 0x00, // __le32 id = Q_SELECT (1)
            0x01, 0x00, 0x00, 0x00, // __le32 value = 1
            0x00, 0x00, 0x00, 0x00, // 4 trailing zero bytes
        )
        assertArrayEquals(expectedBytes, packet)
    }

    @Test
    fun `unaligned payload is zero padded to 4B boundary plus 4 trailing zero bytes`() {
        val payload = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte(), 0xEE.toByte())
        val packet = Mt7601uMcuTester.buildMcuCommandPacket(
            payload = payload,
            seq = 5,
            cmd = 8,
        )

        // 4B TXD + 8B aligned payload + 4B trailing zeros = 16 bytes
        assertEquals(16, packet.size)
        // INFO_LEN in TXD uses round_up(5, 4) = 8 per mt7601u_dma_skb_wrap
        assertEquals(0x50850008, Mt7601uProtocol.decodeLe32(packet, 0))
        assertEquals(0xEE.toByte(), packet[8])
        assertEquals(0.toByte(), packet[9])
        assertEquals(0.toByte(), packet[15])
    }

    @Test
    fun `nextSeqNumber skips zero and wraps across 1 to 15`() {
        val generated = (1..32).map { Mt7601uMcuTester.nextSeqNumber() }
        assertTrue(generated.all { it in 1..15 })
        // Sequential wrap without 0
        for (i in 1 until generated.size) {
            val prev = generated[i - 1]
            val expected = if (prev == 15) 1 else prev + 1
            assertEquals(expected, generated[i])
        }
    }

    @Test
    fun `parseResponseHeader extracts seq, evtType CMD_DONE, and len from rxfce`() {
        assertNull(Mt7601uMcuTester.parseResponseHeader(byteArrayOf(0x01, 0x02, 0x03)))

        // rxfce with len=4, seq=3, evtType=CMD_DONE (0)
        val rxfceDone = byteArrayOf(0x04, 0x00, 0x03, 0x00)
        val parsedDone = Mt7601uMcuTester.parseResponseHeader(rxfceDone)!!
        assertEquals(4, parsedDone.len)
        assertEquals(3, parsedDone.seq)
        assertEquals(Mt7601uMcuTester.CMD_DONE, parsedDone.evtType)
        assertTrue(parsedDone.isCmdDone)

        // rxfce with evtType=2 (non-CMD_DONE) and seq=7
        val rxfceOther = byteArrayOf(0x08, 0x00, 0x27, 0x00)
        val parsedOther = Mt7601uMcuTester.parseResponseHeader(rxfceOther)!!
        assertEquals(8, parsedOther.len)
        assertEquals(7, parsedOther.seq)
        assertEquals(2, parsedOther.evtType)
        assertFalse(parsedOther.isCmdDone)
    }
}
