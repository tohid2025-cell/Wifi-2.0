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
  fun `app version is v1_16 and shown in first log line`() {
    assertEquals("1.16", BuildConfig.VERSION_NAME)
    assertEquals(17, BuildConfig.VERSION_CODE)
    assertEquals(true, com.example.usb.FirmwareLoaderKnownGood.DEFAULT_SKIP_VENDOR_RESET)
    assertEquals(4096, com.example.usb.FirmwareLoaderKnownGood.DEFAULT_CHUNK_PAYLOAD_BYTES)

    val app = ApplicationProvider.getApplicationContext<Application>()
    val viewModel = UsbSwitcherViewModel(app)
    val firstLog = viewModel.uiState.value.logs.firstOrNull()
    assertTrue("First log entry must exist and include v1.16", firstLog != null && firstLog.title.contains("v1.16"))

    assertEquals(true, viewModel.uiState.value.firmwareState.skipVendorReset)
    assertEquals(4096, viewModel.uiState.value.firmwareState.chunkPayloadBytes)

    viewModel.setUseUsbRequestUrb(true)
    viewModel.setSkipVendorReset(true)
    assertTrue(viewModel.uiState.value.firmwareState.useUsbRequestUrb)
    assertTrue(viewModel.uiState.value.firmwareState.skipVendorReset)

    val keyLogs = viewModel.buildEssentialLogs()
    val lastLogs = viewModel.buildPlainTextLogs(lastN = 40)
    val fullLogs = viewModel.buildFullDetailedTextLogs()
    assertTrue(keyLogs.contains("v1.16"))
    assertTrue(lastLogs.contains("v1.16"))
    assertTrue(fullLogs.contains("v1.16"))
  }
}
