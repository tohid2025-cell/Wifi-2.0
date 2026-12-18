package com.example

import android.content.Context
import android.hardware.usb.UsbConstants
import androidx.test.core.app.ApplicationProvider
import com.example.usb.DongleHistoryRepository
import com.example.usb.UsbDeviceSummary
import com.example.usb.UsbEndpointSummary
import com.example.usb.UsbInterfaceSummary
import com.example.usb.sanitizeUsbDescriptorText
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DongleHistoryRepositoryTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        DongleHistoryRepository.clearAll(context)
    }

    @After
    fun tearDown() {
        DongleHistoryRepository.clearAll(context)
    }

    @Test
    fun recordDevices_persistsHistoryPreservesFirstSeenUpdatesLastSeenAndDeletes() {
        val rtl = sampleDevice(
            vid = 0x0BDA,
            pid = 0xF179,
            manufacturer = "Realtek",
            product = "802.11n NIC",
        )
        val mt = sampleDevice(
            vid = 0x148F,
            pid = 0x7601,
            manufacturer = "MediaTek",
            product = "802.11 n WLAN",
        )

        val initial = DongleHistoryRepository.recordConnectedDevices(context, listOf(rtl), nowMs = 1_000L)
        assertEquals(1, initial.size)
        assertEquals("0BDA:F179", initial[0].vidPid)
        assertEquals(1_000L, initial[0].firstSeenMs)
        assertEquals(1_000L, initial[0].lastSeenMs)

        // Unplugged (empty connected scan) must NOT wipe saved history
        val afterUnplugLoad = DongleHistoryRepository.loadAll(context)
        assertEquals(1, afterUnplugLoad.size)
        assertEquals("0BDA:F179", afterUnplugLoad[0].vidPid)

        // Re-plugging RTL at t=5000 plus MT7601U updates lastSeenMs while preserving firstSeenMs
        val updated = DongleHistoryRepository.recordConnectedDevices(context, listOf(rtl, mt), nowMs = 5_000L)
        assertEquals(2, updated.size)
        val rtlEntry = updated.first { it.vidPid == "0BDA:F179" }
        assertEquals(1_000L, rtlEntry.firstSeenMs)
        assertEquals(5_000L, rtlEntry.lastSeenMs)
        assertTrue(rtlEntry.endpointsSummary.contains("BULK"))
        assertTrue(rtlEntry.usbSpeedDescription.contains("480 Mbps"))

        // Delete single item
        val afterSingleDelete = DongleHistoryRepository.deleteEntry(context, "0BDA:F179")
        assertEquals(1, afterSingleDelete.size)
        assertEquals("148F:7601", afterSingleDelete[0].vidPid)

        // Delete all
        val afterClear = DongleHistoryRepository.clearAll(context)
        assertTrue(afterClear.isEmpty())
        assertTrue(DongleHistoryRepository.loadAll(context).isEmpty())
    }

    private fun sampleDevice(
        vid: Int,
        pid: Int,
        manufacturer: String,
        product: String,
    ): UsbDeviceSummary = UsbDeviceSummary(
        deviceName = "/dev/bus/usb/001/002",
        vendorId = vid,
        productId = pid,
        productName = product,
        manufacturerName = manufacturer,
        hasPermission = false,
        interfaces = listOf(
            UsbInterfaceSummary(
                id = 0,
                interfaceClass = UsbConstants.USB_CLASS_VENDOR_SPEC,
                interfaceSubclass = 0xFF,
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

    @Test
    fun sanitizeUsbDescriptorText_removesCorruptedGlyphsAndPreservesValidStrings() {
        assertEquals(null, sanitizeUsbDescriptorText("Љ"))
        assertEquals(null, sanitizeUsbDescriptorText("802.11 n WLANЉ"))
        assertEquals(null, sanitizeUsbDescriptorText("A\uFFFD\u0007B"))
        assertEquals("MediaTek MT7601U", sanitizeUsbDescriptorText("  MediaTek\u0007   MT7601U  "))

        val storageWithGlyph = sampleDevice(
            vid = 0x148F,
            pid = 0x2878,
            manufacturer = "MediaTekЉ",
            product = "Mass Storage\uFFFD",
        )
        val recorded = DongleHistoryRepository.recordConnectedDevices(context, listOf(storageWithGlyph), nowMs = 2_000L)
        assertEquals(1, recorded.size)
        assertEquals(null, recorded[0].manufacturerName)
        assertEquals(null, recorded[0].productName)
    }
}
