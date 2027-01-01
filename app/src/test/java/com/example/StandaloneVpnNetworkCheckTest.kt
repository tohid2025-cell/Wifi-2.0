package com.example

import android.content.Context
import android.net.ConnectivityManager
import androidx.test.core.app.ApplicationProvider
import com.example.usb.StandaloneVpnController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class StandaloneVpnNetworkCheckTest {

    @Test
    fun startNoticeAndNoInternetMessageAreClear() {
        assertTrue(StandaloneVpnController.START_NOTICE.contains("stops the dongle VPN"))
        assertTrue(StandaloneVpnController.START_NOTICE.contains("phone's own network"))
        assertEquals(
            "No internet network found. Turn on mobile data, Wi-Fi or connect Ethernet",
            StandaloneVpnController.NO_INTERNET_MESSAGE,
        )
    }

    @Test
    fun refusesToStartWithoutUnderlyingInternetNetwork() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        shadowOf(cm).setActiveNetworkInfo(null)
        shadowOf(cm).clearAllNetworks()

        val started = StandaloneVpnController.start(context, experimentalFullTraffic = false)
        assertFalse(started)
        assertFalse(StandaloneVpnController.snapshot.value.running)
        assertEquals(
            StandaloneVpnController.NO_INTERNET_MESSAGE,
            StandaloneVpnController.snapshot.value.lastPlainNotice,
        )
    }
}
