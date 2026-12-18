package com.example.usb

import android.content.Context
import java.util.Locale

/**
 * Pure-JVM testable policy helpers for sticky background persistence, WakeLock/WifiLock gating,
 * notification formatting, and task-removal behavior.
 */
object BackgroundPersistencePolicy {

    const val NOTIFICATION_CHANNEL_ID = "usb_switcher_session_channel"
    const val LEGACY_NOTIFICATION_CHANNEL_ID = "mt7601u_session_channel"
    const val NOTIFICATION_CHANNEL_NAME = "USB Switcher"

    data class ActiveSessionRecord(
        val pendingRestore: Boolean = false,
        val ssid: String? = null,
        val vpnWasActive: Boolean = false,
        val isOpenNetwork: Boolean = false,
    )

    fun shouldUseStickyStart(keepRunningInBackground: Boolean): Boolean = keepRunningInBackground

    fun shouldStopOnTaskRemoved(keepRunningInBackground: Boolean): Boolean {
        // Swiping the app from Recents must never stop the active Wi-Fi session or VPN.
        return false
    }

    fun shouldAcquireConnectionLocks(state: SessionConnectionState): Boolean =
        state == SessionConnectionState.CONNECTED

    fun shouldDisableHardTimeCap(keepRunningInBackground: Boolean): Boolean =
        keepRunningInBackground

    fun canAttemptStickyRestore(
        keepRunningInBackground: Boolean,
        record: ActiveSessionRecord,
        hasUsbHardwareAttached: Boolean,
        passphraseLength: Int?,
    ): Boolean {
        if (!keepRunningInBackground || !record.pendingRestore) return false
        if (record.ssid.isNullOrBlank() || !hasUsbHardwareAttached) return false
        if (record.isOpenNetwork) {
            return (passphraseLength ?: 0) == 0
        }
        val len = passphraseLength ?: return false
        return len in 8..63
    }

    fun formatConnectedNotification(
        ssid: String,
        txPhyMbps: Int?,
        txPhyLabel: String?,
        liveTxMbps: Double,
        liveRxMbps: Double,
        vpnActive: Boolean,
        lastDropReason: String? = null,
    ): Pair<String, String> {
        val cleanSsid = ssid.trim().ifBlank { "Wi-Fi" }
        val title = if (vpnActive) {
            "$cleanSsid · VPN Active"
        } else {
            cleanSsid
        }
        val phyPart = buildString {
            append("Link ")
            append(txPhyMbps ?: 54)
            append("M")
            if (!txPhyLabel.isNullOrBlank()) {
                append(" (")
                append(txPhyLabel)
                append(")")
            }
        }
        val ratePart = String.format(
            Locale.US,
            "TX %.1f / RX %.1f Mbps",
            liveTxMbps.coerceAtLeast(0.0),
            liveRxMbps.coerceAtLeast(0.0),
        )
        val dropSuffix = lastDropReason?.takeIf { it.isNotBlank() }?.let { " · Drop: $it" }.orEmpty()
        val text = "$phyPart · $ratePart$dropSuffix"
        return title to text
    }

    fun signalBarsForRssi(
        rssiDbm: Int?,
        state: SessionConnectionState,
    ): Int {
        if (state != SessionConnectionState.CONNECTED) return 0
        val rssi = rssiDbm ?: return 3
        return when {
            rssi >= -55 -> 4
            rssi >= -67 -> 3
            rssi >= -78 -> 2
            else -> 1
        }
    }
}

/**
 * SharedPreferences storage for background persistence settings and sticky-service restart metadata.
 * Passphrases are NEVER stored here; they are kept exclusively in AndroidKeyStore via [PassphraseKeystore].
 */
object BackgroundPersistencePrefs {

    private const val PREFS_NAME = "mt7601u_background_prefs"
    private const val KEY_KEEP_RUNNING_IN_BACKGROUND = "keep_running_in_background"
    private const val KEY_ACTIVE_RESTORE_PENDING = "active_restore_pending"
    private const val KEY_ACTIVE_RESTORE_SSID = "active_restore_ssid"
    private const val KEY_ACTIVE_RESTORE_VPN_ACTIVE = "active_restore_vpn_active"
    private const val KEY_ACTIVE_RESTORE_OPEN_NETWORK = "active_restore_open_network"

    fun isKeepRunningInBackground(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_KEEP_RUNNING_IN_BACKGROUND, true)
    }

    fun setKeepRunningInBackground(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_KEEP_RUNNING_IN_BACKGROUND, enabled)
            .apply()
        if (!enabled) {
            clearActiveSessionState(context)
        }
    }

    fun saveActiveSessionState(
        context: Context,
        ssid: String,
        vpnWasActive: Boolean,
        isOpenNetwork: Boolean = false,
    ) {
        val cleanSsid = ssid.trim()
        if (cleanSsid.isEmpty()) return
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ACTIVE_RESTORE_PENDING, true)
            .putString(KEY_ACTIVE_RESTORE_SSID, cleanSsid)
            .putBoolean(KEY_ACTIVE_RESTORE_VPN_ACTIVE, vpnWasActive)
            .putBoolean(KEY_ACTIVE_RESTORE_OPEN_NETWORK, isOpenNetwork)
            .apply()
    }

    fun setActiveVpnFlag(context: Context, vpnActive: Boolean) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_ACTIVE_RESTORE_PENDING, false)) return
        prefs.edit()
            .putBoolean(KEY_ACTIVE_RESTORE_VPN_ACTIVE, vpnActive)
            .apply()
    }

    fun loadActiveSessionState(context: Context): BackgroundPersistencePolicy.ActiveSessionRecord {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return BackgroundPersistencePolicy.ActiveSessionRecord(
            pendingRestore = prefs.getBoolean(KEY_ACTIVE_RESTORE_PENDING, false),
            ssid = prefs.getString(KEY_ACTIVE_RESTORE_SSID, null)?.takeIf { it.isNotBlank() },
            vpnWasActive = prefs.getBoolean(KEY_ACTIVE_RESTORE_VPN_ACTIVE, false),
            isOpenNetwork = prefs.getBoolean(KEY_ACTIVE_RESTORE_OPEN_NETWORK, false),
        )
    }

    fun clearActiveSessionState(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ACTIVE_RESTORE_PENDING, false)
            .remove(KEY_ACTIVE_RESTORE_SSID)
            .putBoolean(KEY_ACTIVE_RESTORE_VPN_ACTIVE, false)
            .putBoolean(KEY_ACTIVE_RESTORE_OPEN_NETWORK, false)
            .apply()
    }
}
