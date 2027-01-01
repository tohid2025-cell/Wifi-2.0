package com.example

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.usb.Mt7601uFirmwareStorage
import com.example.usb.SpeedDebugController
import com.example.usb.SpeedTestRunner
import com.example.usb.UsbSwitcherViewModel
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleRobolectricTest {

    @Test
    fun `read string from context`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val appName = context.getString(R.string.app_name)
        assertEquals("USB Switcher", appName)
    }

    @Test
    fun `app version is v1_51_1 bundled firmware loads and aggregations default off`() {
        assertEquals("1.51.1", BuildConfig.VERSION_NAME)
        assertEquals(53, BuildConfig.VERSION_CODE)
        assertEquals(true, com.example.usb.FirmwareLoaderKnownGood.DEFAULT_SKIP_VENDOR_RESET)
        assertEquals(4096, com.example.usb.FirmwareLoaderKnownGood.DEFAULT_CHUNK_PAYLOAD_BYTES)

        SpeedDebugController.resetSettingsToDefaults()
        val speedDefaults = SpeedDebugController.currentSettings()
        assertFalse(speedDefaults.parallelRxUrbs)
        assertFalse(speedDefaults.txBatchQueue)
        assertFalse(speedDefaults.vpnFastLoop)
        assertFalse(speedDefaults.mtu1500)
        assertTrue(speedDefaults.htRatesEnabled)
        assertTrue(speedDefaults.blockDnsAaaaEnabled)
        assertFalse(speedDefaults.dropQuicUdp443)
        assertFalse(speedDefaults.ampduAggregationEnabled)
        assertFalse(speedDefaults.txAggregationEnabled)
        assertFalse(speedDefaults.rxAggregationEnabled)
        assertEquals("https://speed.cloudflare.com/__down?bytes=25000000", speedDefaults.speedTestTargetUrl)
        assertEquals(1400, speedDefaults.activeMtu)

        val app = ApplicationProvider.getApplicationContext<Application>()
        val bundledFw = Mt7601uFirmwareStorage.loadBundledOrCachedFirmware(app).getOrNull()
        assertNotNull("Bundled assets/mt7601u.bin must load automatically", bundledFw)
        assertEquals(45_412, bundledFw!!.image.totalSize)
        assertTrue(bundledFw.sourceLabel.contains("Bundled", ignoreCase = true))

        val license = Mt7601uFirmwareStorage.loadBundledLicenseText(app)
        assertNotNull("Bundled firmware license file must exist", license)
        if (license != null) {
            assertTrue(license.contains("MediaTek") || license.contains("Ralink"))
        }

        val viewModel = UsbSwitcherViewModel(app)
        val firstLog = viewModel.uiState.value.logs.firstOrNull()
        assertTrue("First log entry must exist and include v1.51.1", firstLog != null && firstLog.title.contains("v1.51.1"))
        assertEquals(11, viewModel.uiState.value.startupInitState.steps.size)
        // Bundled firmware loads asynchronously on Dispatchers.IO since v1.45 to keep startup off the main thread.
        val waitDeadlineMs = System.currentTimeMillis() + 5_000L
        while (
            (!viewModel.uiState.value.firmwareState.isBundled ||
                viewModel.uiState.value.firmwareState.bundledLicenseText.isBlank()) &&
            System.currentTimeMillis() < waitDeadlineMs
        ) {
            Thread.sleep(25L)
        }
        assertTrue(viewModel.uiState.value.firmwareState.isBundled)
        assertTrue(viewModel.uiState.value.firmwareState.bundledLicenseText.isNotBlank())
        assertFalse(viewModel.uiState.value.updateState.showUpdateDialog)
        assertFalse(viewModel.uiState.value.updateState.lastErrorWasManual)
        assertFalse(viewModel.uiState.value.floatingSignalBubbleEnabled)

        viewModel.setFloatingSignalBubbleEnabled(true)
        assertTrue(viewModel.uiState.value.floatingSignalBubbleEnabled)
        assertTrue(com.example.usb.BackgroundPersistencePrefs.isFloatingBubbleEnabled(app))
        viewModel.setFloatingSignalBubbleEnabled(false)
        assertFalse(com.example.usb.BackgroundPersistencePrefs.isFloatingBubbleEnabled(app))

        viewModel.dismissStartupToHome()
        assertTrue(viewModel.uiState.value.startupInitState.completed)

        assertEquals(true, viewModel.uiState.value.firmwareState.skipVendorReset)
        assertEquals(4096, viewModel.uiState.value.firmwareState.chunkPayloadBytes)

        viewModel.setUseUsbRequestUrb(true)
        viewModel.setSkipVendorReset(true)
        assertTrue(viewModel.uiState.value.firmwareState.useUsbRequestUrb)
        assertTrue(viewModel.uiState.value.firmwareState.skipVendorReset)

        val secretPassphrase = "SuperSecretWpa2Password99!"
        viewModel.updateWpa2Passphrase(secretPassphrase)
        assertEquals(secretPassphrase, viewModel.uiState.value.wpa2Passphrase)

        val keyLogs = viewModel.buildEssentialLogs()
        val lastLogs = viewModel.buildPlainTextLogs(lastN = 40)
        val fullLogs = viewModel.buildFullDetailedTextLogs()
        val summaryLogs = viewModel.buildCopySummaryLogs()
        assertTrue(keyLogs.contains("v1.51.1"))
        assertTrue(lastLogs.contains("v1.51.1"))
        assertTrue(fullLogs.contains("v1.51.1"))
        assertFalse(keyLogs.contains(secretPassphrase))
        assertFalse(lastLogs.contains(secretPassphrase))
        assertFalse(fullLogs.contains(secretPassphrase))
        assertFalse(summaryLogs.contains(secretPassphrase))
    }

    @Test
    fun `speedTest requires connected dongle VPN and only counts server confirmed upload bytes`() {
        SpeedDebugController.resetCounters()
        SpeedTestRunner.start("https://speed.cloudflare.com/__down?bytes=25000000")
        val disconnectedTelemetry = SpeedDebugController.telemetry.value
        assertFalse(disconnectedTelemetry.speedTestRunning)
        assertEquals("Not connected", disconnectedTelemetry.speedTestPhase)
        assertEquals(0.0, disconnectedTelemetry.speedTestDownloadMbps, 0.0001)
        assertEquals(0.0, disconnectedTelemetry.speedTestUploadMbps, 0.0001)

        // Upload rejecting every batch with HTTP 500 must report 0 Mbps confirmed
        val failingUpload = runBlocking {
            SpeedTestRunner.measureHttpUpload(
                urlStr = "https://speed.cloudflare.com/__up",
                connectionFactory = { url -> FakeUploadConnection(url, status = 500) },
                isLinkAlive = { true },
                onProgressMbps = {},
            )
        }
        assertEquals(0.0, failingUpload.first, 0.0001)
        assertTrue(failingUpload.second.contains("500") || failingUpload.second.contains("failed"))

        // Upload confirming batches with HTTP 200 reports positive Mbps > 0
        val okUpload = runBlocking {
            SpeedTestRunner.measureHttpUpload(
                urlStr = "https://speed.cloudflare.com/__up",
                connectionFactory = { url -> FakeUploadConnection(url, status = 200) },
                isLinkAlive = { true },
                onProgressMbps = {},
            )
        }
        assertTrue("Confirmed HTTP 200 upload should yield > 0 Mbps", okUpload.first > 0.0)
        assertTrue(okUpload.second.contains("confirmed"))
    }

    private class FakeUploadConnection(
        url: URL,
        private val status: Int,
    ) : HttpURLConnection(url) {
        private val buffer = ByteArrayOutputStream()
        override fun disconnect() {}
        override fun usingProxy(): Boolean = false
        override fun connect() {}
        override fun getOutputStream(): OutputStream = buffer
        override fun getResponseCode(): Int = status
        override fun getInputStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))
    }
}
