package com.example

import com.example.usb.BackgroundPersistencePolicy
import com.example.usb.FloatingBubblePolicy
import com.example.usb.SessionConnectionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackgroundPersistenceTest {

    @Test
    fun channelNameIsUsbSwitcherAndUniqueIdIsUsed() {
        assertEquals("USB Switcher", BackgroundPersistencePolicy.NOTIFICATION_CHANNEL_NAME)
        assertEquals("usb_switcher_session_channel", BackgroundPersistencePolicy.NOTIFICATION_CHANNEL_ID)
    }

    @Test
    fun stickyStartAndSwipeSurvivalMatchKeepRunningSetting() {
        assertTrue(BackgroundPersistencePolicy.shouldUseStickyStart(true))
        assertFalse(BackgroundPersistencePolicy.shouldUseStickyStart(false))

        assertFalse(BackgroundPersistencePolicy.shouldStopOnTaskRemoved(true))
        assertFalse(BackgroundPersistencePolicy.shouldStopOnTaskRemoved(false))

        assertTrue(BackgroundPersistencePolicy.shouldDisableHardTimeCap(true))
        assertFalse(BackgroundPersistencePolicy.shouldDisableHardTimeCap(false))
    }

    @Test
    fun locksAreHeldOnlyWhileConnected() {
        assertFalse(BackgroundPersistencePolicy.shouldAcquireConnectionLocks(SessionConnectionState.IDLE))
        assertFalse(BackgroundPersistencePolicy.shouldAcquireConnectionLocks(SessionConnectionState.CONNECTING))
        assertFalse(BackgroundPersistencePolicy.shouldAcquireConnectionLocks(SessionConnectionState.RECONNECTING))
        assertFalse(BackgroundPersistencePolicy.shouldAcquireConnectionLocks(SessionConnectionState.DISCONNECTING))
        assertTrue(BackgroundPersistencePolicy.shouldAcquireConnectionLocks(SessionConnectionState.CONNECTED))
    }

    @Test
    fun stickyRestoreEligibilityChecksAllGuards() {
        val validRecord = BackgroundPersistencePolicy.ActiveSessionRecord(
            ssid = "Tawhid",
            vpnWasActive = true,
            pendingRestore = true,
        )
        assertTrue(
            BackgroundPersistencePolicy.canAttemptStickyRestore(
                keepRunningInBackground = true,
                record = validRecord,
                hasUsbHardwareAttached = true,
                passphraseLength = 8,
            ),
        )
        assertFalse(
            BackgroundPersistencePolicy.canAttemptStickyRestore(
                keepRunningInBackground = false,
                record = validRecord,
                hasUsbHardwareAttached = true,
                passphraseLength = 8,
            ),
        )
        assertFalse(
            BackgroundPersistencePolicy.canAttemptStickyRestore(
                keepRunningInBackground = true,
                record = validRecord.copy(pendingRestore = false),
                hasUsbHardwareAttached = true,
                passphraseLength = 8,
            ),
        )
        assertFalse(
            BackgroundPersistencePolicy.canAttemptStickyRestore(
                keepRunningInBackground = true,
                record = validRecord,
                hasUsbHardwareAttached = false,
                passphraseLength = 8,
            ),
        )
        assertFalse(
            BackgroundPersistencePolicy.canAttemptStickyRestore(
                keepRunningInBackground = true,
                record = validRecord,
                hasUsbHardwareAttached = true,
                passphraseLength = 5,
            ),
        )
    }

    @Test
    fun connectedNotificationFormatsSignalStrengthOnlyAndOmitsSsid() {
        val secretSsid = "TawhidHome5G"
        val (titleVeryClose, textVeryClose) = BackgroundPersistencePolicy.formatConnectedNotification(
            rssiDbm = -45,
            state = SessionConnectionState.CONNECTED,
            liveTxMbps = 12.4,
            liveRxMbps = 28.9,
            vpnActive = true,
            lastDropReason = null,
        )
        assertEquals("Very close (-45 dBm)", titleVeryClose)
        assertTrue(textVeryClose.contains("VPN Active"))
        assertTrue(textVeryClose.contains("↓ 28.9 / ↑ 12.4 Mbps"))
        assertFalse(titleVeryClose.contains(secretSsid))
        assertFalse(textVeryClose.contains(secretSsid))

        assertEquals(
            "Good (-58 dBm)",
            BackgroundPersistencePolicy.formatConnectedNotification(-58, SessionConnectionState.CONNECTED, 1.0, 2.0, true).first,
        )
        assertEquals(
            "Medium (-70 dBm)",
            BackgroundPersistencePolicy.formatConnectedNotification(-70, SessionConnectionState.CONNECTED, 1.0, 2.0, false).first,
        )
        assertEquals(
            "Weak (-82 dBm)",
            BackgroundPersistencePolicy.formatConnectedNotification(-82, SessionConnectionState.CONNECTED, 1.0, 2.0, true).first,
        )
    }

    @Test
    fun floatingBubbleColorAndSnapPolicyMatchSignalTiers() {
        assertEquals(
            BackgroundPersistencePolicy.BubbleSignalColor.GREEN,
            BackgroundPersistencePolicy.bubbleColorForRssi(-50, SessionConnectionState.CONNECTED),
        )
        assertEquals(
            BackgroundPersistencePolicy.BubbleSignalColor.GREEN,
            BackgroundPersistencePolicy.bubbleColorForRssi(-65, SessionConnectionState.CONNECTED),
        )
        assertEquals(
            BackgroundPersistencePolicy.BubbleSignalColor.YELLOW,
            BackgroundPersistencePolicy.bubbleColorForRssi(-70, SessionConnectionState.CONNECTED),
        )
        assertEquals(
            BackgroundPersistencePolicy.BubbleSignalColor.RED,
            BackgroundPersistencePolicy.bubbleColorForRssi(-80, SessionConnectionState.CONNECTED),
        )
        assertEquals(
            BackgroundPersistencePolicy.BubbleSignalColor.RED,
            BackgroundPersistencePolicy.bubbleColorForRssi(-42, SessionConnectionState.IDLE),
        )

        val (line1, line2) = FloatingBubblePolicy.formatBubbleLines(-48, SessionConnectionState.CONNECTED)
        assertEquals("-48 dBm", line1)
        assertEquals("4/4", line2)

        assertEquals(24, FloatingBubblePolicy.snapTargetX(currentX = 120, bubbleWidthPx = 128, screenWidthPx = 1080, edgeMarginPx = 24))
        assertEquals(928, FloatingBubblePolicy.snapTargetX(currentX = 760, bubbleWidthPx = 128, screenWidthPx = 1080, edgeMarginPx = 24))
    }

    @Test
    fun stickyRestoreAllowsOpenNetworkWithZeroPassphrase() {
        val openRecord = BackgroundPersistencePolicy.ActiveSessionRecord(
            ssid = "Airport_Free_WiFi",
            vpnWasActive = true,
            pendingRestore = true,
            isOpenNetwork = true,
        )
        assertTrue(
            BackgroundPersistencePolicy.canAttemptStickyRestore(
                keepRunningInBackground = true,
                record = openRecord,
                hasUsbHardwareAttached = true,
                passphraseLength = 0,
            ),
        )
        assertTrue(
            BackgroundPersistencePolicy.canAttemptStickyRestore(
                keepRunningInBackground = true,
                record = openRecord,
                hasUsbHardwareAttached = true,
                passphraseLength = null,
            ),
        )
        assertFalse(
            BackgroundPersistencePolicy.canAttemptStickyRestore(
                keepRunningInBackground = true,
                record = openRecord,
                hasUsbHardwareAttached = true,
                passphraseLength = 8,
            ),
        )
        assertFalse(
            BackgroundPersistencePolicy.canAttemptStickyRestore(
                keepRunningInBackground = true,
                record = openRecord.copy(isOpenNetwork = false),
                hasUsbHardwareAttached = true,
                passphraseLength = 0,
            ),
        )
    }

    @Test
    fun signalBarsForRssi_mapsConnectedRssiAndDisconnectedState() {
        assertEquals(0, BackgroundPersistencePolicy.signalBarsForRssi(-45, SessionConnectionState.IDLE))
        assertEquals(0, BackgroundPersistencePolicy.signalBarsForRssi(-50, SessionConnectionState.CONNECTING))
        assertEquals(0, BackgroundPersistencePolicy.signalBarsForRssi(-55, SessionConnectionState.RECONNECTING))
        assertEquals(0, BackgroundPersistencePolicy.signalBarsForRssi(-60, SessionConnectionState.DISCONNECTING))
        assertEquals(3, BackgroundPersistencePolicy.signalBarsForRssi(null, SessionConnectionState.CONNECTED))
        assertEquals(4, BackgroundPersistencePolicy.signalBarsForRssi(-50, SessionConnectionState.CONNECTED))
        assertEquals(3, BackgroundPersistencePolicy.signalBarsForRssi(-62, SessionConnectionState.CONNECTED))
        assertEquals(2, BackgroundPersistencePolicy.signalBarsForRssi(-74, SessionConnectionState.CONNECTED))
        assertEquals(1, BackgroundPersistencePolicy.signalBarsForRssi(-85, SessionConnectionState.CONNECTED))
    }

    @Test
    fun classifySignalTier_matchesBoundaries() {
        val c = SessionConnectionState.CONNECTED
        assertEquals(BackgroundPersistencePolicy.SignalQualityTier.VERY_CLOSE, BackgroundPersistencePolicy.classifySignalTier(-30, c))
        assertEquals(BackgroundPersistencePolicy.SignalQualityTier.VERY_CLOSE, BackgroundPersistencePolicy.classifySignalTier(-50, c))
        assertEquals(BackgroundPersistencePolicy.SignalQualityTier.GOOD, BackgroundPersistencePolicy.classifySignalTier(-51, c))
        assertEquals(BackgroundPersistencePolicy.SignalQualityTier.GOOD, BackgroundPersistencePolicy.classifySignalTier(-65, c))
        assertEquals(BackgroundPersistencePolicy.SignalQualityTier.MEDIUM, BackgroundPersistencePolicy.classifySignalTier(-66, c))
        assertEquals(BackgroundPersistencePolicy.SignalQualityTier.MEDIUM, BackgroundPersistencePolicy.classifySignalTier(-75, c))
        assertEquals(BackgroundPersistencePolicy.SignalQualityTier.WEAK, BackgroundPersistencePolicy.classifySignalTier(-76, c))
    }

    @Test
    fun classifySignalTier_appliesThreeDbHysteresisAgainstOneDbJitter() {
        val c = SessionConnectionState.CONNECTED
        val veryClose = BackgroundPersistencePolicy.SignalQualityTier.VERY_CLOSE
        val good = BackgroundPersistencePolicy.SignalQualityTier.GOOD
        val medium = BackgroundPersistencePolicy.SignalQualityTier.MEDIUM
        val weak = BackgroundPersistencePolicy.SignalQualityTier.WEAK

        // 1 dB jitter around -50 does not flip tier
        assertEquals(veryClose, BackgroundPersistencePolicy.classifySignalTier(-51, c, previousTier = veryClose))
        assertEquals(veryClose, BackgroundPersistencePolicy.classifySignalTier(-52, c, previousTier = veryClose))
        assertEquals(good, BackgroundPersistencePolicy.classifySignalTier(-53, c, previousTier = veryClose))
        assertEquals(good, BackgroundPersistencePolicy.classifySignalTier(-49, c, previousTier = good))
        assertEquals(good, BackgroundPersistencePolicy.classifySignalTier(-48, c, previousTier = good))
        assertEquals(veryClose, BackgroundPersistencePolicy.classifySignalTier(-47, c, previousTier = good))

        // 1 dB jitter around -65 does not flip tier
        assertEquals(good, BackgroundPersistencePolicy.classifySignalTier(-66, c, previousTier = good))
        assertEquals(good, BackgroundPersistencePolicy.classifySignalTier(-67, c, previousTier = good))
        assertEquals(medium, BackgroundPersistencePolicy.classifySignalTier(-68, c, previousTier = good))
        assertEquals(medium, BackgroundPersistencePolicy.classifySignalTier(-64, c, previousTier = medium))
        assertEquals(medium, BackgroundPersistencePolicy.classifySignalTier(-63, c, previousTier = medium))
        assertEquals(good, BackgroundPersistencePolicy.classifySignalTier(-62, c, previousTier = medium))

        // 1 dB jitter around -75 does not flip tier
        assertEquals(medium, BackgroundPersistencePolicy.classifySignalTier(-76, c, previousTier = medium))
        assertEquals(medium, BackgroundPersistencePolicy.classifySignalTier(-77, c, previousTier = medium))
        assertEquals(weak, BackgroundPersistencePolicy.classifySignalTier(-78, c, previousTier = medium))
        assertEquals(weak, BackgroundPersistencePolicy.classifySignalTier(-74, c, previousTier = weak))
        assertEquals(weak, BackgroundPersistencePolicy.classifySignalTier(-73, c, previousTier = weak))
        assertEquals(medium, BackgroundPersistencePolicy.classifySignalTier(-72, c, previousTier = weak))

        // Multi-tier jumps still move directly
        assertEquals(veryClose, BackgroundPersistencePolicy.classifySignalTier(-40, c, previousTier = weak))
        assertEquals(weak, BackgroundPersistencePolicy.classifySignalTier(-82, c, previousTier = veryClose))
    }
}
