package com.example

import android.hardware.usb.UsbConstants
import com.example.usb.DongleChipCatalog
import com.example.usb.UsbDeviceSummary
import com.example.usb.UsbEndpointSummary
import com.example.usb.UsbIdsLookupRepository
import com.example.usb.UsbInterfaceSummary
import java.io.BufferedReader
import java.io.StringReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DongleChipCatalogTest {

    @Test
    fun builtInCatalog_recognizesMt7601uSupportedModesAndFirmware() {
        val wifi = DongleChipCatalog.lookupBuiltInChip(0x148F, 0x7601)
        assertNotNull(wifi)
        assertTrue(wifi!!.isSupportedByApp)
        assertEquals("MediaTek MT7601U", wifi.chipName)
        assertEquals("mt7601u", wifi.driverFamily)
        assertEquals("mediatek/mt7601u.bin", wifi.requiredFirmware)

        val storage = DongleChipCatalog.lookupBuiltInChip(0x148F, 0x2878)
        assertNotNull(storage)
        assertTrue(storage!!.isSupportedByApp)
        assertEquals("mt7601u", storage.driverFamily)
        assertEquals("mediatek/mt7601u.bin", storage.requiredFirmware)
    }

    @Test
    fun builtInCatalog_marksOtherKnownWifiChipsAsNotYetSupported() {
        val expectedUnsupported = listOf(
            Pair(0x0E8D, 0x7610) to Triple("MT7610U", "mt76x0u", "mediatek/mt7610u.bin"),
            Pair(0x0E8D, 0x7612) to Triple("MT7612U", "mt76x2u", "mediatek/mt7662.bin"),
            Pair(0x0BDA, 0x8179) to Triple("RTL8188EU", "r8188eu", "rtlwifi/rtl8188eufw.bin"),
            Pair(0x0BDA, 0x8176) to Triple("RTL8188CUS", "rtl8192cu", "rtlwifi/rtl8192cufw.bin"),
            Pair(0x0BDA, 0x8178) to Triple("RTL8192CU", "rtl8192cu", "rtlwifi/rtl8192cufw.bin"),
            Pair(0x148F, 0x5370) to Triple("RT5370", "rt2800usb", "rt2870.bin"),
            Pair(0x148F, 0x3070) to Triple("RT3070", "rt2800usb", "rt2870.bin"),
        )

        for ((vidPid, expected) in expectedUnsupported) {
            val (vid, pid) = vidPid
            val (chipSubstr, driverSubstr, fwSubstr) = expected
            val entry = DongleChipCatalog.lookupBuiltInChip(vid, pid)
            assertNotNull("Expected catalog match for ${"%04X:%04X".format(vid, pid)}", entry)
            assertFalse("Should not be supported yet: ${entry!!.chipName}", entry.isSupportedByApp)
            assertTrue(entry.chipName.contains(chipSubstr))
            assertTrue(entry.driverFamily.contains(driverSubstr))
            assertTrue(entry.requiredFirmware.contains(fwSubstr))
        }
    }

    @Test
    fun deviceSummary_formatsClassEndpointsAndInferredUsbSpeed() {
        val dev = UsbDeviceSummary(
            deviceName = "/dev/bus/usb/001/002",
            vendorId = 0x148F,
            productId = 0x7601,
            productName = "802.11 n WLAN",
            manufacturerName = "MediaTek",
            hasPermission = false,
            interfaces = listOf(
                UsbInterfaceSummary(
                    id = 0,
                    interfaceClass = UsbConstants.USB_CLASS_VENDOR_SPEC,
                    interfaceSubclass = 0x02,
                    interfaceProtocol = 0xFF,
                    endpoints = listOf(
                        UsbEndpointSummary(0x84, UsbConstants.USB_DIR_IN, UsbConstants.USB_ENDPOINT_XFER_BULK, 512),
                        UsbEndpointSummary(0x08, UsbConstants.USB_DIR_OUT, UsbConstants.USB_ENDPOINT_XFER_BULK, 512),
                    ),
                ),
            ),
            deviceClass = UsbConstants.USB_CLASS_PER_INTERFACE,
            deviceSubclass = 0,
            deviceProtocol = 0,
            usbVersion = "2.00",
        )

        assertEquals("148F:7601", dev.vidPidHex())
        assertEquals(2, dev.totalEndpointCount)
        assertFalse(dev.isUnknownToBuiltInCatalog())
        assertTrue(dev.usbClassDescription().contains("Per-Interface"))
        assertTrue(dev.usbClassDescription().contains("Vendor Specific"))
        assertTrue(dev.usbSpeedDescription().contains("High-Speed (480 Mbps)"))
        assertTrue(dev.usbSpeedDescription().contains("USB 2.00"))
    }

    @Test
    fun parseUsbIdsStream_handlesVendorProductVendorOnlyCommentsAndClassesSection() {
        val sampleUsbIds = """
            # Syntax:
            # vendor  vendor_name
            #   device  device_name
            0bda  Realtek Semiconductor Corp.
            ${'\t'}8179  RTL8188EUS 802.11n Wireless Network Adapter
            ${'\t'}${'\t'}00  Interface Detail Ignored
            ${'\t'}b812  RTL88x2bu [AC1200 Techkey]
            2357  TP-Link
            ${'\t'}011e  AC600 wireless Realtek RTL8811AU [Archer T2U Nano]
            C 00  (Defined at Interface level)
            ${'\t'}00  Unused
        """.trimIndent()

        val exact = UsbIdsLookupRepository.parseUsbIdsStream(
            BufferedReader(StringReader(sampleUsbIds)),
            vendorId = 0x2357,
            productId = 0x011E,
        )
        assertNotNull(exact)
        assertEquals("2357:011E", exact!!.vidPid)
        assertEquals("TP-Link", exact.vendorName)
        assertEquals("AC600 wireless Realtek RTL8811AU [Archer T2U Nano]", exact.productName)
        assertFalse(exact.fromCache)

        val vendorOnly = UsbIdsLookupRepository.parseUsbIdsStream(
            BufferedReader(StringReader(sampleUsbIds)),
            vendorId = 0x2357,
            productId = 0x9999,
        )
        assertNotNull(vendorOnly)
        assertEquals("TP-Link", vendorOnly!!.vendorName)
        assertNull(vendorOnly.productName)

        val unknown = UsbIdsLookupRepository.parseUsbIdsStream(
            BufferedReader(StringReader(sampleUsbIds)),
            vendorId = 0xCAFE,
            productId = 0xBEEF,
        )
        assertNull(unknown)
    }

    @Test
    fun builtInCatalog_recognizesRtl8188ftvAndBuildsGuidanceAndCopyReport() {
        val rtl8188fu = DongleChipCatalog.lookupBuiltInChip(0x0BDA, 0xF179)
        assertNotNull(rtl8188fu)
        assertFalse(rtl8188fu!!.isSupportedByApp)
        assertEquals("Realtek RTL8188FTV / RTL8188FU", rtl8188fu.chipName)
        assertEquals("rtl8188fufw.bin", rtl8188fu.requiredFirmware)

        val guidance = DongleChipCatalog.buildUnsupportedGuidance(
            vidPid = "0BDA:F179",
            builtInChip = rtl8188fu,
            onlineState = null,
            productName = "802.11n NIC",
            manufacturerName = "Realtek",
        )
        assertTrue(guidance.chipAndDriverFamily.contains("RTL8188FTV"))
        assertTrue(guidance.firmwareFileAndSource.contains("rtl8188fufw.bin"))
        assertTrue(guidance.firmwareFileAndSource.contains("linux-firmware"))
        assertTrue(guidance.referenceLinuxDriver.contains("rtl8xxxu"))
        assertTrue(guidance.missingInThisApp.contains("rtl8188fufw.bin"))

        val report = DongleChipCatalog.formatGuidanceCopyReport(
            vidPid = "0BDA:F179",
            manufacturerName = "Realtek",
            productName = "802.11n NIC",
            deviceClass = "0x00 (Per-Interface)",
            endpointsSummary = "3 endpoint(s) across 1 interface(s)",
            usbSpeed = "High-Speed (480 Mbps)",
            builtInChip = rtl8188fu,
            onlineState = null,
        )
        assertTrue(report.contains("0BDA:F179"))
        assertTrue(report.contains("Not yet supported"))
        assertTrue(report.contains("rtl8188fufw.bin"))
        assertTrue(report.contains("rtl8xxxu"))

        val unknownGuidance = DongleChipCatalog.buildUnsupportedGuidance(
            vidPid = "DEAD:BEEF",
            builtInChip = null,
            onlineState = null,
            productName = "Mystery Stick",
            manufacturerName = "Mystery Corp",
        )
        assertTrue(unknownGuidance.firmwareFileAndSource.contains("linux-firmware"))
        assertTrue(unknownGuidance.referenceLinuxDriver.contains("rtl8xxxu"))
        assertTrue(unknownGuidance.missingInThisApp.contains("DEAD:BEEF"))
    }
}
