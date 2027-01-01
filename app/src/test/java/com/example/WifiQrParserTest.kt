package com.example

import com.example.usb.WifiQrAuthType
import com.example.usb.WifiQrParseResult
import com.example.usb.WifiQrParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WifiQrParserTest {

    @Test
    fun parsesNormalWpaQrAndRedactsPasswordInToString() {
        val result = WifiQrParser.parse("WIFI:T:WPA;S:HomeRouter;P:SuperSecret123;;")
        assertTrue(result is WifiQrParseResult.Valid)
        val network = (result as WifiQrParseResult.Valid).network
        assertEquals("HomeRouter", network.ssid)
        assertEquals("SuperSecret123", network.password)
        assertEquals(WifiQrAuthType.WPA, network.authType)
        assertFalse(network.hidden)
        assertTrue(network.isSecured)
        assertFalse(network.toString().contains("SuperSecret123"))
        assertTrue(network.toString().contains("REDACTED"))
    }

    @Test
    fun parsesEscapedSpecialCharactersAndQuotes() {
        val payload = """WIFI:T:WPA2;S:"Cafe\;Net\:2G";P:pa\\ss\;word\,\"\:1;H:false;;"""
        val result = WifiQrParser.parse(payload)
        assertTrue(result is WifiQrParseResult.Valid)
        val network = (result as WifiQrParseResult.Valid).network
        assertEquals("Cafe;Net:2G", network.ssid)
        assertEquals("""pa\ss;word,":1""", network.password)
        assertEquals(WifiQrAuthType.WPA, network.authType)
        assertFalse(network.hidden)
    }

    @Test
    fun parsesHiddenNetwork() {
        val result = WifiQrParser.parse("WIFI:T:WPA;S:HiddenLab;P:secretpass;H:true;;")
        assertTrue(result is WifiQrParseResult.Valid)
        val network = (result as WifiQrParseResult.Valid).network
        assertEquals("HiddenLab", network.ssid)
        assertEquals("secretpass", network.password)
        assertTrue(network.hidden)
    }

    @Test
    fun parsesOpenAndNoPassNetworks() {
        val r1 = WifiQrParser.parse("WIFI:T:nopass;S:OpenGuest;;")
        assertTrue(r1 is WifiQrParseResult.Valid)
        val n1 = (r1 as WifiQrParseResult.Valid).network
        assertEquals("OpenGuest", n1.ssid)
        assertEquals("", n1.password)
        assertEquals(WifiQrAuthType.OPEN, n1.authType)
        assertFalse(n1.isSecured)

        val r2 = WifiQrParser.parse("WIFI:S:NoTypeOpen;P:;;")
        assertTrue(r2 is WifiQrParseResult.Valid)
        val n2 = (r2 as WifiQrParseResult.Valid).network
        assertEquals("NoTypeOpen", n2.ssid)
        assertEquals("", n2.password)
        assertEquals(WifiQrAuthType.OPEN, n2.authType)
    }

    @Test
    fun rejectsMalformedEmptyAndNonWifiPayloads() {
        assertTrue(WifiQrParser.parse(null) is WifiQrParseResult.Invalid)
        assertTrue(WifiQrParser.parse("   ") is WifiQrParseResult.Invalid)
        assertTrue(WifiQrParser.parse("https://example.com") is WifiQrParseResult.Invalid)
        assertTrue(WifiQrParser.parse("WIFI:T:WPA;P:missingSsid;;") is WifiQrParseResult.Invalid)
        assertTrue(WifiQrParser.parse("WIFI:T:WPA;S:NoPassGiven;;") is WifiQrParseResult.Invalid)
        assertTrue(WifiQrParser.parse("WIFI:T:UNKNOWN;S:Weird;P:12345678;;") is WifiQrParseResult.Invalid)
    }
}
