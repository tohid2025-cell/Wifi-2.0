package com.example.usb

/**
 * Pure retry/backoff and notification-text policy for Step 17a/17b link drop supervision.
 */
object ReconnectBackoffPolicy {

    // Exact retry backoff schedule requested: 2s, 5s, 10s, then Failed.
    val BACKOFF_DELAYS_MS: LongArray = longArrayOf(2_000L, 5_000L, 10_000L)
    val MAX_RETRY_ATTEMPTS: Int = BACKOFF_DELAYS_MS.size

    fun delayMsForAttempt(attemptOneBased: Int): Long? {
        val idx = attemptOneBased - 1
        return if (idx in BACKOFF_DELAYS_MS.indices) BACKOFF_DELAYS_MS[idx] else null
    }

    /**
     * Returns true when a session termination represents an unexpected Wi-Fi link drop
     * (deauth/disassoc, no beacons, no RX for 10s, RX/DHCP drop) that should be retried
     * with the 2s / 5s / 10s backoff schedule.
     */
    fun shouldAutoReconnectOnDrop(
        hasConnectedPreviously: Boolean,
        userRequestedStop: Boolean,
        deviceDetached: Boolean,
        hardCapReached: Boolean,
        macRestoreFailed: Boolean,
        dropReason: String?,
        failureReason: String?,
    ): Boolean {
        if (!hasConnectedPreviously || userRequestedStop || deviceDetached || hardCapReached || macRestoreFailed) {
            return false
        }
        val combined = listOfNotNull(dropReason, failureReason).joinToString(" | ").lowercase()
        if (combined.contains("user disconnect") ||
            combined.contains("notification disconnect") ||
            combined.contains("user stop") ||
            combined.contains("vpn permission revoked") ||
            combined.contains("hard cap") ||
            combined.contains("service destroyed") ||
            combined.contains("passphrase") ||
            combined.contains("target_ssid")
        ) {
            return false
        }
        return !dropReason.isNullOrBlank() || !failureReason.isNullOrBlank()
    }

    fun formatReconnectingNotification(
        ssid: String,
        dropReason: String,
        attempt: Int,
        maxAttempts: Int,
        backoffDelayMs: Long,
        attemptingNow: Boolean,
    ): Pair<String, String> {
        val cleanSsid = ssid.ifBlank { "Wi-Fi" }
        val title = "Wi-Fi Reconnecting ($cleanSsid)"
        val text = if (attemptingNow) {
            "Attempt $attempt/$maxAttempts connecting... (Drop: $dropReason)"
        } else {
            "Dropped ($dropReason) · Retrying in ${backoffDelayMs / 1000L}s ($attempt/$maxAttempts)"
        }
        return title to text
    }

    fun formatUsbUnpluggedNotification(
        ssid: String,
        reason: String,
    ): Pair<String, String> {
        val cleanSsid = ssid.ifBlank { "Wi-Fi" }
        return "USB Dongle Unplugged" to "Stopped cleanly ($reason) · Plug in dongle to resume \"$cleanSsid\""
    }

    fun formatFailedNotification(
        ssid: String,
        dropReason: String?,
        errorDetail: String,
    ): Pair<String, String> {
        val cleanSsid = ssid.ifBlank { "Wi-Fi" }
        val text = if (!dropReason.isNullOrBlank()) {
            "Drop: $dropReason · $errorDetail"
        } else {
            errorDetail
        }
        return "Wi-Fi Failed ($cleanSsid)" to text
    }
}
