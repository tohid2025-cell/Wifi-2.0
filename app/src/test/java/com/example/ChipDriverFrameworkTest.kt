package com.example

import android.hardware.usb.UsbConstants
import com.example.usb.ChipDriverRegistry
import com.example.usb.ChipDriverSupportLevel
import com.example.usb.ChipStage1Result
import com.example.usb.DongleChipCatalog
import com.example.usb.Mt7601uChipDriver
import com.example.usb.Rtl8188ftvStubDriver
import com.example.usb.UsbDeviceSummary
import com.example.usb.UsbEndpointSummary
import com.example.usb.UsbInterfaceSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChipDriverFrameworkTest {

    @Test
    fun `mt7601u driver matches 148F_7601 and 148F_2878 with full capabilities`() {
        assertTrue(Mt7601uChipDriver.matches(0x148F, 0x7601))
        assertTrue(Mt7601uChipDriver.matches(0x148F, 0x2878))
        assertFalse(Mt7601uChipDriver.matches(0x0BDA, 0xF179))

        val summary = UsbDeviceSummary(
            deviceName = "/dev/bus/usb/001/002",
            vendorId = 0x148F,
            productId = 0x7601,
            productName = "802.11 n WLAN",
            manufacturerName = "MediaTek",
            hasPermission = true,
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
        )

        val assessment = ChipDriverRegistry.assessDevice(
            usbManager = null,
            device = null,
            summary = summary,
        )
        assertEquals(ChipDriverSupportLevel.FULL, assessment.supportLevel)
        assertEquals(Mt7601uChipDriver, assessment.matchedDriver)
        assertTrue(assessment.unsupportedSteps.isEmpty())
        assertTrue(assessment.stage1Result is ChipStage1Result.Success)
    }

    @Test
    fun `rtl8188ftv stub inspects 0BDA_F179 endpoints and stage1 registers read-only`() {
        assertTrue(Rtl8188ftvStubDriver.matches(0x0BDA, 0xF179))
        assertFalse(Rtl8188ftvStubDriver.descriptor.capabilities.supportsScan)
        assertFalse(Rtl8188ftvStubDriver.descriptor.capabilities.supportsConnect)
        assertFalse(Rtl8188ftvStubDriver.descriptor.capabilities.supportsDataTxRx)
        assertTrue(Rtl8188ftvStubDriver.descriptor.capabilities.supportsStage1Probe)

        val summary = UsbDeviceSummary(
            deviceName = "/dev/bus/usb/001/005",
            vendorId = 0x0BDA,
            productId = 0xF179,
            productName = "802.11n NIC",
            manufacturerName = "Realtek",
            hasPermission = true,
            interfaces = listOf(
                UsbInterfaceSummary(
                    id = 0,
                    interfaceClass = UsbConstants.USB_CLASS_VENDOR_SPEC,
                    interfaceSubclass = 0xFF,
                    interfaceProtocol = 0xFF,
                    endpoints = listOf(
                        UsbEndpointSummary(0x81, UsbConstants.USB_DIR_IN, UsbConstants.USB_ENDPOINT_XFER_BULK, 512),
                        UsbEndpointSummary(0x02, UsbConstants.USB_DIR_OUT, UsbConstants.USB_ENDPOINT_XFER_BULK, 512),
                        UsbEndpointSummary(0x03, UsbConstants.USB_DIR_OUT, UsbConstants.USB_ENDPOINT_XFER_BULK, 512),
                    ),
                ),
            ),
        )

        val epCheck = Rtl8188ftvStubDriver.inspectEndpoints(summary)
        assertEquals(1, epCheck.bulkInCount)
        assertEquals(2, epCheck.bulkOutCount)
        assertTrue(epCheck.matchesExpectedLayout)

        val probeSuccess = Rtl8188ftvStubDriver.probeStage1WithTransport(summary) { regAddr, _ ->
            when (regAddr) {
                0x0030 -> Result.success(byteArrayOf(0xDD.toByte(), 0xCC.toByte(), 0xBB.toByte(), 0xAA.toByte()))
                0x00F0 -> Result.success(byteArrayOf(0x12, 0x34, 0x56, 0x78))
                0x0100 -> Result.success(byteArrayOf(0xFF.toByte(), 0x00, 0x00, 0x00))
                0x0610 -> Result.success(
                    byteArrayOf(0x00, 0xE0.toByte(), 0x4C, 0x11, 0x22, 0x33),
                )
                else -> Result.failure(IllegalArgumentException("Unknown reg"))
            }
        }
        assertTrue(probeSuccess is ChipStage1Result.Success)
        val info = (probeSuccess as ChipStage1Result.Success).info
        assertTrue(info.endpointsMatched)
        assertEquals("00:E0:4C:11:22:33", info.macAddress)
        assertTrue(info.registerSummary.contains("0x78563412"))
        assertTrue(info.registerSummary.contains("REG_EFUSE_CTRL(0x0030)=0xAABBCCDD"))
        assertTrue(info.stage1LimitationNote.contains("Stage-1"))

        val probeFail = Rtl8188ftvStubDriver.probeStage1WithTransport(summary) { regAddr, _ ->
            Result.failure(IllegalStateException("controlTransfer timeout reg=$regAddr"))
        }
        assertTrue(probeFail is ChipStage1Result.Failure)
        val failReport = (probeFail as ChipStage1Result.Failure).failureReport
        assertTrue(failReport.rankedCauses.isNotEmpty())
        assertFalse(failReport.rankedCauses.any { it.id == "apk_install_permission" })
        assertFalse(failReport.registerCounterSummary.contains("rate_ctl="))
    }

    @Test
    fun `unsupported chip assessment produces step-by-step bring-up guidance`() {
        val rtl8188eu = UsbDeviceSummary(
            deviceName = "/dev/bus/usb/001/009",
            vendorId = 0x0BDA,
            productId = 0x8179,
            productName = "TL-WN725N",
            manufacturerName = "TP-Link",
            hasPermission = true,
            interfaces = emptyList(),
        )
        assertNotNull(DongleChipCatalog.lookupBuiltInChip(0x0BDA, 0x8179))
        val assessment = ChipDriverRegistry.assessDevice(null, null, rtl8188eu)
        assertEquals(ChipDriverSupportLevel.UNSUPPORTED, assessment.supportLevel)
        assertNull(assessment.matchedDriver)
        assertTrue(assessment.unsupportedSteps.size >= 4)
        assertTrue(assessment.unsupportedSteps.any { it.contains("rtl8188eufw.bin") })
    }
}
