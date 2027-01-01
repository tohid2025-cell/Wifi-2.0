package com.example.usb

import android.content.Context
import java.util.Locale

/**
 * Pure-JVM testable policy helpers for sticky background persistence, WakeLock/WifiLock gating,
 * notification formatting, and task-removal behavior.
 */
object BackgroundPersistencePolicy {

    enum class SignalQualityTier(
        val label: String,
        val bars: Int,
    ) {
        DISCONNECTED("Disconnected", 0),
        WEAK("Weak", 1),
        MEDIUM("Medium", 2),
        GOOD("Good", 3),
        VERY_CLOSE("Very close", 4),
    }

    enum class BubbleSignalColor {
        GREEN,
        YELLOW,
        RED,
    }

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

    const val SIGNAL_HYSTERESIS_DBM = 3
    private const val THRESHOLD_VERY_CLOSE_DBM = -50
    private const val THRESHOLD_GOOD_DBM = -65
    private const val THRESHOLD_MEDIUM_DBM = -75

    fun classifySignalTier(
        rssiDbm: Int?,
        state: SessionConnectionState,
        previousTier: SignalQualityTier? = null,
        hysteresisDbm: Int = SIGNAL_HYSTERESIS_DBM,
    ): SignalQualityTier {
        if (state != SessionConnectionState.CONNECTED) return SignalQualityTier.DISCONNECTED
        val rssi = rssiDbm ?: return previousTier?.takeIf { it != SignalQualityTier.DISCONNECTED }
            ?: SignalQualityTier.GOOD
        val h = hysteresisDbm.coerceAtLeast(0)
        if (previousTier == null || previousTier == SignalQualityTier.DISCONNECTED || h == 0) {
            return when {
                rssi >= THRESHOLD_VERY_CLOSE_DBM -> SignalQualityTier.VERY_CLOSE
                rssi >= THRESHOLD_GOOD_DBM -> SignalQualityTier.GOOD
                rssi >= THRESHOLD_MEDIUM_DBM -> SignalQualityTier.MEDIUM
                else -> SignalQualityTier.WEAK
            }
        }
        var current = previousTier
        while (current != SignalQualityTier.VERY_CLOSE) {
            val nextBoundary = when (current) {
                SignalQualityTier.WEAK -> THRESHOLD_MEDIUM_DBM
                SignalQualityTier.MEDIUM -> THRESHOLD_GOOD_DBM
                SignalQualityTier.GOOD -> THRESHOLD_VERY_CLOSE_DBM
                else -> break
            }
            if (rssi >= nextBoundary + h) {
                current = when (current) {
                    SignalQualityTier.WEAK -> SignalQualityTier.MEDIUM
                    SignalQualityTier.MEDIUM -> SignalQualityTier.GOOD
                    SignalQualityTier.GOOD -> SignalQualityTier.VERY_CLOSE
                    else -> current
                }
            } else {
                break
            }
        }
        while (current != SignalQualityTier.WEAK) {
            val lowerBoundary = when (current) {
                SignalQualityTier.VERY_CLOSE -> THRESHOLD_VERY_CLOSE_DBM
                SignalQualityTier.GOOD -> THRESHOLD_GOOD_DBM
                SignalQualityTier.MEDIUM -> THRESHOLD_MEDIUM_DBM
                else -> break
            }
            if (rssi <= lowerBoundary - h) {
                current = when (current) {
                    SignalQualityTier.VERY_CLOSE -> SignalQualityTier.GOOD
                    SignalQualityTier.GOOD -> SignalQualityTier.MEDIUM
                    SignalQualityTier.MEDIUM -> SignalQualityTier.WEAK
                    else -> current
                }
            } else {
                break
            }
        }
        return current
    }

    fun bubbleColorForRssi(
        rssiDbm: Int?,
        state: SessionConnectionState,
        previousTier: SignalQualityTier? = null,
    ): BubbleSignalColor = when (classifySignalTier(rssiDbm, state, previousTier)) {
        SignalQualityTier.VERY_CLOSE,
        SignalQualityTier.GOOD,
        -> BubbleSignalColor.GREEN
        SignalQualityTier.MEDIUM -> BubbleSignalColor.YELLOW
        SignalQualityTier.WEAK,
        SignalQualityTier.DISCONNECTED,
        -> BubbleSignalColor.RED
    }

    /**
     * Formats the persistent notification using ONLY signal strength/quality and rates.
     * Network names (SSID) are intentionally omitted for privacy and notification clarity.
     */
    fun formatConnectedNotification(
        rssiDbm: Int?,
        state: SessionConnectionState,
        liveTxMbps: Double,
        liveRxMbps: Double,
        vpnActive: Boolean,
        lastDropReason: String? = null,
        previousTier: SignalQualityTier? = null,
    ): Pair<String, String> {
        val tier = classifySignalTier(rssiDbm, state, previousTier)
        val dbmText = rssiDbm?.let { "$it dBm" } ?: "-- dBm"
        val title = "${tier.label} ($dbmText)"
        val ratePart = String.format(
            Locale.US,
            "↓ %.1f / ↑ %.1f Mbps",
            liveRxMbps.coerceAtLeast(0.0),
            liveTxMbps.coerceAtLeast(0.0),
        )
        val vpnPart = if (vpnActive) "VPN Active" else "Session Active"
        val dropSuffix = lastDropReason?.takeIf { it.isNotBlank() }?.let { " · Drop: $it" }.orEmpty()
        val text = "$vpnPart · $ratePart$dropSuffix"
        return title to text
    }

    fun signalBarsForRssi(
        rssiDbm: Int?,
        state: SessionConnectionState,
        previousTier: SignalQualityTier? = null,
    ): Int = classifySignalTier(rssiDbm, state, previousTier).bars
}

/**
 * SharedPreferences storage for background persistence settings and sticky-service restart metadata.
 * Passphrases are NEVER stored here; they are kept exclusively in AndroidKeyStore via [PassphraseKeystore].
 */
object BackgroundPersistencePrefs {

    private const val PREFS_NAME = "mt7601u_background_prefs"
    private const val KEY_KEEP_RUNNING_IN_BACKGROUND = "keep_running_in_background"
    private const val KEY_FLOATING_BUBBLE_ENABLED = "floating_signal_bubble_enabled"
    private const val KEY_FLOATING_BUBBLE_SIZE_DP = "floating_signal_bubble_size_dp"
    private const val KEY_FLOATING_BUBBLE_STYLE = "floating_signal_bubble_style"
    private const val KEY_FLOATING_BUBBLE_VISIBILITY_MODE = "floating_signal_bubble_visibility_mode"
    private const val KEY_FLOATING_BUBBLE_SHOW_SPEED = "floating_signal_bubble_show_speed"
    private const val KEY_FLOATING_BUBBLE_SPEED_MODE = "floating_signal_bubble_speed_mode"
    private const val KEY_FLOATING_BUBBLE_SPEED_TEXT_SIZE = "floating_signal_bubble_speed_text_size"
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

    fun isFloatingBubbleEnabled(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_FLOATING_BUBBLE_ENABLED, false)
    }

    fun setFloatingBubbleEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_FLOATING_BUBBLE_ENABLED, enabled)
            .apply()
    }

    fun getFloatingBubbleSizeDp(context: Context): Int {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getInt(KEY_FLOATING_BUBBLE_SIZE_DP, FloatingBubblePolicy.DEFAULT_SIZE_DP)
        return FloatingBubblePolicy.clampSizeDp(raw)
    }

    fun setFloatingBubbleSizeDp(context: Context, sizeDp: Int) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_FLOATING_BUBBLE_SIZE_DP, FloatingBubblePolicy.clampSizeDp(sizeDp))
            .apply()
    }

    fun getFloatingBubbleStyle(context: Context): FloatingBubbleStyle {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return FloatingBubbleStyle.fromId(prefs.getString(KEY_FLOATING_BUBBLE_STYLE, null))
    }

    fun setFloatingBubbleStyle(context: Context, style: FloatingBubbleStyle) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_FLOATING_BUBBLE_STYLE, style.id)
            .apply()
    }

    fun getFloatingBubbleVisibilityMode(context: Context): FloatingBubbleVisibilityMode {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return FloatingBubbleVisibilityMode.fromId(
            prefs.getString(KEY_FLOATING_BUBBLE_VISIBILITY_MODE, null),
        )
    }

    fun setFloatingBubbleVisibilityMode(context: Context, mode: FloatingBubbleVisibilityMode) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_FLOATING_BUBBLE_VISIBILITY_MODE, mode.id)
            .apply()
    }

    fun isFloatingBubbleShowSpeed(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_FLOATING_BUBBLE_SHOW_SPEED, true)

    fun setFloatingBubbleShowSpeed(context: Context, show: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_FLOATING_BUBBLE_SHOW_SPEED, show)
            .apply()
    }

    fun getFloatingBubbleSpeedMode(context: Context): FloatingBubbleSpeedMode {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return FloatingBubbleSpeedMode.fromId(prefs.getString(KEY_FLOATING_BUBBLE_SPEED_MODE, null))
    }

    fun setFloatingBubbleSpeedMode(context: Context, mode: FloatingBubbleSpeedMode) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_FLOATING_BUBBLE_SPEED_MODE, mode.id)
            .apply()
    }

    fun getFloatingBubbleSpeedTextSize(context: Context): FloatingBubbleSpeedTextSize {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return FloatingBubbleSpeedTextSize.fromId(prefs.getString(KEY_FLOATING_BUBBLE_SPEED_TEXT_SIZE, null))
    }

    fun setFloatingBubbleSpeedTextSize(context: Context, size: FloatingBubbleSpeedTextSize) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_FLOATING_BUBBLE_SPEED_TEXT_SIZE, size.id)
            .apply()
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
