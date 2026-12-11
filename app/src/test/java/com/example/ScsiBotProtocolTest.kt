package com.example

import com.example.usb.ScsiBotProtocol
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScsiBotProtocolTest {

    @Test
    fun `standard scsi eject cbw matches BOT 31-byte spec`() {
        val cbw = ScsiBotProtocol.buildScsiStartStopCbw(
            tag = 0x00000001,
            immed = false,
            loEj = true,
            start = false,
        )

        assertEquals(31, cbw.size)
        // Signature "USBC" LE: 55 53 42 43
        assertArrayEquals(
            byteArrayOf(0x55, 0x53, 0x42, 0x43),
            cbw.copyOfRange(0, 4),
        )
        // Tag LE: 01 00 00 00
        assertArrayEquals(
            byteArrayOf(0x01, 0x00, 0x00, 0x00),
            cbw.copyOfRange(4, 8),
        )
        // bCBWCBLength = 6
        assertEquals(0x06, cbw[14].toInt() and 0xFF)
        // SCSI START STOP UNIT (0x1B), LoEj=1 (0x02)
        assertArrayEquals(
            byteArrayOf(0x1B, 0x00, 0x00, 0x00, 0x02, 0x00),
            cbw.copyOfRange(15, 21),
        )
    }

    @Test
    fun `parseCsw decodes valid USBS status`() {
        val raw = byteArrayOf(
            0x55, 0x53, 0x42, 0x53, // USBS
            0x01, 0x00, 0x00, 0x00, // tag 1
            0x00, 0x00, 0x00, 0x00, // residue 0
            0x00, // status = Command Passed
        )
        val csw = ScsiBotProtocol.parseCsw(raw, raw.size)
        assertNotNull(csw)
        assertTrue(csw!!.isSignatureValid)
        assertTrue(csw.isSuccess)
        assertEquals(1, csw.tag)
        assertEquals(0, csw.dataResidue)
        assertEquals(0, csw.status)
    }

    @Test
    fun `parseHexString strips separators and validates`() {
        val parsed = ScsiBotProtocol.parseHexString("55 53 42 43:01-00")
        assertTrue(parsed.isSuccess)
        assertArrayEquals(
            byteArrayOf(0x55, 0x53, 0x42, 0x43, 0x01, 0x00),
            parsed.getOrThrow(),
        )
        assertTrue(ScsiBotProtocol.parseHexString("55 5").isFailure)
    }
}
