package com.example

import com.example.usb.ErrorCategory
import com.example.usb.PlainErrorFormatter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlainErrorFormatterTest {

    @Test
    fun mapsUsbDetachToPlainMessage() {
        assertEquals(
            "USB disconnected. Check the cable and the OTG connection.",
            PlainErrorFormatter.toPlainMessage("USB detached: ENODEV on controlTransfer ret=-1"),
        )
    }

    @Test
    fun mapsUsbIoErrorToPlainMessage() {
        val msg = PlainErrorFormatter.toPlainMessage("bulkTransfer failed with IOException ret=-1")
        assertTrue(msg.contains("USB dongle"))
        assertTrue(msg.contains("OTG"))
    }

    @Test
    fun mapsWrongPasswordAndDhcpAndRateLimitAndOffline() {
        assertTrue(PlainErrorFormatter.toPlainMessage("M3 MIC fail during WPA2 handshake").contains("password"))
        assertTrue(PlainErrorFormatter.toPlainMessage("DHCP offer timed out after 8s").contains("IP address"))
        assertTrue(PlainErrorFormatter.toPlainMessage("GitHub HTTP 429 rate limit exceeded").contains("GitHub"))
        assertTrue(PlainErrorFormatter.toPlainMessage("java.net.UnknownHostException: api.github.com").contains("internet"))
    }

    @Test
    fun mapsSigningConflictAndStorageAndPermission() {
        assertTrue(PlainErrorFormatter.toPlainMessage("STATUS_FAILURE_CONFLICT: different key").contains("Uninstall"))
        assertTrue(PlainErrorFormatter.toPlainMessage("STATUS_FAILURE_STORAGE").contains("storage"))
        assertTrue(PlainErrorFormatter.toPlainMessage("USB permission denied by user").contains("permission"))
    }

    @Test
    fun apkInstallPermissionDeniedNeverProducesUsbMessage() {
        val categorized = PlainErrorFormatter.toPlainMessage(
            "INSTALL_FAILED_INTERNAL_ERROR: Permission Denied",
            ErrorCategory.APK_INSTALL,
        )
        assertEquals(PlainErrorFormatter.APK_INSTALL_BLOCKED_FALLBACK_MESSAGE, categorized)
        assertFalse(categorized.contains("USB access", ignoreCase = true))
        assertFalse(categorized.contains("dongle", ignoreCase = true))
        assertFalse(categorized.contains("OTG", ignoreCase = true))

        val generic = PlainErrorFormatter.toPlainMessage(
            "INSTALL_FAILED_INTERNAL_ERROR: Permission Denied",
        )
        assertEquals(PlainErrorFormatter.APK_INSTALL_BLOCKED_FALLBACK_MESSAGE, generic)
        assertFalse(generic.contains("USB access", ignoreCase = true))
        assertFalse(generic.contains("dongle", ignoreCase = true))
        assertFalse(generic.contains("OTG", ignoreCase = true))

        val statusUnknown = PlainErrorFormatter.toPlainMessage(
            "STATUS_FAILURE_UNKNOWN 0xDEADBEEF IllegalStateException at line 99",
        )
        assertEquals(PlainErrorFormatter.APK_INSTALL_BLOCKED_FALLBACK_MESSAGE, statusUnknown)
    }

    @Test
    fun realUsbPermissionDeniedStillProducesUsbMessage() {
        val msg = PlainErrorFormatter.toPlainMessage(
            "USB permission denied by user",
            ErrorCategory.USB,
        )
        assertTrue(msg.contains("USB access was denied"))
    }

    @Test
    fun updateCheckPermissionDeniedNeverProducesUsbMessage() {
        val msg = PlainErrorFormatter.toPlainMessage(
            "Permission Denied",
            ErrorCategory.UPDATE_CHECK,
        )
        assertFalse(msg.contains("USB", ignoreCase = true))
        assertTrue(msg.contains("update check", ignoreCase = true))
    }

    @Test
    fun keepsShortPlainMessagesAndHidesNoisyRawCodes() {
        assertEquals(
            "Cancelled by user.",
            PlainErrorFormatter.toPlainMessage("Cancelled by user."),
        )
        assertEquals(
            "Connection error occurred. Open Diagnostics for technical details.",
            PlainErrorFormatter.toPlainMessage("UNKNOWN_CODE 0xDEADBEEF IllegalStateException at line 99"),
        )
    }
}
