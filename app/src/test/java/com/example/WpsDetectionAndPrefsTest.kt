package com.example

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.usb.Mt7601uActiveScanResponder
import com.example.usb.Mt7601uActiveScanResult
import com.example.usb.Mt7601uActiveScanner
import com.example.usb.Mt7601uPassiveScanNetwork
import com.example.usb.Mt7601uPassiveScanResult
import com.example.usb.Mt7601uPassiveScanner
import com.example.usb.Mt7601uProtocol
import com.example.usb.ScanResultCache
import com.example.usb.ScannedWifiNetwork
import com.example.usb.UsbSwitcherViewModel
import com.example.usb.WifiNetworkListMerger
import com.example.usb.WpsPreferences
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class WpsDetectionAndPrefsTest {

    private val chipMac = byteArrayOf(0x00, 0x0C, 0x43, 0x12, 0x34, 0x56)
    private val bssidA = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0x11, 0x22, 0x33)
    private val bssidB = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0x44, 0x55, 0x66)
    private val bssidC = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0x77, 0x88.toByte(), 0x99.toByte())

    private val wpsVendorIe = byteArrayOf(0x00, 0x50, 0xF2.toByte(), 0x04, 0x10, 0x4A, 0x00, 0x01, 0x10)
    private val wpa1VendorIe = byteArrayOf(0x00, 0x50, 0xF2.toByte(), 0x01, 0x01, 0x00)
    private val otherWfaVendorIe = byteArrayOf(0x00, 0x50, 0xF2.toByte(), 0x02, 0x01, 0x01)

    @Test
    fun `passive scanner detects WPS OUI 00-50-F2-04 and keeps WPA1 check unchanged`() {
        val withWps = buildRxMgmtSegment(
            frameSubtype = 8,
            da = byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte()),
            bssid = bssidA,
            ssid = "WpsOnlyAp",
            dsChannel = 6,
            vendorIes = listOf(wpsVendorIe),
        )
        val withWpa1Only = buildRxMgmtSegment(
            frameSubtype = 8,
            da = byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte()),
            bssid = bssidB,
            ssid = "Wpa1OnlyAp",
            dsChannel = 6,
            vendorIes = listOf(wpa1VendorIe),
        )
        val noVendorIe = buildRxMgmtSegment(
            frameSubtype = 8,
            da = byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte()),
            bssid = bssidC,
            ssid = "OpenNoVendorAp",
            dsChannel = 6,
            vendorIes = listOf(otherWfaVendorIe),
        )

        val urb = withWps + withWpa1Only + noVendorIe
        val parsed = Mt7601uPassiveScanner.parseRxBuffer(
            buffer = urb,
            length = urb.size,
            tunedChannel = 6,
            lnaGain = 10,
            rssiOffset0 = 0,
        )

        assertEquals(3, parsed.beacons.size)
        val bySsid = parsed.beacons.associateBy { it.ssid }

        val wpsAp = bySsid.getValue("WpsOnlyAp")
        assertTrue(wpsAp.wpsEnabled)
        assertFalse(wpsAp.isSecured)

        val wpa1Ap = bySsid.getValue("Wpa1OnlyAp")
        assertFalse(wpa1Ap.wpsEnabled)
        assertTrue(wpa1Ap.isSecured)

        val openAp = bySsid.getValue("OpenNoVendorAp")
        assertFalse(openAp.wpsEnabled)
        assertFalse(openAp.isSecured)
    }

    @Test
    fun `passive scanner detects both WPA1 and WPS when both vendor IEs appear`() {
        val both = buildRxMgmtSegment(
            frameSubtype = 8,
            da = byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte()),
            bssid = bssidA,
            ssid = "Wpa1PlusWps",
            dsChannel = 1,
            vendorIes = listOf(wpa1VendorIe, wpsVendorIe),
        )
        val parsed = Mt7601uPassiveScanner.parseRxBuffer(
            buffer = both,
            length = both.size,
            tunedChannel = 1,
            lnaGain = 10,
            rssiOffset0 = 0,
        )

        assertEquals(1, parsed.beacons.size)
        assertTrue(parsed.beacons[0].isSecured)
        assertTrue(parsed.beacons[0].wpsEnabled)

        val deduped = Mt7601uPassiveScanner.deduplicateNetworks(
            listOf(
                Mt7601uPassiveScanNetwork("Wpa1PlusWps", "AA:BB:CC:11:22:33", 1, -60, 1, isSecured = true, wpsEnabled = false),
                Mt7601uPassiveScanNetwork("Wpa1PlusWps", "AA:BB:CC:11:22:33", 1, -72, 1, isSecured = false, wpsEnabled = true),
            ),
        )
        assertEquals(1, deduped.size)
        assertTrue(deduped[0].isSecured)
        assertTrue(deduped[0].wpsEnabled)
    }

    @Test
    fun `active scanner detects WPS OUI 00-50-F2-04 and keeps WPA1 check unchanged`() {
        val withWps = buildRxMgmtSegment(
            frameSubtype = 5,
            da = chipMac,
            bssid = bssidA,
            ssid = "ActiveWps",
            dsChannel = 11,
            vendorIes = listOf(wpsVendorIe),
        )
        val withWpa1Only = buildRxMgmtSegment(
            frameSubtype = 5,
            da = chipMac,
            bssid = bssidB,
            ssid = "ActiveWpa1Only",
            dsChannel = 11,
            vendorIes = listOf(wpa1VendorIe),
        )
        val noVendorIe = buildRxMgmtSegment(
            frameSubtype = 5,
            da = chipMac,
            bssid = bssidC,
            ssid = "ActiveNoVendor",
            dsChannel = 11,
            vendorIes = emptyList(),
        )

        val urb = withWps + withWpa1Only + noVendorIe
        val parsed = Mt7601uActiveScanner.parseProbeResponseBuffer(
            buffer = urb,
            length = urb.size,
            chipMac = chipMac,
            tunedChannel = 11,
            lnaGain = 10,
            rssiOffset0 = 0,
        )

        assertEquals(3, parsed.probeResponses.size)
        val bySsid = parsed.probeResponses.associateBy { it.ssid }

        assertTrue(bySsid.getValue("ActiveWps").wpsEnabled)
        assertFalse(bySsid.getValue("ActiveWps").isSecured)

        assertFalse(bySsid.getValue("ActiveWpa1Only").wpsEnabled)
        assertTrue(bySsid.getValue("ActiveWpa1Only").isSecured)

        assertFalse(bySsid.getValue("ActiveNoVendor").wpsEnabled)
        assertFalse(bySsid.getValue("ActiveNoVendor").isSecured)

        val deduped = Mt7601uActiveScanner.deduplicateResponders(
            listOf(
                Mt7601uActiveScanResponder("ActiveWps", "AA:BB:CC:11:22:33", 11, -55, 1, isSecured = true, wpsEnabled = false),
                Mt7601uActiveScanResponder("ActiveWps", "AA:BB:CC:11:22:33", 11, -68, 1, isSecured = false, wpsEnabled = true),
            ),
        )
        assertEquals(1, deduped.size)
        assertTrue(deduped[0].isSecured)
        assertTrue(deduped[0].wpsEnabled)
    }

    @Test
    fun `WifiNetworkListMerger and ScanResultCache preserve wpsEnabled`() {
        val passive = Mt7601uPassiveScanResult(
            channelsScanned = listOf(1),
            channelStats = emptyList(),
            totalFrames = 2,
            totalBeacons = 2,
            networks = listOf(
                Mt7601uPassiveScanNetwork("HomeMesh", "AA:BB:CC:11:22:33", 1, -50, 1, isSecured = true, wpsEnabled = false),
                Mt7601uPassiveScanNetwork("GuestOpen", "AA:BB:CC:44:55:66", 6, -65, 1, isSecured = false, wpsEnabled = false),
            ),
            firstFrameHex64 = null,
            elapsedMs = 100L,
            macSysCtrlFinal = 0,
            rxFilterValue = 0,
            bbpVersionByte = 0x76,
            summaryHeadline = "ok",
        )
        val active = Mt7601uActiveScanResult(
            channelsScanned = listOf(1),
            channelStats = emptyList(),
            txEndpointAddress = 0x07,
            probesSentTotal = 1,
            totalFrames = 1,
            totalResponses = 1,
            responders = listOf(
                Mt7601uActiveScanResponder("HomeMesh", "AA:BB:CC:11:22:33", 1, -58, 1, isSecured = true, wpsEnabled = true),
            ),
            firstFrameHex64 = null,
            elapsedMs = 100L,
            macSysCtrlFinal = 0,
            rxFilterValue = 0,
            autoRspCfgSaved = 0x13,
            bbpVersionByte = 0x76,
            chanPowerApplied = "ch1=6",
            summaryHeadline = "ok",
        )

        val merged = WifiNetworkListMerger.merge(passive, active)
        val mergedBySsid = merged.associateBy { it.ssid }
        assertTrue(mergedBySsid.getValue("HomeMesh").wpsEnabled)
        assertFalse(mergedBySsid.getValue("GuestOpen").wpsEnabled)

        val context = ApplicationProvider.getApplicationContext<Context>()
        ScanResultCache.save(context, merged)
        val reloaded = ScanResultCache.load(context).networks.associateBy { it.ssid }
        assertTrue(reloaded.getValue("HomeMesh").wpsEnabled)
        assertFalse(reloaded.getValue("GuestOpen").wpsEnabled)

        // Legacy cache entry without wpsEnabled field must default to false
        val legacyJson = """[{"ssid":"OldAp","bssid":"00:11:22:33:44:55","channel":11,"rssiDbm":-70,"isSecured":true}]"""
        val legacyList = ScanResultCache.deserialize(legacyJson)
        assertEquals(1, legacyList.size)
        assertFalse(legacyList[0].wpsEnabled)
        assertEquals(
            ScannedWifiNetwork("OldAp", "00:11:22:33:44:55", 11, -70, isSecured = true, hasSavedPassword = false, wpsEnabled = false),
            legacyList[0],
        )
    }

    @Test
    fun `WpsPreferences and ViewModel persist wps toggle in SharedPreferences`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        app.getSharedPreferences(WpsPreferences.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()

        assertFalse(WpsPreferences.isWpsEnabled(app))
        val vmInitial = UsbSwitcherViewModel(app)
        assertFalse(vmInitial.uiState.value.wpsEnabled)

        vmInitial.setWpsEnabled(true)
        assertTrue(vmInitial.uiState.value.wpsEnabled)
        assertTrue(WpsPreferences.isWpsEnabled(app))

        val vmReloaded = UsbSwitcherViewModel(app)
        assertTrue(vmReloaded.uiState.value.wpsEnabled)

        vmReloaded.setWpsEnabled(false)
        assertFalse(vmReloaded.uiState.value.wpsEnabled)
        assertFalse(WpsPreferences.isWpsEnabled(app))
    }

    private fun buildRxMgmtSegment(
        frameSubtype: Int,
        da: ByteArray,
        bssid: ByteArray,
        ssid: String,
        dsChannel: Int,
        vendorIes: List<ByteArray>,
    ): ByteArray {
        val body = ByteArrayOutputStream().apply {
            // Fixed 12B beacon/probe response header (capability = 0 so security comes strictly from IEs)
            write(ByteArray(12))
            val ssidBytes = ssid.toByteArray(Charsets.UTF_8)
            write(0)
            write(ssidBytes.size)
            write(ssidBytes)
            write(3)
            write(1)
            write(dsChannel)
            for (ie in vendorIes) {
                write(221)
                write(ie.size)
                write(ie)
            }
        }.toByteArray()

        val hdrLen = 24
        val padLen = 2
        val trueLen = hdrLen + body.size
        val unpaddedMpduTotal = hdrLen + padLen + body.size
        val mpduAligned = (unpaddedMpduTotal + 3) and 3.inv()
        val dmaLen = Mt7601uPassiveScanner.MT_RXWI_SIZE + mpduAligned + Mt7601uPassiveScanner.MT_FCE_INFO_LEN
        val segLen = Mt7601uPassiveScanner.MT_DMA_HDRS + dmaLen

        val out = ByteArray(segLen)
        Mt7601uProtocol.writeLe32(out, 0, dmaLen and 0xFFFF)

        val rxwiOff = Mt7601uPassiveScanner.MT_DMA_HDR_LEN
        Mt7601uProtocol.writeLe32(out, rxwiOff + 0, Mt7601uPassiveScanner.MT_RXINFO_L2PAD)
        val ctl = (trueLen and Mt7601uPassiveScanner.MT_RXWI_CTL_MPDU_LEN_MASK) shl Mt7601uPassiveScanner.MT_RXWI_CTL_MPDU_LEN_SHIFT
        Mt7601uProtocol.writeLe32(out, rxwiOff + 4, ctl)
        out[rxwiOff + 18] = ((2 shl 6) or 20).toByte()

        val mpduOff = rxwiOff + Mt7601uPassiveScanner.MT_RXWI_SIZE
        val fc = (frameSubtype and 0x0F) shl 4
        out[mpduOff] = (fc and 0xFF).toByte()
        out[mpduOff + 1] = ((fc ushr 8) and 0xFF).toByte()
        da.copyInto(out, destinationOffset = mpduOff + 4)
        bssid.copyInto(out, destinationOffset = mpduOff + 16)
        body.copyInto(out, destinationOffset = mpduOff + hdrLen + padLen)

        Mt7601uProtocol.writeLe32(out, segLen - Mt7601uPassiveScanner.MT_FCE_INFO_LEN, 0)
        return out
    }
}
