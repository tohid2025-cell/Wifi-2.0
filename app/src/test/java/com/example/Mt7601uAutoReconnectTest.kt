package com.example

import com.example.usb.Mt7601uPassiveScanner
import com.example.usb.Mt7601uSessionEngine
import com.example.usb.Mt7601uSessionFrames
import com.example.usb.Mt7601uWpa2CompleteFrames
import com.example.usb.ReconnectBackoffPolicy
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Mt7601uAutoReconnectTest {

    private val apBssid = byteArrayOf(0x70, 0x4F, 0x57, 0x55, 0x6E, 0x88.toByte())
    private val otherApBssid = byteArrayOf(0x12, 0x34, 0x56, 0x78, 0x9A.toByte(), 0xBC.toByte())
    private val chipMac = byteArrayOf(0x00, 0x11, 0x22, 0x33, 0x44, 0x55)
    private val leasedIp = byteArrayOf(192.toByte(), 168.toByte(), 1, 105)
    private val bcastMac = ByteArray(6) { 0xFF.toByte() }

    @Test
    fun `backoff schedule is strictly 2s 5s 10s with max 3 attempts`() {
        assertArrayEquals(longArrayOf(2_000L, 5_000L, 10_000L), ReconnectBackoffPolicy.BACKOFF_DELAYS_MS)
        assertEquals(3, ReconnectBackoffPolicy.MAX_RETRY_ATTEMPTS)
        assertEquals(2_000L, ReconnectBackoffPolicy.delayMsForAttempt(1))
        assertEquals(5_000L, ReconnectBackoffPolicy.delayMsForAttempt(2))
        assertEquals(10_000L, ReconnectBackoffPolicy.delayMsForAttempt(3))
        assertNull(ReconnectBackoffPolicy.delayMsForAttempt(0))
        assertNull(ReconnectBackoffPolicy.delayMsForAttempt(4))
    }

    @Test
    fun `timeout constants for beacon loss and no RX are 10s`() {
        assertEquals(10_000L, Mt7601uSessionEngine.BEACON_LOSS_TIMEOUT_MS)
        assertEquals(10_000L, Mt7601uSessionEngine.NO_RX_TIMEOUT_MS)
    }

    @Test
    fun `shouldAutoReconnectOnDrop retries unexpected drops and skips user or fatal stops`() {
        assertTrue(
            ReconnectBackoffPolicy.shouldAutoReconnectOnDrop(
                hasConnectedPreviously = true,
                userRequestedStop = false,
                deviceDetached = false,
                hardCapReached = false,
                macRestoreFailed = false,
                dropReason = "AP Deauth/Disassoc (reason=7)",
                failureReason = null,
            ),
        )
        assertTrue(
            ReconnectBackoffPolicy.shouldAutoReconnectOnDrop(
                hasConnectedPreviously = true,
                userRequestedStop = false,
                deviceDetached = false,
                hardCapReached = false,
                macRestoreFailed = false,
                dropReason = "No beacons from AP for 10s",
                failureReason = null,
            ),
        )
        assertTrue(
            ReconnectBackoffPolicy.shouldAutoReconnectOnDrop(
                hasConnectedPreviously = true,
                userRequestedStop = false,
                deviceDetached = false,
                hardCapReached = false,
                macRestoreFailed = false,
                dropReason = "No RX frames for 10s",
                failureReason = null,
            ),
        )

        // Do not retry when never connected, user disconnected, notification disconnected, detached, hard cap, or MAC error
        assertFalse(
            ReconnectBackoffPolicy.shouldAutoReconnectOnDrop(
                hasConnectedPreviously = false,
                userRequestedStop = false,
                deviceDetached = false,
                hardCapReached = false,
                macRestoreFailed = false,
                dropReason = "AP Deauth",
                failureReason = null,
            ),
        )
        assertFalse(
            ReconnectBackoffPolicy.shouldAutoReconnectOnDrop(
                hasConnectedPreviously = true,
                userRequestedStop = true,
                deviceDetached = false,
                hardCapReached = false,
                macRestoreFailed = false,
                dropReason = "User Disconnect",
                failureReason = null,
            ),
        )
        assertFalse(
            ReconnectBackoffPolicy.shouldAutoReconnectOnDrop(
                hasConnectedPreviously = true,
                userRequestedStop = false,
                deviceDetached = false,
                hardCapReached = false,
                macRestoreFailed = false,
                dropReason = "Notification Disconnect",
                failureReason = null,
            ),
        )
        assertFalse(
            ReconnectBackoffPolicy.shouldAutoReconnectOnDrop(
                hasConnectedPreviously = true,
                userRequestedStop = false,
                deviceDetached = true,
                hardCapReached = false,
                macRestoreFailed = false,
                dropReason = "USB Detached",
                failureReason = null,
            ),
        )
        assertFalse(
            ReconnectBackoffPolicy.shouldAutoReconnectOnDrop(
                hasConnectedPreviously = true,
                userRequestedStop = false,
                deviceDetached = false,
                hardCapReached = true,
                macRestoreFailed = false,
                dropReason = "5-minute hard cap reached",
                failureReason = null,
            ),
        )
        assertFalse(
            ReconnectBackoffPolicy.shouldAutoReconnectOnDrop(
                hasConnectedPreviously = true,
                userRequestedStop = false,
                deviceDetached = false,
                hardCapReached = false,
                macRestoreFailed = true,
                dropReason = "No RX frames for 10s",
                failureReason = "MT_MAC_SYS_CTRL restore failed",
            ),
        )
    }

    @Test
    fun `notification formatting helpers include ssid and drop reason`() {
        val (waitTitle, waitText) = ReconnectBackoffPolicy.formatReconnectingNotification(
            ssid = "Tawhid",
            dropReason = "No beacons from AP for 10s",
            attempt = 2,
            maxAttempts = 3,
            backoffDelayMs = 5_000L,
            attemptingNow = false,
        )
        assertEquals("Wi-Fi Reconnecting (Tawhid)", waitTitle)
        assertTrue(waitText.contains("No beacons from AP for 10s"))
        assertTrue(waitText.contains("5s"))
        assertTrue(waitText.contains("2/3"))

        val (tryTitle, tryText) = ReconnectBackoffPolicy.formatReconnectingNotification(
            ssid = "Tawhid",
            dropReason = "AP Deauth (reason=3)",
            attempt = 3,
            maxAttempts = 3,
            backoffDelayMs = 10_000L,
            attemptingNow = true,
        )
        assertEquals("Wi-Fi Reconnecting (Tawhid)", tryTitle)
        assertTrue(tryText.contains("3/3"))
        assertTrue(tryText.contains("AP Deauth (reason=3)"))

        val (unplugTitle, unplugText) = ReconnectBackoffPolicy.formatUsbUnpluggedNotification("Tawhid", "USB Detached")
        assertEquals("USB Dongle Unplugged", unplugTitle)
        assertTrue(unplugText.contains("Tawhid"))
        assertTrue(unplugText.contains("USB Detached"))

        val (failTitle, failText) = ReconnectBackoffPolicy.formatFailedNotification("Tawhid", "No RX frames for 10s", "AP unreachable")
        assertEquals("Wi-Fi Failed (Tawhid)", failTitle)
        assertTrue(failText.contains("No RX frames for 10s"))
        assertTrue(failText.contains("AP unreachable"))
    }

    @Test
    fun `parseSessionRxBuffer counts apBeaconCount only for target AP beacons and detects Deauth`() {
        // 1. Target AP beacon (subtype=8, type=0 -> fc=0x0080, A2=apBssid, A3=apBssid)
        val apBeaconMpdu = ByteArray(36)
        apBeaconMpdu[0] = 0x80.toByte()
        apBeaconMpdu[1] = 0x00
        bcastMac.copyInto(apBeaconMpdu, 4)
        apBssid.copyInto(apBeaconMpdu, 10)
        apBssid.copyInto(apBeaconMpdu, 16)
        val apBeaconUrb = wrapRxMpdu(apBeaconMpdu)
        val parsedTargetBeacon = Mt7601uSessionFrames.parseSessionRxBuffer(
            apBeaconUrb,
            apBeaconUrb.size,
            chipMac,
            apBssid,
            leasedIp,
        )
        assertEquals(1, parsedTargetBeacon.framesInUrb)
        assertEquals(1, parsedTargetBeacon.apBeaconCount)

        // 2. Other AP beacon must NOT increment apBeaconCount
        val otherBeaconMpdu = ByteArray(36)
        otherBeaconMpdu[0] = 0x80.toByte()
        otherBeaconMpdu[1] = 0x00
        bcastMac.copyInto(otherBeaconMpdu, 4)
        otherApBssid.copyInto(otherBeaconMpdu, 10)
        otherApBssid.copyInto(otherBeaconMpdu, 16)
        val otherBeaconUrb = wrapRxMpdu(otherBeaconMpdu)
        val parsedOtherBeacon = Mt7601uSessionFrames.parseSessionRxBuffer(
            otherBeaconUrb,
            otherBeaconUrb.size,
            chipMac,
            apBssid,
            leasedIp,
        )
        assertEquals(1, parsedOtherBeacon.framesInUrb)
        assertEquals(0, parsedOtherBeacon.apBeaconCount)

        // 3. Deauth from AP (subtype=12, type=0 -> fc=0x00C0, A1=chipMac, A2=apBssid, reason=7)
        val deauthMpdu = ByteArray(26)
        deauthMpdu[0] = 0xC0.toByte()
        deauthMpdu[1] = 0x00
        chipMac.copyInto(deauthMpdu, 4)
        apBssid.copyInto(deauthMpdu, 10)
        apBssid.copyInto(deauthMpdu, 16)
        deauthMpdu[24] = 7
        deauthMpdu[25] = 0
        val deauthUrb = wrapRxMpdu(deauthMpdu)
        val parsedDeauth = Mt7601uSessionFrames.parseSessionRxBuffer(
            deauthUrb,
            deauthUrb.size,
            chipMac,
            apBssid,
            leasedIp,
        )
        val deauthEvent = parsedDeauth.events
            .filterIsInstance<Mt7601uSessionFrames.SessionRxEvent.DeauthOrDisassoc>()
            .singleOrNull()
        assertEquals(7, deauthEvent?.reason)
    }

    private fun wrapRxMpdu(mpdu: ByteArray): ByteArray {
        val paddedMpduLen = (mpdu.size + 3) and 3.inv()
        val dmaLen = Mt7601uPassiveScanner.MT_RXWI_SIZE + paddedMpduLen
        val totalSeg = Mt7601uPassiveScanner.MT_DMA_HDRS + dmaLen
        val urb = ByteArray(totalSeg)
        urb[0] = (dmaLen and 0xFF).toByte()
        urb[1] = ((dmaLen ushr 8) and 0xFF).toByte()
        writeLe32(urb, 4, 0)
        val ctl = (mpdu.size and Mt7601uPassiveScanner.MT_RXWI_CTL_MPDU_LEN_MASK) shl
            Mt7601uPassiveScanner.MT_RXWI_CTL_MPDU_LEN_SHIFT
        writeLe32(urb, 8, ctl)
        mpdu.copyInto(urb, 4 + Mt7601uPassiveScanner.MT_RXWI_SIZE)
        return urb
    }

    private fun writeLe32(buf: ByteArray, off: Int, v: Int) {
        buf[off] = (v and 0xFF).toByte()
        buf[off + 1] = ((v ushr 8) and 0xFF).toByte()
        buf[off + 2] = ((v ushr 16) and 0xFF).toByte()
        buf[off + 3] = ((v ushr 24) and 0xFF).toByte()
    }
}
