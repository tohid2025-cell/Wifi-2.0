package com.example

import com.example.usb.BackgroundPersistencePolicy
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
    fun connectedNotificationFormatsSsidAndLiveRatesWithoutSecrets() {
        val (title, text) = BackgroundPersistencePolicy.formatConnectedNotification(
            ssid = "Tawhid",
            txPhyMbps = 65,
            txPhyLabel = "HT MCS 7",
            liveTxMbps = 12.4,
            liveRxMbps = 28.9,
            vpnActive = true,
            lastDropReason = null,
        )
        assertEquals("Tawhid · VPN Active", title)
        assertTrue(text.contains("Link 65M (HT MCS 7)"))
        assertTrue(text.contains("TX 12.4 / RX 28.9 Mbps"))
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
}
