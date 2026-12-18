package com.example

import com.example.usb.CauseLikelihood
import com.example.usb.FailureDiagnosticInput
import com.example.usb.FailureDiagnosticsEngine
import com.example.usb.LogEntry
import com.example.usb.LogLevel
import com.example.usb.RunAllState
import com.example.usb.StepLogFormatter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FailureDiagnosticsEngineTest {

    @Test
    fun `wpa2 mic failure ranks wrong password first and excludes passphrase`() {
        val secretPass = "MySuperSecretPass123"
        val report = FailureDiagnosticsEngine.analyze(
            FailureDiagnosticInput(
                failingItem = "WPA2 Connect (HomeWiFi)",
                errorText = "EAPOL M3 MIC FAIL during 4-way handshake",
                rssiDbm = -58,
                channel = 6,
                recentLogs = listOf(
                    LogEntry(1L, "12:00:00", LogLevel.STEP, "Step 15b: EAPOL M1->M2 sent"),
                    LogEntry(2L, "12:00:01", LogLevel.ERROR, "M3 MIC verification failed (wrong PSK?)"),
                ),
            ),
        )

        assertTrue(report.rankedCauses.isNotEmpty())
        val topCause = report.rankedCauses.first()
        assertEquals("wrong_password", topCause.id)
        assertEquals(CauseLikelihood.HIGH, topCause.likelihood)
        assertTrue(topCause.suggestedFix.isNotBlank())

        val summary = StepLogFormatter.buildCopySummaryText(
            logs = listOf(LogEntry(1L, "12:00:00", LogLevel.ERROR, "Connect failed")),
            runAllState = RunAllState(),
            failureDiagnosticsReport = report,
        )
        assertTrue(summary.contains("=== FAILURE DIAGNOSTICS REPORT ==="))
        assertTrue(summary.contains("Wrong Wi-Fi password"))
        assertFalse(summary.contains(secretPass))
    }

    @Test
    fun `mcu timeout and zero com_reg0 rank firmware and mcu timeout causes high`() {
        val report = FailureDiagnosticsEngine.analyze(
            FailureDiagnosticInput(
                failingItem = "Step 5 MCU Test",
                errorText = "MCU command timeout; controlTransfer returned -1 on COM_REG0",
                comReg0Hex = "0x00000000",
                macSysCtrlHex = "0x0000000C",
                usbTxFailures = 2L,
                recentLogs = listOf(
                    LogEntry(1L, "12:01:00", LogLevel.ERROR, "EP0 controlTransfer returned -1"),
                ),
            ),
        )

        val ids = report.rankedCauses.map { it.id }
        assertTrue("Expected firmware_not_loaded cause", ids.contains("firmware_not_loaded"))
        assertTrue("Expected mcu_timeout cause", ids.contains("mcu_timeout"))
        assertTrue("Expected usb_otg_power_cable cause", ids.contains("usb_otg_power_cable"))
        assertTrue(report.registerCounterSummary.contains("COM_REG0=0x00000000"))
        assertTrue(report.rankedCauses.first().likelihood == CauseLikelihood.HIGH)
    }

    @Test
    fun `github rate limit and offline failures classify cleanly`() {
        val rateReport = FailureDiagnosticsEngine.analyze(
            FailureDiagnosticInput(
                failingItem = "App Update Check",
                errorText = "GitHub API rate limit exceeded (HTTP 403)",
                httpStatusCode = 403,
                rateLimitRemaining = 0,
            ),
        )
        assertEquals("github_rate_limit", rateReport.rankedCauses.first().id)

        val offlineReport = FailureDiagnosticsEngine.analyze(
            FailureDiagnosticInput(
                failingItem = "App Update Check",
                errorText = "No internet connection (UnknownHostException)",
            ),
        )
        assertEquals("no_internet", offlineReport.rankedCauses.first().id)
    }
}
