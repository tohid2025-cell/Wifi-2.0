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
        val exitOnDropForSupervisor: Boolean = false,
    ) {
        fun zeroPassphrase() {
            passphraseChars.fill('\u0000')
        }
    }

    data class NotificationStatus(
        val title: String,
        val text: String,
        val ongoing: Boolean = true,
    )

    private val _snapshot = MutableStateFlow(Mt7601uSessionSnapshot())
    val snapshot: StateFlow<Mt7601uSessionSnapshot> = _snapshot.asStateFlow()

    private val _lastResult = MutableStateFlow<Mt7601uSessionResult?>(null)
    val lastResult: StateFlow<Mt7601uSessionResult?> = _lastResult.asStateFlow()

    private val _notificationState = MutableStateFlow<NotificationStatus?>(null)
    val notificationState: StateFlow<NotificationStatus?> = _notificationState.asStateFlow()

    private val _manualStopSignal = MutableStateFlow(0L)
    val manualStopSignal: StateFlow<Long> = _manualStopSignal.asStateFlow()

    private val _lastDropReason = MutableStateFlow<String?>(null)
    val lastDropReason: StateFlow<String?> = _lastDropReason.asStateFlow()

    @Volatile
    private var pendingConfig: PendingLaunchConfig? = null
    @Volatile
    private var activeEngine: Mt7601uSessionEngine? = null
    @Volatile
    private var lastVpnTelemetry: Mt7601uSessionEngine.VpnSessionTelemetry? = null
    @Volatile
    private var pendingResultWaiter: kotlinx.coroutines.CompletableDeferred<Mt7601uSessionResult>? = null
    @Volatile
    private var supervisorHoldForeground: Boolean = false
    @Volatile
    private var serviceRunning: Boolean = false

    fun isActive(): Boolean {
        val st = _snapshot.value.state
        return st != SessionConnectionState.IDLE
    }

    fun hasActiveEngine(): Boolean = activeEngine != null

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

    fun setSupervisorHoldForeground(hold: Boolean) {
        supervisorHoldForeground = hold
    }

    fun shouldHoldForeground(): Boolean = supervisorHoldForeground

    fun updateSupervisorNotification(title: String, text: String, ongoing: Boolean = true) {
        _notificationState.value = NotificationStatus(title = title, text = text, ongoing = ongoing)
    }

    fun releaseSupervisorForeground(
        context: Context,
        removeNotification: Boolean,
        finalTitle: String? = null,
        finalText: String? = null,
    ) {
        supervisorHoldForeground = false
        if (removeNotification) {
            _notificationState.value = null
        } else if (!finalTitle.isNullOrBlank()) {
            _notificationState.value = NotificationStatus(
                title = finalTitle,
                text = finalText.orEmpty(),
                ongoing = false,
            )
        }
        if (serviceRunning) {
            val intent = Intent(context, Mt7601uSessionService::class.java).apply {
                action = Mt7601uSessionService.ACTION_STOP_SUPERVISOR
                putExtra(Mt7601uSessionService.EXTRA_REMOVE_NOTIFICATION, removeNotification)
                putExtra(Mt7601uSessionService.EXTRA_FINAL_TITLE, finalTitle)
                putExtra(Mt7601uSessionService.EXTRA_FINAL_TEXT, finalText)
            }
            runCatching { context.startService(intent) }
        } else if (!removeNotification && !finalTitle.isNullOrBlank()) {
            Mt7601uSessionService.postStandaloneFinalNotification(context, finalTitle, finalText.orEmpty())
        }
    }

    internal fun setServiceRunning(running: Boolean) {
        serviceRunning = running
    }

    internal fun notifyManualDisconnectRequested() {
        _manualStopSignal.value = _manualStopSignal.value + 1L
    }

    suspend fun requestDisconnectAndAwaitResult(
        context: Context,
        reason: String,
        timeoutMs: Long = 8_000L,
        detached: Boolean = false,
    ): Mt7601uSessionResult? {
        if (activeEngine == null && _snapshot.value.state == SessionConnectionState.IDLE) {
            return _lastResult.value
        }
        val deferred = kotlinx.coroutines.CompletableDeferred<Mt7601uSessionResult>()
        pendingResultWaiter = deferred
        requestDisconnect(context, reason, detached = detached)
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
        _lastDropReason.value = null
        val cleanSsid = config.targetSsid.trim().ifBlank { "Wi-Fi" }
        _snapshot.value = Mt7601uSessionSnapshot(
            state = SessionConnectionState.CONNECTING,
            statusText = "Starting foreground session...",
            ssid = cleanSsid,
        )
        if (_notificationState.value == null || !supervisorHoldForeground) {
            _notificationState.value = NotificationStatus(
                title = "Wi-Fi Connecting ($cleanSsid)",
                text = "Starting foreground session...",
                ongoing = true,
            )
        }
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
            if (!supervisorHoldForeground) {
                val intent = Intent(context, Mt7601uSessionService::class.java).apply {
                    action = Mt7601uSessionService.ACTION_DISCONNECT
                }
                runCatching { context.stopService(intent) }
            }
        }
    }

    internal fun hasPendingConfig(): Boolean = pendingConfig != null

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
        _lastDropReason.value = result.dropReason
        _lastResult.value = result
        val waiter = pendingResultWaiter
        pendingResultWaiter = null
        waiter?.complete(result)
    }

    fun clearResult() {
        _lastResult.value = null
    }
}

class Mt7601uSessionService : Service() {

    companion object {
        const val ACTION_START = "com.example.usb.ACTION_START_MT7601U_SESSION"
        const val ACTION_DISCONNECT = "com.example.usb.ACTION_DISCONNECT_MT7601U_SESSION"
        const val ACTION_STOP_SUPERVISOR = "com.example.usb.ACTION_STOP_MT7601U_SUPERVISOR"
        const val EXTRA_REMOVE_NOTIFICATION = "extra_remove_notification"
        const val EXTRA_FINAL_TITLE = "extra_final_title"
        const val EXTRA_FINAL_TEXT = "extra_final_text"
        private const val CHANNEL_ID = "mt7601u_session_channel"
        private const val NOTIFICATION_ID = 1701

        internal fun ensureNotificationChannel(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val nm = context.getSystemService(NotificationManager::class.java) ?: return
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

        internal fun postStandaloneFinalNotification(context: Context, title: String, text: String) {
            ensureNotificationChannel(context)
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            val openIntent = PendingIntent.getActivity(
                context,
                0,
                Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val notif = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setOngoing(false)
                .setOnlyAlertOnce(true)
                .setContentIntent(openIntent)
                .build()
            runCatching { nm.notify(NOTIFICATION_ID, notif) }
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var sessionJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Mt7601uSessionController.setServiceRunning(true)
        ensureNotificationChannel(this)
        serviceScope.launch {
            Mt7601uSessionController.notificationState.collect { status ->
                if (status != null) {
                    updateNotification(status.title, status.text, status.ongoing)
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DISCONNECT -> {
                Mt7601uSessionController.notifyManualDisconnectRequested()
                Mt7601uSessionController.setSupervisorHoldForeground(false)
                Mt7601uSessionController.requestDisconnect(this, "Notification Disconnect")
                if (!Mt7601uSessionController.hasActiveEngine()) {
                    stopSelfCleanly(removeNotification = true)
                }
                return START_NOT_STICKY
            }
            ACTION_STOP_SUPERVISOR -> {
                val remove = intent.getBooleanExtra(EXTRA_REMOVE_NOTIFICATION, true)
                val finalTitle = intent.getStringExtra(EXTRA_FINAL_TITLE)
                val finalText = intent.getStringExtra(EXTRA_FINAL_TEXT)
                if (!Mt7601uSessionController.hasActiveEngine()) {
                    if (!remove && !finalTitle.isNullOrBlank()) {
                        updateNotification(finalTitle, finalText.orEmpty(), ongoing = false)
                    }
                    stopSelfCleanly(removeNotification = remove)
                }
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val initial = Mt7601uSessionController.notificationState.value
                val notification = buildNotification(
                    title = initial?.title ?: "MT7601U Session (Step 17a)",
                    contentText = initial?.text ?: "Connecting MT7601U session...",
                    ongoing = initial?.ongoing ?: true,
                )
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
        val currentJob = sessionJob
        if (currentJob?.isActive == true) {
            if (Mt7601uSessionController.hasActiveEngine()) return
            // Previous session exited engine.run() and is finishing its finally block; join then launch.
            serviceScope.launch {
                runCatching { currentJob.join() }
                if (Mt7601uSessionController.hasPendingConfig()) {
                    startPendingEngineInternal()
                }
            }
            return
        }
        startPendingEngineInternal()
    }

    private fun startPendingEngineInternal() {
        if (sessionJob?.isActive == true) return
        val cfg = Mt7601uSessionController.consumePendingConfig() ?: run {
            if (!Mt7601uSessionController.shouldHoldForeground()) {
                stopSelfCleanly(removeNotification = true)
            }
            return
        }
        val usbManager = getSystemService(Context.USB_SERVICE) as? UsbManager ?: run {
            cfg.zeroPassphrase()
            if (!Mt7601uSessionController.shouldHoldForeground()) {
                stopSelfCleanly(removeNotification = true)
            }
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
                if (!cfg.exitOnDropForSupervisor && !Mt7601uSessionController.shouldHoldForeground()) {
                    updateNotification("MT7601U Session (Step 17a)", snap.statusText, ongoing = true)
                }
            },
            onMacRestoreCriticalError = cfg.onMacRestoreCriticalError,
            exitOnDropForSupervisor = cfg.exitOnDropForSupervisor,
        )
        cfg.zeroPassphrase()
        Mt7601uSessionController.attachEngine(engine)

        sessionJob = serviceScope.launch {
            var result: Mt7601uSessionResult? = null
            try {
                result = engine.run()
            } finally {
                Mt7601uSessionController.attachEngine(null)
                if (result != null) {
                    Mt7601uSessionController.publishResult(result)
                }
                if (!Mt7601uSessionController.shouldHoldForeground() &&
                    !Mt7601uSessionController.hasPendingConfig()
                ) {
                    stopSelfCleanly(removeNotification = true)
                }
            }
        }
    }

    private fun stopSelfCleanly(removeNotification: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(if (removeNotification) STOP_FOREGROUND_REMOVE else STOP_FOREGROUND_DETACH)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(removeNotification)
        }
        stopSelf()
    }

    private fun updateNotification(title: String, contentText: String, ongoing: Boolean) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        runCatching { nm.notify(NOTIFICATION_ID, buildNotification(title, contentText, ongoing)) }
    }

    private fun buildNotification(title: String, contentText: String, ongoing: Boolean): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(contentText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(contentText))
            .setOngoing(ongoing)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
        if (ongoing) {
            val disconnectIntent = PendingIntent.getService(
                this,
                1,
                Intent(this, Mt7601uSessionService::class.java).apply { action = ACTION_DISCONNECT },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(0, "Disconnect", disconnectIntent)
        }
        return builder.build()
    }

    override fun onDestroy() {
        Mt7601uSessionController.setServiceRunning(false)
        Mt7601uSessionController.setSupervisorHoldForeground(false)
        Mt7601uSessionController.requestDisconnect(this, "Service Destroyed")
        serviceScope.cancel()
        super.onDestroy()
    }
}
