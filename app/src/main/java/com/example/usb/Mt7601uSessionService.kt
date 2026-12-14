package com.example.usb

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Coordinates Step 17a persistent foreground session lifecycle between UsbSwitcherViewModel
 * and Mt7601uSessionService. Keeps sensitive passphrase/key buffers strictly in memory.
 */
object Mt7601uSessionController {

    data class PendingLaunchConfig(
        val device: UsbDevice,
        val eepromBytes: ByteArray?,
        val targetSsid: String,
        val passphraseChars: CharArray,
        val log: (LogLevel, String, String?) -> Unit,
        val fullLog: (LogLevel, String, String?) -> Unit,
        val onMacRestoreCriticalError: (String) -> Unit,
    ) {
        fun zeroPassphrase() {
            passphraseChars.fill('\u0000')
        }
    }

    private val _snapshot = MutableStateFlow(Mt7601uSessionSnapshot())
    val snapshot: StateFlow<Mt7601uSessionSnapshot> = _snapshot.asStateFlow()

    private val _lastResult = MutableStateFlow<Mt7601uSessionResult?>(null)
    val lastResult: StateFlow<Mt7601uSessionResult?> = _lastResult.asStateFlow()

    @Volatile
    private var pendingConfig: PendingLaunchConfig? = null
    @Volatile
    private var activeEngine: Mt7601uSessionEngine? = null
    @Volatile
    private var lastVpnTelemetry: Mt7601uSessionEngine.VpnSessionTelemetry? = null
    @Volatile
    private var pendingResultWaiter: kotlinx.coroutines.CompletableDeferred<Mt7601uSessionResult>? = null

    fun isActive(): Boolean {
        val st = _snapshot.value.state
        return st != SessionConnectionState.IDLE
    }

    fun isDataPathReady(): Boolean = activeEngine?.isDataPathReady() == true

    fun currentVpnLinkInfo(): Mt7601uSessionEngine.VpnSessionLinkInfo? =
        activeEngine?.currentVpnLinkInfo()

    fun currentVpnTelemetry(): Mt7601uSessionEngine.VpnSessionTelemetry? =
        activeEngine?.currentVpnTelemetry() ?: lastVpnTelemetry

    fun setVpnBridgeListener(listener: Mt7601uSessionEngine.VpnBridgeListener?) {
        activeEngine?.setVpnBridgeListener(listener)
    }

    fun setVpnHardCapDeadline(deadlineMs: Long?) {
        activeEngine?.setVpnHardCapDeadline(deadlineMs)
    }

    fun transmitProtectedVpnMpdu(mpdu: ByteArray): Boolean =
        activeEngine?.transmitProtectedVpnMpdu(mpdu) ?: false

    fun sendVpnArpProbe(targetIpBytes: ByteArray): Boolean =
        activeEngine?.sendVpnArpProbe(targetIpBytes) ?: false

    suspend fun requestDisconnectAndAwaitResult(
        context: Context,
        reason: String,
        timeoutMs: Long = 8_000L,
    ): Mt7601uSessionResult? {
        if (activeEngine == null && _snapshot.value.state == SessionConnectionState.IDLE) {
            return _lastResult.value
        }
        val deferred = kotlinx.coroutines.CompletableDeferred<Mt7601uSessionResult>()
        pendingResultWaiter = deferred
        requestDisconnect(context, reason, detached = false)
        val res = kotlinx.coroutines.withTimeoutOrNull(timeoutMs) { deferred.await() }
        if (pendingResultWaiter === deferred) {
            pendingResultWaiter = null
        }
        return res ?: _lastResult.value
    }

    fun startSession(context: Context, config: PendingLaunchConfig) {
        pendingConfig?.zeroPassphrase()
        pendingConfig = config
        lastVpnTelemetry = null
        _snapshot.value = Mt7601uSessionSnapshot(
            state = SessionConnectionState.CONNECTING,
            statusText = "Starting foreground session...",
            ssid = config.targetSsid.trim(),
        )
        val intent = Intent(context, Mt7601uSessionService::class.java).apply {
            action = Mt7601uSessionService.ACTION_START
        }
        ContextCompat.startForegroundService(context, intent)
    }

    fun requestDisconnect(context: Context, reason: String = "User Disconnect", detached: Boolean = false) {
        val engine = activeEngine
        if (engine != null) {
            _snapshot.value = _snapshot.value.copy(
                state = SessionConnectionState.DISCONNECTING,
                statusText = "Disconnecting ($reason)...",
            )
            engine.requestDisconnect(reason, detached)
        } else {
            pendingConfig?.zeroPassphrase()
            pendingConfig = null
            _snapshot.value = _snapshot.value.copy(
                state = SessionConnectionState.IDLE,
                statusText = "Idle",
            )
            val intent = Intent(context, Mt7601uSessionService::class.java).apply {
                action = Mt7601uSessionService.ACTION_DISCONNECT
            }
            runCatching { context.stopService(intent) }
        }
    }

    internal fun consumePendingConfig(): PendingLaunchConfig? {
        val cfg = pendingConfig
        pendingConfig = null
        return cfg
    }

    internal fun attachEngine(engine: Mt7601uSessionEngine?) {
        if (engine == null) {
            activeEngine?.let { lastVpnTelemetry = it.currentVpnTelemetry() }
        } else {
            lastVpnTelemetry = null
        }
        activeEngine = engine
    }

    internal fun updateSnapshot(snap: Mt7601uSessionSnapshot) {
        _snapshot.value = snap
    }

    internal fun publishResult(result: Mt7601uSessionResult) {
        activeEngine?.let { lastVpnTelemetry = it.currentVpnTelemetry() }
        _lastResult.value = result
        pendingResultWaiter?.complete(result)
    }

    fun clearResult() {
        _lastResult.value = null
    }
}

class Mt7601uSessionService : Service() {

    companion object {
        const val ACTION_START = "com.example.usb.ACTION_START_MT7601U_SESSION"
        const val ACTION_DISCONNECT = "com.example.usb.ACTION_DISCONNECT_MT7601U_SESSION"
        private const val CHANNEL_ID = "mt7601u_session_channel"
        private const val NOTIFICATION_ID = 1701
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var sessionJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DISCONNECT -> {
                Mt7601uSessionController.requestDisconnect(this, "Notification Disconnect")
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val notification = buildNotification("Connecting MT7601U session...")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(
                        NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
                    )
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }
                launchSessionIfIdle()
            }
        }
        return START_NOT_STICKY
    }

    private fun launchSessionIfIdle() {
        if (sessionJob?.isActive == true) return
        val cfg = Mt7601uSessionController.consumePendingConfig() ?: run {
            stopSelfCleanly()
            return
        }
        val usbManager = getSystemService(Context.USB_SERVICE) as? UsbManager ?: run {
            cfg.zeroPassphrase()
            stopSelfCleanly()
            return
        }

        val engine = Mt7601uSessionEngine(
            manager = usbManager,
            device = cfg.device,
            eepromBytes = cfg.eepromBytes,
            targetSsid = cfg.targetSsid,
            passphraseChars = cfg.passphraseChars,
            log = cfg.log,
            fullLog = cfg.fullLog,
            onSnapshot = { snap ->
                Mt7601uSessionController.updateSnapshot(snap)
                updateNotification(snap.statusText)
            },
            onMacRestoreCriticalError = cfg.onMacRestoreCriticalError,
        )
        cfg.zeroPassphrase()
        Mt7601uSessionController.attachEngine(engine)

        sessionJob = serviceScope.launch {
            try {
                val result = engine.run()
                Mt7601uSessionController.publishResult(result)
            } finally {
                Mt7601uSessionController.attachEngine(null)
                stopSelfCleanly()
            }
        }
    }

    private fun stopSelfCleanly() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val ch = NotificationChannel(
                    CHANNEL_ID,
                    "MT7601U Persistent Session",
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = "Keeps the MT7601U USB Wi-Fi connection alive."
                }
                nm.createNotificationChannel(ch)
            }
        }
    }

    private fun updateNotification(contentText: String) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.notify(NOTIFICATION_ID, buildNotification(contentText))
    }

    private fun buildNotification(contentText: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val disconnectIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, Mt7601uSessionService::class.java).apply { action = ACTION_DISCONNECT },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("MT7601U Session (Step 17a)")
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(0, "Disconnect", disconnectIntent)
            .build()
    }

    override fun onDestroy() {
        Mt7601uSessionController.requestDisconnect(this, "Service Destroyed")
        serviceScope.cancel()
        super.onDestroy()
    }
}
