package com.example

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.usb.UsbSwitcherViewModel
import org.junit.Assert.assertEquals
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
  fun `app version is v1_34 and shown in first log line`() {
    assertEquals("1.34", BuildConfig.VERSION_NAME)
    assertEquals(35, BuildConfig.VERSION_CODE)
    assertEquals(true, com.example.usb.FirmwareLoaderKnownGood.DEFAULT_SKIP_VENDOR_RESET)
    assertEquals(4096, com.example.usb.FirmwareLoaderKnownGood.DEFAULT_CHUNK_PAYLOAD_BYTES)

    val speedDefaults = com.example.usb.SpeedDebugController.currentSettings()
    assertEquals(false, speedDefaults.parallelRxUrbs)
    assertEquals(false, speedDefaults.txBatchQueue)
    assertEquals(false, speedDefaults.vpnFastLoop)
    assertEquals(false, speedDefaults.mtu1500)
    assertEquals(true, speedDefaults.htRatesEnabled)
    assertEquals(true, speedDefaults.txAggregationEnabled)
    assertEquals("https://speed.cloudflare.com/__down?bytes=25000000", speedDefaults.speedTestTargetUrl)
    assertEquals(1400, speedDefaults.activeMtu)

    val app = ApplicationProvider.getApplicationContext<Application>()
    val viewModel = UsbSwitcherViewModel(app)
    val firstLog = viewModel.uiState.value.logs.firstOrNull()
    assertTrue("First log entry must exist and include v1.34", firstLog != null && firstLog.title.contains("v1.34"))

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
    assertTrue(keyLogs.contains("v1.34"))
    assertTrue(lastLogs.contains("v1.34"))
    assertTrue(fullLogs.contains("v1.34"))
    assertTrue(!keyLogs.contains(secretPassphrase))
    assertTrue(!lastLogs.contains(secretPassphrase))
    assertTrue(!fullLogs.contains(secretPassphrase))
    assertTrue(!summaryLogs.contains(secretPassphrase))
  }
}
