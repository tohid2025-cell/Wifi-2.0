package com.example

import com.example.usb.Mt7601uActiveScanChannelStat
import com.example.usb.Mt7601uActiveScanResponder
import com.example.usb.Mt7601uActiveScanResult
import com.example.usb.Mt7601uActiveScanner
import com.example.usb.Mt7601uChannelFrameCount
import com.example.usb.Mt7601uPassiveScanNetwork
import com.example.usb.Mt7601uPassiveScanResult
import com.example.usb.Mt7601uPassiveScanner
import com.example.usb.Mt7601uProtocol
import com.example.usb.QuickConnectStatus
import com.example.usb.UsbSwitcherUiState
import com.example.usb.WifiNetworkListMerger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class Mt7601uQuickConnectUiHelpersTest {

    private val chipMac = byteArrayOf(0x00, 0x0C, 0x43, 0x12, 0x34, 0x56)

    @Test
    fun `passive beacon parser detects open vs secured networks`() {
        val openBeacon = buildMgmtRxSegment(
            subtype = 8, // Beacon
            da = ByteArray(6) { 0xFF.toByte() },
            ssid = "FreeCafe",
            bssid = byteArrayOf(0x02, 0x11, 0x22, 0x33, 0x44, 0x55),
            capInfo = 0x0401, // ESS + Short Slot, NO Privacy bit
            includeRsnIe = false,
            includeWpaIe = false,
        )
        val wpa2Beacon = buildMgmtRxSegment(
            subtype = 8,
            da = ByteArray(6) { 0xFF.toByte() },
            ssid = "SecureHome",
            bssid = byteArrayOf(0x02, 0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte(), 0xEE.toByte()),
            capInfo = 0x0411, // ESS + Privacy
            includeRsnIe = true,
            includeWpaIe = false,
        )
        val rsnOnlyBeacon = buildMgmtRxSegment(
            subtype = 8,
            da = ByteArray(6) { 0xFF.toByte() },
            ssid = "RsnTaggedAp",
            bssid = byteArrayOf(0x02, 0x66, 0x77, 0x88.toByte(), 0x99.toByte(), 0x00),
            capInfo = 0x0401,
            includeRsnIe = true,
            includeWpaIe = false,
        )

        val urb = openBeacon + wpa2Beacon + rsnOnlyBeacon
        val parsed = Mt7601uPassiveScanner.parseRxBuffer(
            buffer = urb,
            length = urb.size,
            tunedChannel = 6,
            lnaGain = 10,
            rssiOffset0 = 0,
        )

        assertEquals(3, parsed.beacons.size)
        assertFalse(parsed.beacons[0].isSecured)
        assertTrue(parsed.beacons[1].isSecured)
        assertTrue(parsed.beacons[2].isSecured)
    }

    @Test
    fun `active probe response parser detects open vs secured networks`() {
        val openProbe = buildMgmtRxSegment(
            subtype = 5, // Probe Response
            da = chipMac,
            ssid = "OpenGuest",
            bssid = byteArrayOf(0x04, 0x10, 0x20, 0x30, 0x40, 0x50),
            capInfo = 0x0401,
            includeRsnIe = false,
            includeWpaIe = false,
        )
        val wpaProbe = buildMgmtRxSegment(
            subtype = 5,
            da = chipMac,
            ssid = "LegacyWpa",
            bssid = byteArrayOf(0x04, 0x60, 0x70, 0x80.toByte(), 0x90.toByte(), 0xA0.toByte()),
            capInfo = 0x0401,
            includeRsnIe = false,
            includeWpaIe = true,
        )

        val urb = openProbe + wpaProbe
        val parsed = Mt7601uActiveScanner.parseProbeResponseBuffer(
            buffer = urb,
            length = urb.size,
            chipMac = chipMac,
            tunedChannel = 1,
            lnaGain = 10,
            rssiOffset0 = 0,
        )

        assertEquals(2, parsed.probeResponses.size)
        assertFalse(parsed.probeResponses[0].isSecured)
        assertTrue(parsed.probeResponses[1].isSecured)
    }

    @Test
    fun `WifiNetworkListMerger merges scans resolves hidden SSID marks saved and sorts`() {
        val passive = Mt7601uPassiveScanResult(
            channelsScanned = listOf(1, 6, 11),
            channelStats = listOf(Mt7601uChannelFrameCount(1, 3, 3, 200)),
            totalFrames = 3,
            totalBeacons = 3,
            networks = listOf(
                Mt7601uPassiveScanNetwork("<hidden>", "AA:BB:CC:00:00:01", 6, -65, 2, isSecured = true),
                Mt7601uPassiveScanNetwork("GuestOpen", "AA:BB:CC:00:00:02", 1, -72, 1, isSecured = false),
                Mt7601uPassiveScanNetwork("<hidden>", "AA:BB:CC:00:00:99", 11, -40, 1, isSecured = true),
            ),
            firstFrameHex64 = null,
            elapsedMs = 400L,
            macSysCtrlFinal = 0,
            rxFilterValue = Mt7601uPassiveScanner.RX_FILTER_PASSIVE_SCAN,
            bbpVersionByte = 0x76,
            summaryHeadline = "PASS",
        )
        val active = Mt7601uActiveScanResult(
            channelsScanned = listOf(1, 6, 11),
            channelStats = listOf(Mt7601uActiveScanChannelStat(6, 1, 1, 2, 200)),
            txEndpointAddress = 0x07,
            probesSentTotal = 3,
            totalFrames = 2,
            totalResponses = 2,
            responders = listOf(
                Mt7601uActiveScanResponder("Tawhid", "AA:BB:CC:00:00:01", 6, -54, 1, isSecured = true),
                Mt7601uActiveScanResponder("OfficeWiFi", "AA:BB:CC:00:00:03", 1, -48, 1, isSecured = true),
            ),
            firstFrameHex64 = null,
            elapsedMs = 350L,
            macSysCtrlFinal = 0,
            rxFilterValue = Mt7601uPassiveScanner.RX_FILTER_PASSIVE_SCAN,
            autoRspCfgSaved = 0x13,
            bbpVersionByte = 0x76,
            chanPowerApplied = "ch1=6,ch6=6,ch11=6",
            summaryHeadline = "PASS",
        )

        val merged = WifiNetworkListMerger.merge(
            passiveResult = passive,
            activeResult = active,
            savedSsids = setOf("Tawhid"),
        )

        assertEquals(4, merged.size)
        // Named networks sorted by RSSI desc first, hidden network last despite -40 dBm
        assertEquals("OfficeWiFi", merged[0].ssid)
        assertEquals(-48, merged[0].rssiDbm)
        assertTrue(merged[0].isSecured)
        assertFalse(merged[0].hasSavedPassword)

        assertEquals("Tawhid", merged[1].ssid)
        assertEquals(-54, merged[1].rssiDbm)
        assertTrue(merged[1].hasSavedPassword)

        assertEquals("GuestOpen", merged[2].ssid)
        assertFalse(merged[2].isSecured)
        assertFalse(merged[2].hasSavedPassword)

        assertEquals("<hidden>", merged[3].ssid)
        assertEquals("AA:BB:CC:00:00:99", merged[3].bssid)
    }

    @Test
    fun `QuickConnectStatus and UsbSwitcherUiState defaults are non-intrusive`() {
        val state = UsbSwitcherUiState()
        assertTrue(state.scannedNetworks.isEmpty())
        assertNull(state.selectedNetworkBssid)
        assertNull(state.selectedNetworkIsSecured)
        assertNull(state.passwordPromptNetwork)
        assertEquals(QuickConnectStatus.Idle, state.quickConnectStatus)
        assertTrue(state.savePassphraseEncrypted)
        assertFalse(state.isQuickScanOrConnectRunning)
    }

    private fun buildMgmtRxSegment(
        subtype: Int,
        da: ByteArray,
        ssid: String,
        bssid: ByteArray,
        capInfo: Int,
        includeRsnIe: Boolean,
        includeWpaIe: Boolean,
    ): ByteArray {
        val body = ByteArrayOutputStream().apply {
            // Fixed 12B beacon/probe-resp header: Timestamp(8) + BeaconInterval(2) + CapInfo(2)
            write(ByteArray(10))
            write(capInfo and 0xFF)
            write((capInfo ushr 8) and 0xFF)
            val ssidBytes = ssid.toByteArray(Charsets.UTF_8)
            write(0)
            write(ssidBytes.size)
            write(ssidBytes)
            write(3)
            write(1)
            write(6)
            if (includeRsnIe) {
                write(48)
                write(4)
                write(byteArrayOf(0x01, 0x00, 0x00, 0x0F))
            }
            if (includeWpaIe) {
                write(221)
                write(4)
                write(byteArrayOf(0x00, 0x50, 0xF2.toByte(), 0x01))
            }
        }.toByteArray()

        val hdrLen = 24
        val padLen = 2
        val trueLen = hdrLen + body.size
        val mpduAligned = (hdrLen + padLen + body.size + 3) and 3.inv()
        val dmaLen = Mt7601uPassiveScanner.MT_RXWI_SIZE + mpduAligned + Mt7601uPassiveScanner.MT_FCE_INFO_LEN
        val segLen = Mt7601uPassiveScanner.MT_DMA_HDRS + dmaLen
        val out = ByteArray(segLen)
        Mt7601uProtocol.writeLe32(out, 0, dmaLen and 0xFFFF)
        val rxwiOff = Mt7601uPassiveScanner.MT_DMA_HDR_LEN
        Mt7601uProtocol.writeLe32(out, rxwiOff, Mt7601uPassiveScanner.MT_RXINFO_L2PAD)
        val ctl = (trueLen and Mt7601uPassiveScanner.MT_RXWI_CTL_MPDU_LEN_MASK) shl Mt7601uPassiveScanner.MT_RXWI_CTL_MPDU_LEN_SHIFT
        Mt7601uProtocol.writeLe32(out, rxwiOff + 4, ctl)
        out[rxwiOff + 18] = ((2 shl 6) or 25).toByte()
        val mpduOff = rxwiOff + Mt7601uPassiveScanner.MT_RXWI_SIZE
        val fc = (subtype and 0x0F) shl 4
        out[mpduOff] = (fc and 0xFF).toByte()
        out[mpduOff + 1] = ((fc ushr 8) and 0xFF).toByte()
        da.copyInto(out, destinationOffset = mpduOff + 4)
        bssid.copyInto(out, destinationOffset = mpduOff + 16)
        body.copyInto(out, destinationOffset = mpduOff + hdrLen + padLen)
        Mt7601uProtocol.writeLe32(out, segLen - Mt7601uPassiveScanner.MT_FCE_INFO_LEN, 0)
        return out
    }
}
