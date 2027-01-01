package com.example.usb

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.VpnService
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import com.example.MainActivity
import com.example.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Coordinates Step 17a persistent foreground session lifecycle between UsbSwitcherViewModel
 * and Mt7601uSessionService. Keeps sensitive passphrase/key buffers strictly in memory
 * (or encrypted inside AndroidKeyStore when persisted for sticky restore).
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
        val wantVpnOnRestore: Boolean = false,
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
    @Volatile
    private var uiSupervisorAlive: Boolean = false
    @Volatile
    private var manualStopOrUnplugRequested: Boolean = false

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

    suspend fun runDiagnosticsPing(
        targetIpBytes: ByteArray,
        count: Int = 5,
    ): Mt7601uSessionEngine.DiagnosticsPingProbeResult? =
        activeEngine?.runDiagnosticsPing(targetIpBytes, count)

    suspend fun runDiagnosticsDnsLookup(
        domain: String = Mt7601uSessionFrames.DEFAULT_DNS_QUERY_DOMAIN,
    ): Pair<Boolean, String>? =
        activeEngine?.runDiagnosticsDnsLookup(domain)

    fun setUiSupervisorAlive(alive: Boolean) {
        uiSupervisorAlive = alive
    }

    fun isUiSupervisorAlive(): Boolean = uiSupervisorAlive

    fun markManualStopOrUnplug() {
        manualStopOrUnplugRequested = true
    }

    fun isManualStopOrUnplugRequested(): Boolean = manualStopOrUnplugRequested

    fun resetManualStopOrUnplug() {
        manualStopOrUnplugRequested = false
    }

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
        manualStopOrUnplugRequested = true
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
        manualStopOrUnplugRequested = false
        lastVpnTelemetry = null
        _lastDropReason.value = null
        val cleanSsid = config.targetSsid.trim().ifBlank { "Wi-Fi" }
        val isOpen = config.passphraseChars.isEmpty()
        if (BackgroundPersistencePrefs.isKeepRunningInBackground(context)) {
            BackgroundPersistencePrefs.saveActiveSessionState(
                context = context,
                ssid = cleanSsid,
                vpnWasActive = config.wantVpnOnRestore,
                isOpenNetwork = isOpen,
            )
            if (isOpen) {
                PassphraseKeystore.clearStickyRestorePassphrase(context)
            } else {
                PassphraseKeystore.saveStickyRestorePassphrase(context, cleanSsid, config.passphraseChars)
            }
        } else {
            BackgroundPersistencePrefs.clearActiveSessionState(context)
            PassphraseKeystore.clearStickyRestorePassphrase(context)
        }
        _snapshot.value = Mt7601uSessionSnapshot(
            state = SessionConnectionState.CONNECTING,
            statusText = "Starting foreground session...",
            ssid = cleanSsid,
        )
        if (_notificationState.value == null || !supervisorHoldForeground) {
            _notificationState.value = NotificationStatus(
                title = BackgroundPersistencePolicy.NOTIFICATION_CHANNEL_NAME,
                text = "Starting USB Wi-Fi session...",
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
        const val ACTION_REFRESH_BUBBLE = "com.example.usb.ACTION_REFRESH_SIGNAL_BUBBLE"
        const val EXTRA_REMOVE_NOTIFICATION = "extra_remove_notification"
        const val EXTRA_FINAL_TITLE = "extra_final_title"
        const val EXTRA_FINAL_TEXT = "extra_final_text"
        private const val CHANNEL_ID = BackgroundPersistencePolicy.NOTIFICATION_CHANNEL_ID
        private const val NOTIFICATION_ID = 1701
        private const val WAKE_LOCK_TAG = "UsbSwitcher:Mt7601uSessionWakeLock"
        private const val WIFI_LOCK_TAG = "UsbSwitcher:Mt7601uSessionWifiLock"

        internal fun ensureNotificationChannel(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val nm = context.getSystemService(NotificationManager::class.java) ?: return
                runCatching { nm.deleteNotificationChannel(BackgroundPersistencePolicy.LEGACY_NOTIFICATION_CHANNEL_ID) }
                val existing = nm.getNotificationChannel(CHANNEL_ID)
                if (existing == null || existing.name != BackgroundPersistencePolicy.NOTIFICATION_CHANNEL_NAME) {
                    val ch = NotificationChannel(
                        CHANNEL_ID,
                        BackgroundPersistencePolicy.NOTIFICATION_CHANNEL_NAME,
                        NotificationManager.IMPORTANCE_LOW,
                    ).apply {
                        description = "Keeps the MT7601U USB Wi-Fi connection alive in the background."
                    }
                    nm.createNotificationChannel(ch)
                }
            }
        }

        internal fun signalIconRes(signalBars: Int): Int = when (signalBars) {
            1 -> R.drawable.ic_wifi_signal_1
            2 -> R.drawable.ic_wifi_signal_2
            3 -> R.drawable.ic_wifi_signal_3
            4 -> R.drawable.ic_wifi_signal_4
            else -> R.drawable.ic_wifi_signal_disconnected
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
                .setSmallIcon(R.drawable.ic_wifi_signal_disconnected)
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
    private var stickyRestoreJob: Job? = null

    private val lockGuard = Any()
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    @Volatile
    private var lastPostedNotificationKey: String? = null
    @Volatile
    private var lastNotificationRefreshMs: Long = 0L
    @Volatile
    private var lastSignalTier: BackgroundPersistencePolicy.SignalQualityTier? = null
    @Volatile
    private var lastNotificationDbm: Int? = null
    @Volatile
    private var lastNotificationTitle: String? = null

    private val usbDetachReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != UsbManager.ACTION_USB_DEVICE_DETACHED) return
            val dev = IntentCompat.getParcelableExtra(
                intent,
                UsbManager.EXTRA_DEVICE,
                UsbDevice::class.java,
            ) ?: return
            val isWifiDetached = dev.vendorId == UsbTargetConstants.TARGET_VID &&
                dev.productId == UsbTargetConstants.TARGET_WIFI_PID
            if (!isWifiDetached) return

            releaseConnectionLocks()

            // When UI supervisor is gone (app swiped away), stop VPN & session cleanly on USB unplug.
            if (!Mt7601uSessionController.isUiSupervisorAlive()) {
                Mt7601uSessionController.markManualStopOrUnplug()
                stickyRestoreJob?.cancel()
                stickyRestoreJob = null
                BackgroundPersistencePrefs.clearActiveSessionState(this@Mt7601uSessionService)
                PassphraseKeystore.clearStickyRestorePassphrase(this@Mt7601uSessionService)
                Mt7601uSessionController.setSupervisorHoldForeground(false)
                if (Mt7601uVpnController.isActive()) {
                    Mt7601uVpnController.stopVpn(this@Mt7601uSessionService, "USB Detached")
                }
                if (Mt7601uSessionController.hasActiveEngine() || Mt7601uSessionController.isActive()) {
                    Mt7601uSessionController.requestDisconnect(
                        context = this@Mt7601uSessionService,
                        reason = "USB Detached",
                        detached = true,
                    )
                }
                if (!Mt7601uSessionController.hasActiveEngine() && !Mt7601uVpnController.isActive()) {
                    stopSelfCleanly(removeNotification = true)
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Mt7601uSessionController.setServiceRunning(true)
        ensureNotificationChannel(this)
        ContextCompat.registerReceiver(
            this,
            usbDetachReceiver,
            IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED),
            ContextCompat.RECEIVER_EXPORTED,
        )

        serviceScope.launch {
            Mt7601uSessionController.snapshot.collect { snap ->
                if (BackgroundPersistencePolicy.shouldAcquireConnectionLocks(snap.state)) {
                    acquireConnectionLocks()
                    refreshConnectedNotificationFromControllers(force = true)
                } else {
                    releaseConnectionLocks()
                    refreshFloatingBubbleFromControllers()
                }
            }
        }

        serviceScope.launch {
            Mt7601uVpnController.snapshot.collect {
                refreshFloatingBubbleFromControllers()
            }
        }

        serviceScope.launch {
            Mt7601uSessionController.notificationState.collect { status ->
                if (status != null &&
                    Mt7601uSessionController.snapshot.value.state != SessionConnectionState.CONNECTED
                ) {
                    updateNotification(status.title, status.text, status.ongoing)
                }
            }
        }

        // Keep live signal & rate notification updated ~every 2.5s without flicker.
        serviceScope.launch {
            while (isActive) {
                val snap = Mt7601uSessionController.snapshot.value
                if (snap.state == SessionConnectionState.CONNECTED) {
                    refreshConnectedNotificationFromControllers(force = false)
                } else {
                    refreshFloatingBubbleFromControllers()
                }
                delay(2_500L)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val keepInBg = BackgroundPersistencePrefs.isKeepRunningInBackground(this)
        val stickyMode = if (BackgroundPersistencePolicy.shouldUseStickyStart(keepInBg)) {
            START_STICKY
        } else {
            START_NOT_STICKY
        }

        if (intent == null) {
            promoteToForeground(
                title = BackgroundPersistencePolicy.NOTIFICATION_CHANNEL_NAME,
                text = "Restoring background Wi-Fi session...",
                ongoing = true,
            )
            launchStickyRestoreIfEligible()
            return stickyMode
        }

        when (intent.action) {
            ACTION_DISCONNECT -> {
                Mt7601uSessionController.notifyManualDisconnectRequested()
                stickyRestoreJob?.cancel()
                stickyRestoreJob = null
                BackgroundPersistencePrefs.clearActiveSessionState(this)
                PassphraseKeystore.clearStickyRestorePassphrase(this)
                Mt7601uSessionController.setSupervisorHoldForeground(false)
                releaseConnectionLocks()
                if (Mt7601uVpnController.isActive()) {
                    Mt7601uVpnController.stopVpn(this, "Notification Stop")
                }
                if (Mt7601uSessionController.hasActiveEngine() || Mt7601uSessionController.isActive()) {
                    Mt7601uSessionController.requestDisconnect(this, "Notification Disconnect")
                }
                if (!Mt7601uSessionController.hasActiveEngine() && !Mt7601uVpnController.isActive()) {
                    stopSelfCleanly(removeNotification = true)
                }
                return START_NOT_STICKY
            }
            ACTION_STOP_SUPERVISOR -> {
                val remove = intent.getBooleanExtra(EXTRA_REMOVE_NOTIFICATION, true)
                val finalTitle = intent.getStringExtra(EXTRA_FINAL_TITLE)
                val finalText = intent.getStringExtra(EXTRA_FINAL_TEXT)
                releaseConnectionLocks()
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
                promoteToForeground(
                    title = initial?.title ?: BackgroundPersistencePolicy.NOTIFICATION_CHANNEL_NAME,
                    text = initial?.text ?: "Connecting Wi-Fi session...",
                    ongoing = initial?.ongoing ?: true,
                )
                launchSessionIfIdle()
                return stickyMode
            }
            ACTION_REFRESH_BUBBLE -> {
                refreshFloatingBubbleFromControllers()
                return stickyMode
            }
        }
        return stickyMode
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Keep service, WakeLock/WifiLock, Wi-Fi session, and VPN alive when user swipes app from Recents.
        super.onTaskRemoved(rootIntent)
    }

    private fun promoteToForeground(title: String, text: String, ongoing: Boolean) {
        val notification = buildNotification(
            title = title,
            contentText = text,
            ongoing = ongoing,
        )
        lastPostedNotificationKey = "$title|$text|$ongoing|0"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun refreshFloatingBubbleFromControllers() {
        val sSnap = Mt7601uSessionController.snapshot.value
        val vSnap = Mt7601uVpnController.snapshot.value
        FloatingSignalBubbleHost.updateFromPrefs(
            context = this,
            sessionState = sSnap.state,
            vpnState = vSnap.state,
            rssiDbm = sSnap.apRssiDbm,
        )
    }

    private fun refreshConnectedNotificationFromControllers(force: Boolean = false) {
        val sSnap = Mt7601uSessionController.snapshot.value
        if (sSnap.state != SessionConnectionState.CONNECTED) {
            lastSignalTier = null
            lastNotificationDbm = null
            lastNotificationTitle = null
            refreshFloatingBubbleFromControllers()
            return
        }
        refreshFloatingBubbleFromControllers()
        val nowMs = System.currentTimeMillis()
        if (!force && nowMs - lastNotificationRefreshMs < 2_000L) {
            return
        }
        val nextTier = BackgroundPersistencePolicy.classifySignalTier(
            rssiDbm = sSnap.apRssiDbm,
            state = sSnap.state,
            previousTier = lastSignalTier,
        )
        val vSnap = Mt7601uVpnController.snapshot.value
        val telemetry = SpeedDebugController.telemetry.value
        val (formattedTitle, text) = BackgroundPersistencePolicy.formatConnectedNotification(
            rssiDbm = sSnap.apRssiDbm,
            state = sSnap.state,
            liveTxMbps = telemetry.txMbps,
            liveRxMbps = telemetry.rxMbps,
            vpnActive = vSnap.state == VpnBridgeState.ACTIVE,
            lastDropReason = Mt7601uSessionController.lastDropReason.value,
            previousTier = lastSignalTier,
        )
        val title = if (
            lastNotificationTitle != null &&
            nextTier == lastSignalTier &&
            sSnap.apRssiDbm == lastNotificationDbm
        ) {
            lastNotificationTitle ?: formattedTitle
        } else {
            formattedTitle
        }
        lastSignalTier = nextTier
        lastNotificationDbm = sSnap.apRssiDbm
        lastNotificationTitle = title
        val signalBars = nextTier.bars
        lastNotificationRefreshMs = nowMs
        updateNotification(title, text, ongoing = true, signalBars = signalBars)
    }

    private fun acquireConnectionLocks() {
        synchronized(lockGuard) {
            runCatching {
                val wl = wakeLock ?: run {
                    val pm = applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
                    pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)?.apply {
                        setReferenceCounted(false)
                    }?.also { wakeLock = it }
                }
                if (wl != null && !wl.isHeld) {
                    wl.acquire()
                }
            }
            runCatching {
                val wfl = wifiLock ?: run {
                    val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                    val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    } else {
                        @Suppress("DEPRECATION")
                        WifiManager.WIFI_MODE_FULL_HIGH_PERF
                    }
                    wm?.createWifiLock(mode, WIFI_LOCK_TAG)?.apply {
                        setReferenceCounted(false)
                    }?.also { wifiLock = it }
                }
                if (wfl != null && !wfl.isHeld) {
                    wfl.acquire()
                }
            }
        }
    }

    private fun releaseConnectionLocks() {
        synchronized(lockGuard) {
            runCatching {
                wakeLock?.let { if (it.isHeld) it.release() }
            }
            wakeLock = null
            runCatching {
                wifiLock?.let { if (it.isHeld) it.release() }
            }
            wifiLock = null
        }
    }

    private fun launchStickyRestoreIfEligible() {
        if (sessionJob?.isActive == true || Mt7601uSessionController.hasPendingConfig() || stickyRestoreJob?.isActive == true) {
            return
        }
        stickyRestoreJob = serviceScope.launch {
            restoreSessionInternal(initialDelayMs = 0L, isLinkRecovery = false)
        }
    }

    private suspend fun restoreSessionInternal(initialDelayMs: Long, isLinkRecovery: Boolean) {
        if (initialDelayMs > 0L) delay(initialDelayMs)
        if (Mt7601uSessionController.isManualStopOrUnplugRequested()) {
            stopSelfCleanly(removeNotification = true)
            return
        }
        val keepInBg = BackgroundPersistencePrefs.isKeepRunningInBackground(this)
        val record = BackgroundPersistencePrefs.loadActiveSessionState(this)
        val usbMgr = getSystemService(Context.USB_SERVICE) as? UsbManager
        val attachedDev = usbMgr?.let {
            Mt7601uRadioBootstrap.findTargetWifiDevice(it)
                ?: Mt7601uRadioBootstrap.findTargetMassStorageDevice(it)
        }
        val hasPerm = attachedDev != null && usbMgr?.hasPermission(attachedDev) == true
        val ssid = record.ssid.orEmpty()
        val passChars = when {
            ssid.isBlank() -> null
            record.isOpenNetwork -> CharArray(0)
            else -> PassphraseKeystore.loadStickyRestorePassphrase(this, ssid)
        }

        if (!BackgroundPersistencePolicy.canAttemptStickyRestore(
                keepRunningInBackground = keepInBg,
                record = record,
                hasUsbHardwareAttached = hasPerm,
                passphraseLength = passChars?.size,
            ) || usbMgr == null || passChars == null
        ) {
            passChars?.fill('\u0000')
            BackgroundPersistencePrefs.clearActiveSessionState(this)
            PassphraseKeystore.clearStickyRestorePassphrase(this)
            stopSelfCleanly(removeNotification = true)
            return
        }

        try {
            val statusTitle = if (isLinkRecovery) "Wi-Fi Reconnecting ($ssid)" else "Wi-Fi Restoring ($ssid)"
            Mt7601uSessionController.setSupervisorHoldForeground(true)
            Mt7601uSessionController.updateSupervisorNotification(
                title = statusTitle,
                text = "Preparing USB Wi-Fi adapter...",
                ongoing = true,
            )
            val ready = Mt7601uRadioBootstrap.ensureAdapterReadyForSession(
                context = this,
                manager = usbMgr,
                onStage = { stage ->
                    Mt7601uSessionController.updateSupervisorNotification(statusTitle, stage, ongoing = true)
                },
                log = { _, _, _ -> },
            ).getOrElse { err ->
                Mt7601uSessionController.updateSupervisorNotification(
                    title = "Wi-Fi Failed ($ssid)",
                    text = err.message ?: "Adapter restore failed",
                    ongoing = false,
                )
                BackgroundPersistencePrefs.clearActiveSessionState(this)
                PassphraseKeystore.clearStickyRestorePassphrase(this)
                Mt7601uSessionController.releaseSupervisorForeground(this, removeNotification = false, "Wi-Fi Failed ($ssid)", err.message)
                return
            }

            if (Mt7601uSessionController.isManualStopOrUnplugRequested()) {
                return
            }

            Mt7601uSessionController.startSession(
                context = this,
                config = Mt7601uSessionController.PendingLaunchConfig(
                    device = ready.device,
                    eepromBytes = ready.eepromBytes,
                    targetSsid = ssid,
                    passphraseChars = passChars.copyOf(),
                    log = { _, _, _ -> },
                    fullLog = { _, _, _ -> },
                    onMacRestoreCriticalError = {
                        BackgroundPersistencePrefs.clearActiveSessionState(this)
                        PassphraseKeystore.clearStickyRestorePassphrase(this)
                    },
                    exitOnDropForSupervisor = false,
                    wantVpnOnRestore = record.vpnWasActive,
                ),
            )

            if (record.vpnWasActive && VpnService.prepare(this) == null) {
                val waitStart = System.currentTimeMillis()
                while (serviceScope.isActive &&
                    !Mt7601uSessionController.isManualStopOrUnplugRequested() &&
                    System.currentTimeMillis() - waitStart < 90_000L
                ) {
                    val snap = Mt7601uSessionController.snapshot.value
                    if (snap.state == SessionConnectionState.CONNECTED &&
                        Mt7601uSessionController.isDataPathReady() &&
                        Mt7601uSessionController.currentVpnLinkInfo() != null
                    ) {
                        if (!Mt7601uVpnController.isActive()) {
                            Mt7601uVpnController.startVpn(
                                context = this,
                                config = Mt7601uVpnController.PendingVpnConfig(
                                    log = { _, _, _ -> },
                                    fullLog = { _, _, _ -> },
                                ),
                            )
                        }
                        break
                    }
                    if (snap.state == SessionConnectionState.IDLE &&
                        !Mt7601uSessionController.hasActiveEngine() &&
                        !Mt7601uSessionController.hasPendingConfig() &&
                        System.currentTimeMillis() - waitStart > 1_500L
                    ) {
                        break
                    }
                    delay(200L)
                }
            }
        } finally {
            passChars.fill('\u0000')
        }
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

        val keepInBg = BackgroundPersistencePrefs.isKeepRunningInBackground(this)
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
                if (snap.state == SessionConnectionState.CONNECTED) {
                    acquireConnectionLocks()
                    refreshConnectedNotificationFromControllers(force = true)
                } else {
                    releaseConnectionLocks()
                    refreshFloatingBubbleFromControllers()
                    if (!cfg.exitOnDropForSupervisor && !Mt7601uSessionController.shouldHoldForeground()) {
                        updateNotification(
                            title = BackgroundPersistencePolicy.NOTIFICATION_CHANNEL_NAME,
                            contentText = snap.statusText,
                            ongoing = true,
                        )
                    }
                }
            },
            onMacRestoreCriticalError = cfg.onMacRestoreCriticalError,
            exitOnDropForSupervisor = cfg.exitOnDropForSupervisor,
            unlimitedBackgroundSession = keepInBg,
        )
        cfg.zeroPassphrase()
        Mt7601uSessionController.attachEngine(engine)

        sessionJob = serviceScope.launch {
            var result: Mt7601uSessionResult? = null
            var handoffToBgRecovery = false
            try {
                result = engine.run()
            } finally {
                releaseConnectionLocks()
                Mt7601uSessionController.attachEngine(null)
                if (result != null) {
                    Mt7601uSessionController.publishResult(result)
                }

                // If Activity/ViewModel was swiped away and link dropped unexpectedly while
                // "Keep running in background" is ON, continue supervising in background!
                val uiAlive = Mt7601uSessionController.isUiSupervisorAlive()
                val manualOrUnplug = Mt7601uSessionController.isManualStopOrUnplugRequested()
                val dropReason = result?.dropReason ?: result?.disconnectedReason
                val usbStillPresent = Mt7601uRadioBootstrap.findTargetWifiDevice(usbManager) != null ||
                    Mt7601uRadioBootstrap.findTargetMassStorageDevice(usbManager) != null
                val canRecoverInBg = !uiAlive &&
                    !manualOrUnplug &&
                    usbStillPresent &&
                    keepInBg &&
                    result != null &&
                    ReconnectBackoffPolicy.shouldAutoReconnectOnDrop(
                        hasConnectedPreviously = true,
                        userRequestedStop = false,
                        deviceDetached = false,
                        hardCapReached = false,
                        macRestoreFailed = !result.macSysCtrlVerifiedZero,
                        dropReason = dropReason,
                        failureReason = result.failureReason,
                    )

                if (canRecoverInBg && !Mt7601uSessionController.hasPendingConfig()) {
                    val savedRecord = BackgroundPersistencePrefs.loadActiveSessionState(this@Mt7601uSessionService)
                    if (savedRecord.pendingRestore) {
                        handoffToBgRecovery = true
                        stickyRestoreJob?.cancel()
                        stickyRestoreJob = serviceScope.launch {
                            restoreSessionInternal(
                                initialDelayMs = ReconnectBackoffPolicy.BACKOFF_DELAYS_MS.first(),
                                isLinkRecovery = true,
                            )
                        }
                    }
                }

                if (!handoffToBgRecovery &&
                    !uiAlive &&
                    !Mt7601uSessionController.hasPendingConfig()
                ) {
                    if (Mt7601uVpnController.isActive()) {
                        Mt7601uVpnController.stopVpn(this@Mt7601uSessionService, dropReason ?: "Session ended")
                    }
                    BackgroundPersistencePrefs.clearActiveSessionState(this@Mt7601uSessionService)
                    PassphraseKeystore.clearStickyRestorePassphrase(this@Mt7601uSessionService)
                    stopSelfCleanly(removeNotification = true)
                } else if (!handoffToBgRecovery &&
                    !Mt7601uSessionController.shouldHoldForeground() &&
                    !Mt7601uSessionController.hasPendingConfig()
                ) {
                    stopSelfCleanly(removeNotification = true)
                }
            }
        }
    }

    private fun stopSelfCleanly(removeNotification: Boolean) {
        releaseConnectionLocks()
        if (BackgroundPersistencePrefs.getFloatingBubbleVisibilityMode(this) != FloatingBubbleVisibilityMode.ALWAYS_ON) {
            FloatingSignalBubbleHost.hide()
        } else {
            refreshFloatingBubbleFromControllers()
        }
        lastPostedNotificationKey = null
        lastSignalTier = null
        lastNotificationDbm = null
        lastNotificationTitle = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(if (removeNotification) STOP_FOREGROUND_REMOVE else STOP_FOREGROUND_DETACH)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(removeNotification)
        }
        stopSelf()
    }

    private fun updateNotification(
        title: String,
        contentText: String,
        ongoing: Boolean,
        signalBars: Int = 0,
    ) {
        val key = "$title|$contentText|$ongoing|$signalBars"
        if (key == lastPostedNotificationKey) return
        lastPostedNotificationKey = key
        val nm = getSystemService(NotificationManager::class.java) ?: return
        runCatching { nm.notify(NOTIFICATION_ID, buildNotification(title, contentText, ongoing, signalBars)) }
    }

    private fun buildNotification(
        title: String,
        contentText: String,
        ongoing: Boolean,
        signalBars: Int = 0,
    ): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(signalIconRes(signalBars))
            .setContentTitle(title)
            .setContentText(contentText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(contentText))
            .setOngoing(ongoing)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(openIntent)
        if (ongoing) {
            val stopIntent = PendingIntent.getService(
                this,
                1,
                Intent(this, Mt7601uSessionService::class.java).apply { action = ACTION_DISCONNECT },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(0, getString(R.string.action_stop_notification), stopIntent)
        }
        return builder.build()
    }

    override fun onDestroy() {
        Mt7601uSessionController.setServiceRunning(false)
        Mt7601uSessionController.setSupervisorHoldForeground(false)
        Mt7601uSessionController.consumePendingConfig()?.zeroPassphrase()
        releaseConnectionLocks()
        if (BackgroundPersistencePrefs.getFloatingBubbleVisibilityMode(this) != FloatingBubbleVisibilityMode.ALWAYS_ON) {
            FloatingSignalBubbleHost.hide()
        } else {
            refreshFloatingBubbleFromControllers()
        }
        runCatching { unregisterReceiver(usbDetachReceiver) }
        stickyRestoreJob?.cancel()
        stickyRestoreJob = null
        Mt7601uSessionController.requestDisconnect(this, "Service Destroyed")
        serviceScope.cancel()
        super.onDestroy()
    }
}
