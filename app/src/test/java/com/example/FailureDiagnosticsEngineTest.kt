package com.example

import com.example.usb.CauseLikelihood
import com.example.usb.DiagnosticDomain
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
                domain = DiagnosticDomain.UPDATE_CHECK,
                rateCtlHex = "0x4007",
                macSysCtrlHex = "0x0000000C",
            ),
        )
        assertEquals("no_internet", offlineReport.rankedCauses.first().id)
        assertFalse(offlineReport.rankedCauses.any { it.id == "apk_install_permission" })
        assertFalse(offlineReport.rankedCauses.any { it.title.contains("Install unknown apps", ignoreCase = true) })
        assertFalse(offlineReport.registerCounterSummary.contains("rate_ctl=0x4007"))
        assertFalse(offlineReport.registerCounterSummary.contains("MAC_SYS_CTRL"))
    }

    @Test
    fun `apk install permission rule triggers only for APK_INSTALL domain when permission is false and never for USB_STAGE1`() {
        val installPermFalseReport = FailureDiagnosticsEngine.analyze(
            FailureDiagnosticInput(
                failingItem = "APK Update Install",
                errorText = "Install unknown apps permission required for package installer",
                domain = DiagnosticDomain.APK_INSTALL,
                canRequestPackageInstalls = false,
            ),
        )
        assertTrue(installPermFalseReport.rankedCauses.any { it.id == "apk_install_permission" })

        val installPermTrueConflictReport = FailureDiagnosticsEngine.analyze(
            FailureDiagnosticInput(
                failingItem = "APK Update Install",
                errorText = "Package installer failed: STATUS_FAILURE_CONFLICT Signed with a different key",
                domain = DiagnosticDomain.APK_INSTALL,
                canRequestPackageInstalls = true,
            ),
        )
        assertFalse(installPermTrueConflictReport.rankedCauses.any { it.id == "apk_install_permission" })
        assertEquals("apk_signing_key_mismatch", installPermTrueConflictReport.rankedCauses.first().id)

        val stage1Report = FailureDiagnosticsEngine.analyze(
            FailureDiagnosticInput(
                failingItem = "USB Driver Stage-1 (0BDA:F179)",
                errorText = "controlTransfer IN timeout on REG_SYS_CFG",
                domain = DiagnosticDomain.USB_STAGE1,
                rateCtlHex = "0x4007",
            ),
        )
        assertFalse(stage1Report.rankedCauses.any { it.id == "apk_install_permission" })
        assertFalse(stage1Report.registerCounterSummary.contains("rate_ctl=0x4007"))
    }

    @Test
    fun `usb detached ranks otg power or cable first and suppresses mcu calibration and replug causes`() {
        val report = FailureDiagnosticsEngine.analyze(
            FailureDiagnosticInput(
                failingItem = "Step 10 Calibration",
                errorText = "USB DETACHED while running RXDC calibration (controlTransfer ret=-1 ENODEV)",
                domain = DiagnosticDomain.WIFI_STEP_OR_LINK,
                comReg0Hex = "0x00000000",
                macSysCtrlHex = "0x0000000C",
                recentLogs = listOf(
                    LogEntry(1L, "12:02:00", LogLevel.ERROR, "USB DETACHED during controlTransfer ret=-1"),
                    LogEntry(2L, "12:02:01", LogLevel.ERROR, "Calibration convergence timeout & MAC_SYS_CTRL != 0"),
                ),
            ),
        )

        assertTrue(report.rankedCauses.isNotEmpty())
        val top = report.rankedCauses.first()
        assertEquals("usb_otg_power_cable", top.id)
        assertEquals(CauseLikelihood.HIGH, top.likelihood)
        assertFalse(report.rankedCauses.any { it.id == "mcu_timeout" })
        assertFalse(report.rankedCauses.any { it.id == "calibration_converge_fail" })
        assertFalse(report.rankedCauses.any { it.id == "dongle_needs_replug" })
    }
}
