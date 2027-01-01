package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.usb.VpnAppRoutingMode
import com.example.usb.VpnAppRoutingPolicy
import com.example.usb.VpnAppRoutingStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class VpnAppRoutingTest {

    @Test
    fun `policy resolves ALL_APPS bypass and SELECTED_APPS_ONLY allow lists while protecting self app`() {
        val selfPkg = "com.aistudio.usbswitcher.mtkxqp"
        val installed = setOf(selfPkg, "com.android.chrome", "com.google.android.youtube", "com.whatsapp")

        // Default ALL_APPS with no bypass leaves both directives empty
        val defaultAll = VpnAppRoutingPolicy.resolveDirectives(
            mode = VpnAppRoutingMode.ALL_APPS,
            bypassedPackages = emptySet(),
            selectedPackages = emptySet(),
            installedPackages = installed,
            selfPackageName = selfPkg,
        )
        assertTrue(defaultAll.allowedPackages.isEmpty())
        assertTrue(defaultAll.disallowedPackages.isEmpty())

        // Bypassing Chrome + selfPkg forces Chrome into disallowed and keeps selfPkg routed
        val bypassed = VpnAppRoutingPolicy.resolveDirectives(
            mode = VpnAppRoutingMode.ALL_APPS,
            bypassedPackages = setOf("com.android.chrome", selfPkg, "com.missing.app"),
            selectedPackages = emptySet(),
            installedPackages = installed,
            selfPackageName = selfPkg,
        )
        assertEquals(listOf("com.android.chrome"), bypassed.disallowedPackages)
        assertTrue(bypassed.allowedPackages.isEmpty())
        assertTrue(
            VpnAppRoutingPolicy.isPackageRoutedThroughDongle(
                packageName = selfPkg,
                mode = VpnAppRoutingMode.ALL_APPS,
                bypassedPackages = setOf(selfPkg),
                selectedPackages = emptySet(),
                selfPackageName = selfPkg,
            ),
        )
        assertFalse(
            VpnAppRoutingPolicy.isPackageRoutedThroughDongle(
                packageName = "com.android.chrome",
                mode = VpnAppRoutingMode.ALL_APPS,
                bypassedPackages = setOf("com.android.chrome"),
                selectedPackages = emptySet(),
                selfPackageName = selfPkg,
            ),
        )

        // SELECTED_APPS_ONLY routes only selected + selfPkg
        val selectedOnly = VpnAppRoutingPolicy.resolveDirectives(
            mode = VpnAppRoutingMode.SELECTED_APPS_ONLY,
            bypassedPackages = emptySet(),
            selectedPackages = setOf("com.google.android.youtube"),
            installedPackages = installed,
            selfPackageName = selfPkg,
        )
        assertEquals(listOf(selfPkg, "com.google.android.youtube"), selectedOnly.allowedPackages)
        assertTrue(selectedOnly.disallowedPackages.isEmpty())
    }

    @Test
    fun `store persists routing preferences and detects reconnect requirement when VPN active`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        VpnAppRoutingStore.resetRoutingDefaults(context)
        VpnAppRoutingStore.markAppliedInActiveVpn(context)

        assertEquals(VpnAppRoutingMode.ALL_APPS, VpnAppRoutingStore.getMode(context))
        assertFalse(VpnAppRoutingStore.needsReconnectToApply(context, vpnActive = true))

        // Bypass one app while VPN active -> requires reconnect
        VpnAppRoutingStore.setAppRoutedThroughDongle(context, "com.android.chrome", routeThroughDongle = false)
        assertTrue(VpnAppRoutingStore.getBypassedPackages(context).contains("com.android.chrome"))
        assertTrue(VpnAppRoutingStore.needsReconnectToApply(context, vpnActive = true))
        assertFalse(VpnAppRoutingStore.needsReconnectToApply(context, vpnActive = false))

        // Mark re-applied clears pending flag
        VpnAppRoutingStore.markAppliedInActiveVpn(context)
        assertFalse(VpnAppRoutingStore.needsReconnectToApply(context, vpnActive = true))

        // Switch mode to SELECTED_APPS_ONLY and select YouTube
        VpnAppRoutingStore.setMode(context, VpnAppRoutingMode.SELECTED_APPS_ONLY)
        VpnAppRoutingStore.setAppRoutedThroughDongle(context, "com.google.android.youtube", routeThroughDongle = true)
        assertEquals(VpnAppRoutingMode.SELECTED_APPS_ONLY, VpnAppRoutingStore.getMode(context))
        assertTrue(VpnAppRoutingStore.getSelectedPackages(context).contains("com.google.android.youtube"))
        assertTrue(VpnAppRoutingStore.needsReconnectToApply(context, vpnActive = true))

        // Attempt to bypass self package is ignored
        VpnAppRoutingStore.setMode(context, VpnAppRoutingMode.ALL_APPS)
        VpnAppRoutingStore.setAppRoutedThroughDongle(context, context.packageName, routeThroughDongle = false)
        assertFalse(VpnAppRoutingStore.getBypassedPackages(context).contains(context.packageName))

        VpnAppRoutingStore.clearAppliedVpnSignature()
        VpnAppRoutingStore.resetRoutingDefaults(context)
    }
}
