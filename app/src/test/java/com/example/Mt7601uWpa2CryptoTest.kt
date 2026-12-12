package com.example

import com.example.usb.Mt7601uWpa2Crypto
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Mt7601uWpa2CryptoTest {

    @Test
    fun `ieee 802_11i pbkdf2 official test vector 1`() {
        val pmk = Mt7601uWpa2Crypto.pmk("password", "IEEE".toByteArray(Charsets.US_ASCII))
        assertEquals(32, pmk.size)
        assertEquals(
            "f42c6fc52df0ebef9ebb4b90b38a5f902e83fe1b135a70e23aed762e9710a12e",
            Mt7601uWpa2Crypto.toHex(pmk),
        )
    }

    @Test
    fun `ieee 802_11i pbkdf2 official test vector 2`() {
        val pmk = Mt7601uWpa2Crypto.pmk("ThisIsAPassword", "ThisIsASSID".toByteArray(Charsets.US_ASCII))
        assertEquals(32, pmk.size)
        assertEquals(
            "0dc0d6eb90555ed6419756b9a15ec3e3209b63df707dd508d14581f8982721af",
            Mt7601uWpa2Crypto.toHex(pmk),
        )
    }

    @Test
    fun `ieee 802_11i pbkdf2 official test vector 3`() {
        val pmk = Mt7601uWpa2Crypto.pmk("a".repeat(32), "Z".repeat(32).toByteArray(Charsets.US_ASCII))
        assertEquals(32, pmk.size)
        assertEquals(
            "becb93866bb8c3832cb777c2f559807c8c59afcb6eae734885001300a981cc62",
            Mt7601uWpa2Crypto.toHex(pmk),
        )
    }

    @Test
    fun `trailing space in ssid bytes changes pmk and is never trimmed`() {
        val noSpace = Mt7601uWpa2Crypto.pmk("secret-passphrase", "Tawhid".toByteArray(Charsets.UTF_8))
        val withSpace = Mt7601uWpa2Crypto.pmk("secret-passphrase", "Tawhid ".toByteArray(Charsets.UTF_8))
        assertFalse(noSpace.contentEquals(withSpace))
    }

    @Test
    fun `ieee 802_11i annex h prf vector prf512 and prf384`() {
        val key = ByteArray(20) { 0x0B.toByte() }
        val data = "Hi There".toByteArray(Charsets.US_ASCII)
        val expected512 =
            "bcd4c650b30b9684951829e0d75f9d54b862175ed9f00606e17d8da35402ffee" +
                "75df78c3d31e0f889f012120c0862beb67753e7439ae242edb8373698356cf5a"

        val prf512 = Mt7601uWpa2Crypto.prf(key, "prefix", data, 64)
        assertEquals(expected512, Mt7601uWpa2Crypto.toHex(prf512))

        val prf384 = Mt7601uWpa2Crypto.prf(key, "prefix", data, 48)
        assertEquals(expected512.substring(0, 96), Mt7601uWpa2Crypto.toHex(prf384))
    }

    @Test
    fun `ptk uses unsigned min max sorting and splits 48 bytes into kck kek tk`() {
        val pmk = Mt7601uWpa2Crypto.pmk("testpass123", "Tawhid ".toByteArray(Charsets.UTF_8))
        // 0x70 vs 0x80: unsigned 0x70 < 0x80 (signed would wrongly treat 0x80 as -128 < 0x70).
        val aa = Mt7601uWpa2Crypto.hexToBytes("704f57556e88")
        val spa = Mt7601uWpa2Crypto.hexToBytes("801122334455")
        val anonce = ByteArray(32) { i -> (0xA0 + i).toByte() }
        val snonce = ByteArray(32) { i -> (0x10 + i).toByte() }

        val ptk1 = Mt7601uWpa2Crypto.ptk(pmk, aa, spa, anonce, snonce)
        val ptk2 = Mt7601uWpa2Crypto.ptk(pmk, spa, aa, snonce, anonce)

        assertEquals(16, ptk1.kck.size)
        assertEquals(16, ptk1.kek.size)
        assertEquals(16, ptk1.tk.size)
        assertEquals(48, ptk1.raw48.size)
        assertEquals(ptk1, ptk2)
        assertArrayEquals(ptk1.raw48, ptk1.kck + ptk1.kek + ptk1.tk)

        val expectedRaw = Mt7601uWpa2Crypto.prf(
            key = pmk,
            label = "Pairwise key expansion",
            data = aa + spa + snonce + anonce,
            outputBytes = 48,
        )
        assertArrayEquals(expectedRaw, ptk1.raw48)
    }

    @Test
    fun `eapolMic truncates hmac sha1 to 16 bytes matching rfc 2202 case 2 prefix`() {
        val kck = "Jefe".toByteArray(Charsets.US_ASCII).copyOf(16)
        val msg = "what do ya want for nothing?".toByteArray(Charsets.US_ASCII)
        val mic = Mt7601uWpa2Crypto.eapolMic(kck, msg)
        assertEquals(16, mic.size)
        assertEquals("effcdf6ae5eb2fa2d27416d5f184df9c", Mt7601uWpa2Crypto.toHex(mic))
    }

    @Test
    fun `in app self test passes all checks`() {
        val res = Mt7601uWpa2Crypto.runSelfTest()
        assertTrue("Expected all self-test checks to pass: ${res.summaryHeadline}", res.allPassed)
        assertEquals(8, res.checks.size)
        assertTrue(res.checks.all { it.passed })
    }
}
