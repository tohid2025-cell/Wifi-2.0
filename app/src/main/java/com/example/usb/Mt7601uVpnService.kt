package com.example.usb

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport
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
 * Coordinates Step 17b Android VpnService raw IPv4 bridge lifecycle.
 *
 * Security & privacy rule: NEVER log destination IP/MAC addresses, packet payloads, keys, or passphrases.
 * Only packet/byte counters, drop counts, and state transitions are logged.
 */
object Mt7601uVpnController {

    data class PendingVpnConfig(
        val log: (LogLevel, String, String?) -> Unit,
        val fullLog: (LogLevel, String, String?) -> Unit,
    )

    private val _snapshot = MutableStateFlow(Mt7601uVpnSnapshot())
    val snapshot: StateFlow<Mt7601uVpnSnapshot> = _snapshot.asStateFlow()

    private val _lastResult = MutableStateFlow<Mt7601uVpnResult?>(null)
    val lastResult: StateFlow<Mt7601uVpnResult?> = _lastResult.asStateFlow()

    private val _appsSnapshot = MutableStateFlow(AppsTrafficSnapshot())
    val appsSnapshot: StateFlow<AppsTrafficSnapshot> = _appsSnapshot.asStateFlow()

    private val _manualStopSignal = MutableStateFlow(0L)
    val manualStopSignal: StateFlow<Long> = _manualStopSignal.asStateFlow()

    @Volatile
    private var pendingConfig: PendingVpnConfig? = null
    @Volatile
    private var activeService: Mt7601uVpnService? = null
    @Volatile
    private var activeVpnNetwork: android.net.Network? = null

    fun isActive(): Boolean = _snapshot.value.state != VpnBridgeState.IDLE

    fun currentVpnNetwork(): android.net.Network? = activeVpnNetwork

    internal fun updateActiveVpnNetwork(network: android.net.Network?) {
        activeVpnNetwork = network
    }

    internal fun notifyManualStopRequested() {
        _manualStopSignal.value = _manualStopSignal.value + 1L
    }

    fun startVpn(context: Context, config: PendingVpnConfig) {
        pendingConfig = config
        _snapshot.value = Mt7601uVpnSnapshot(
            state = VpnBridgeState.STARTING,
            statusText = "Starting TUN interface...",
        )
        val intent = Intent(context, Mt7601uVpnService::class.java).apply {
            action = Mt7601uVpnService.ACTION_START_VPN
        }
        ContextCompat.startForegroundService(context, intent)
    }

    fun stopVpn(context: Context, reason: String = "User Stop VPN") {
        val svc = activeService
        if (svc != null) {
            _snapshot.value = _snapshot.value.copy(
                state = VpnBridgeState.STOPPING,
                statusText = "Closing TUN & disconnecting 17a...",
            )
            svc.requestStop(reason)
        } else {
            pendingConfig = null
            _snapshot.value = Mt7601uVpnSnapshot(
                state = VpnBridgeState.IDLE,
                statusText = "Idle",
            )
            val intent = Intent(context, Mt7601uVpnService::class.java).apply {
                action = Mt7601uVpnService.ACTION_STOP_VPN
            }
            runCatching { context.stopService(intent) }
        }
    }

    internal fun consumePendingConfig(): PendingVpnConfig? {
        val cfg = pendingConfig
        pendingConfig = null
        return cfg
    }

    internal fun attachService(service: Mt7601uVpnService?) {
        activeService = service
    }

    internal fun updateSnapshot(snap: Mt7601uVpnSnapshot) {
        _snapshot.value = snap
    }

    internal fun publishResult(result: Mt7601uVpnResult) {
        _lastResult.value = result
    }

    internal fun updateAppsSnapshot(snap: AppsTrafficSnapshot) {
        _appsSnapshot.value = snap
    }

    fun refreshAppsSnapshot(context: Context) {
        val svc = activeService
        if (svc != null) {
            svc.publishAppsSnapshotNow()
        } else {
            _appsSnapshot.value = AndroidAppTrafficMonitor.buildOfflineSnapshot(context)
        }
    }

    fun toggleAppBlocked(
        context: Context,
        packageName: String,
        uid: Int?,
        blocked: Boolean,
    ): Boolean {
        val changed = BlockedAppsStore.setBlocked(context, packageName, uid, blocked)
        refreshAppsSnapshot(context)
        return changed
    }

    fun unblockAllApps(context: Context) {
        BlockedAppsStore.unblockAll(context)
        refreshAppsSnapshot(context)
    }

    fun clearResult() {
        _lastResult.value = null
    }
}

class Mt7601uVpnService : VpnService() {

    companion object {
        const val ACTION_START_VPN = "com.example.usb.ACTION_START_MT7601U_VPN"
        const val ACTION_STOP_VPN = "com.example.usb.ACTION_STOP_MT7601U_VPN"
        const val VPN_HARD_CAP_MS = 600_000L // 10-minute hard cap
        private const val TX_QUEUE_CAPACITY = 512
        private const val RX_TO_TUN_QUEUE_CAPACITY = 384
        private const val CHANNEL_ID = "mt7601u_vpn_channel"
        private const val NOTIFICATION_ID = 1702
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var lifecycleJob: Job? = null

    private val stopRequested = AtomicBoolean(false)
    @Volatile
    private var stopReason = "User Stop VPN"

    @Volatile
    private var tunPfd: ParcelFileDescriptor? = null
    @Volatile
    private var tunOutStream: FileOutputStream? = null
    private val tunWriteLock = Any()

    private data class PooledTunPacket(
        val buf: ByteArray,
        val len: Int,
    )

    private val txQueue = Mt7601uVpnPackets.PrioritizedTxQueue<ByteArray>(
        capacity = TX_QUEUE_CAPACITY,
        isProtected = { pkt -> Mt7601uVpnPackets.isCriticalNonDroppableIpv4(pkt) },
        criticalOverflowSlack = 128,
    )
    private val fastTxQueue = Mt7601uVpnPackets.PrioritizedTxQueue<PooledTunPacket>(
        capacity = TX_QUEUE_CAPACITY,
        onEvict = { evicted -> bufferPool.release(evicted.buf) },
        isProtected = { item -> Mt7601uVpnPackets.isCriticalNonDroppableIpv4(item.buf, 0, item.len) },
        criticalOverflowSlack = 128,
    )
    private val rxToTunQueue = Mt7601uVpnPackets.PrioritizedTxQueue<ByteArray>(
        capacity = RX_TO_TUN_QUEUE_CAPACITY,
        isProtected = { pkt -> Mt7601uVpnPackets.isCriticalNonDroppableIpv4(pkt) },
        criticalOverflowSlack = 128,
    )
    private val connFailureTracker = Mt7601uVpnPackets.ConnectionFailureTracker()
    private val bufferPool = Mt7601uVpnPackets.PacketBufferPool(capacity = 640, bufferSize = 2048)
    private val arpCache = Mt7601uVpnPackets.ArpResolutionCache()
    @Volatile
    private var activeMtu: Int = Mt7601uVpnPackets.TUN_MTU

    private val txPackets = AtomicLong(0L)
    private val txBytes = AtomicLong(0L)
    private val rxPackets = AtomicLong(0L)
    private val rxBytes = AtomicLong(0L)
    private val txDropSessionDown = AtomicLong(0L)
    private val txDropIpv6 = AtomicLong(0L)
    private val txDropOther = AtomicLong(0L)
    private val txDropQueueFull = AtomicLong(0L)
    private val txDropArpTimeout = AtomicLong(0L)
    private val txErrors = AtomicLong(0L)
    private val rxErrors = AtomicLong(0L)
    private val arpRequestsSent = AtomicLong(0L)

    @Volatile
    private var vpnStarted = false
    @Volatile
    private var failClosed = false
    @Volatile
    private var tunAddress: String? = null
    @Volatile
    private var tunPrefixLength: Int? = null
    @Volatile
    private var vpnStartMs: Long = 0L

    @Volatile
    private var androidVpnConnected = false
    @Volatile
    private var androidVpnValidated = false
    @Volatile
    private var androidVpnCapsSummary = "checking..."
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var tunReaderThread: Thread? = null
    private var tunTxThread: Thread? = null
    private var tunWriterThread: Thread? = null

    private var logFn: (LogLevel, String, String?) -> Unit = { _, _, _ -> }
    private var fullLogFn: (LogLevel, String, String?) -> Unit = { _, _, _ -> }
    @Volatile
    private var appTrafficMonitor: AndroidAppTrafficMonitor? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
        BlockedAppsStore.ensureInitialized(this)
        appTrafficMonitor = AndroidAppTrafficMonitor(this)
    }

    fun publishAppsSnapshotNow() {
        val monitor = appTrafficMonitor ?: return
        val active = vpnStarted && !stopRequested.get()
        Mt7601uVpnController.updateAppsSnapshot(monitor.buildSnapshot(vpnActive = active))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_VPN -> {
                BackgroundPersistencePrefs.clearActiveSessionState(this)
                PassphraseKeystore.clearStickyRestorePassphrase(this)
                Mt7601uVpnController.notifyManualStopRequested()
                requestStop("Notification Stop VPN")
                return START_NOT_STICKY
            }
            ACTION_START_VPN -> {
                val notification = buildNotification("Establishing MT7601U TUN...")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(
                        NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
                    )
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }
                launchBridgeIfIdle()
            }
        }
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Never stop active VPN bridge when user swipes app from Recents.
        super.onTaskRemoved(rootIntent)
    }

    override fun onRevoke() {
        BackgroundPersistencePrefs.clearActiveSessionState(this)
        PassphraseKeystore.clearStickyRestorePassphrase(this)
        Mt7601uVpnController.notifyManualStopRequested()
        requestStop("VPN permission revoked")
        super.onRevoke()
    }

    fun requestStop(reason: String) {
        if (stopRequested.compareAndSet(false, true)) {
            stopReason = reason
        }
        // Unblock blocking TUN FileInputStream.read() promptly if shutting down
        runCatching { tunPfd?.close() }
    }

    private fun launchBridgeIfIdle() {
        if (lifecycleJob?.isActive == true) return
        val cfg = Mt7601uVpnController.consumePendingConfig() ?: run {
            stopSelfCleanly()
            return
        }
        logFn = cfg.log
        fullLogFn = cfg.fullLog
        Mt7601uVpnController.attachService(this)

        lifecycleJob = serviceScope.launch {
            var failureMessage: String? = null
            var tunClosedFirst = false
            var sessionResult: Mt7601uSessionResult? = null
            vpnStartMs = System.currentTimeMillis()
            val keepInBg = BackgroundPersistencePrefs.isKeepRunningInBackground(this@Mt7601uVpnService)
            val hardDeadlineMs = if (keepInBg) Long.MAX_VALUE else (vpnStartMs + VPN_HARD_CAP_MS)

            try {
                val link = Mt7601uSessionController.currentVpnLinkInfo()
                if (link == null || !link.connected) {
                    failureMessage = "Step 17a session is not connected"
                    emitBoth(LogLevel.ERROR, "Step 17b blocked: $failureMessage", null)
                    return@launch
                }

                // Extend 17a hard deadline to Step 17b's cap (unlimited if Keep running in background is ON)
                Mt7601uSessionController.setVpnHardCapDeadline(if (keepInBg) null else hardDeadlineMs)
                activeMtu = SpeedDebugController.currentSettings().activeMtu
                BlockedAppsStore.ensureInitialized(this@Mt7601uVpnService)
                appTrafficMonitor?.reset()
                connFailureTracker.clear()

                val pfd = establishTunInterface(link)
                if (pfd == null) {
                    failureMessage = "VpnService.Builder.establish() returned null (VPN consent missing?)"
                    emitBoth(LogLevel.ERROR, "Step 17b FAIL: $failureMessage", null)
                    Mt7601uSessionController.setVpnHardCapDeadline(null)
                    return@launch
                }

                tunPfd = pfd
                tunOutStream = FileOutputStream(pfd.fileDescriptor)
                vpnStarted = true
                failClosed = !Mt7601uSessionController.isDataPathReady()
                tunAddress = link.leasedIpStr
                tunPrefixLength = Mt7601uVpnPackets.prefixLengthFromSubnetMask(link.subnetMaskBytes)

                // Seed ARP cache with router IP -> router MAC
                link.routerIpBytes?.let { rIp ->
                    arpCache.put(rIp, link.routerMacBytes, System.currentTimeMillis())
                }

                registerVpnNetworkObserver()
                attachSessionBridgeListener()
                startTunWriterThread()
                startTunWorkerThreads(pfd)

                val fastLoopOn = SpeedDebugController.currentSettings().vpnFastLoop
                val capLabel = if (keepInBg) "background unlimited" else "10-min cap"
                emitBoth(
                    LogLevel.STEP,
                    "Step 17b: VPN TUN started (${tunAddress}/${tunPrefixLength}, MTU=$activeMtu, fastLoop=${if (fastLoopOn) "ON" else "OFF"}, $capLabel)",
                    "IPv4 route=0.0.0.0/0 | IPv6 fail-fast ICMPv6 | Unmetered | Privacy: counters-only logging",
                )
                publishLiveSnapshot()

                while (isActive && !stopRequested.get()) {
                    val now = System.currentTimeMillis()
                    if (!keepInBg && now >= hardDeadlineMs) {
                        requestStop("10-minute hard cap reached")
                        break
                    }
                    recordConnFailureDelta(connFailureTracker.expireStale(now))
                    val sessionState = Mt7601uSessionController.snapshot.value.state
                    val dataReady = Mt7601uSessionController.isDataPathReady()
                    failClosed = !dataReady || sessionState != SessionConnectionState.CONNECTED
                    publishLiveSnapshot()
                    delay(1000L)
                }
            } catch (e: Exception) {
                failureMessage = e.message ?: e::class.java.simpleName
                emitBoth(LogLevel.ERROR, "Step 17b exception: $failureMessage", null)
            } finally {
                // 1) Detach listener & network observer first
                Mt7601uSessionController.setVpnBridgeListener(null)
                Mt7601uSessionController.setVpnHardCapDeadline(null)
                unregisterVpnNetworkObserver()

                // 2) Close TUN interface FIRST before tearing down Step 17a session
                tunClosedFirst = closeTunAndJoinWorkers()

                // 3) Trigger and await Step 17a clean disconnect (Release, Deauth, Keys wiped, MAC_SYS_CTRL == 0x00000000)
                if (vpnStarted || failureMessage == null) {
                    if (Mt7601uSessionController.isActive()) {
                        val isDetachedStop = stopReason.contains("unplug", ignoreCase = true) ||
                            stopReason.contains("detach", ignoreCase = true)
                        sessionResult = Mt7601uSessionController.requestDisconnectAndAwaitResult(
                            context = this@Mt7601uVpnService,
                            reason = "Step 17b Stop ($stopReason)",
                            detached = isDetachedStop,
                        )
                    } else {
                        sessionResult = Mt7601uSessionController.lastResult.value
                    }
                }

                arpCache.clear()
                connFailureTracker.clear()
                txQueue.clearAndCollect()
                rxToTunQueue.clearAndCollect()
                for (item in fastTxQueue.clearAndCollect()) {
                    bufferPool.release(item.buf)
                }

                val finalResult = buildFinalResult(
                    failureMessage = failureMessage,
                    tunClosedFirst = tunClosedFirst,
                    sessionResult = sessionResult,
                )
                emitStep17bSummary(finalResult)
                Mt7601uVpnController.publishResult(finalResult)
                Mt7601uVpnController.updateSnapshot(
                    Mt7601uVpnSnapshot(
                        state = VpnBridgeState.IDLE,
                        statusText = finalResult.summaryHeadline,
                    ),
                )
                val endAppsSnap = appTrafficMonitor?.buildSnapshot(vpnActive = false)
                    ?: AndroidAppTrafficMonitor.buildOfflineSnapshot(this@Mt7601uVpnService)
                Mt7601uVpnController.updateAppsSnapshot(endAppsSnap)
                Mt7601uVpnController.attachService(null)
                VpnAppRoutingStore.clearAppliedVpnSignature()
                stopSelfCleanly()
            }
        }
    }

    private fun establishTunInterface(link: Mt7601uSessionEngine.VpnSessionLinkInfo): ParcelFileDescriptor? {
        val prefix = Mt7601uVpnPackets.prefixLengthFromSubnetMask(link.subnetMaskBytes)
        val builder = Builder()
            .setSession("USB Switcher MT7601U (${link.ssid})")
            .addAddress(link.leasedIpStr, prefix)
            .addRoute("0.0.0.0", 0)
            .setMtu(activeMtu)
            .setBlocking(true)
            .setUnderlyingNetworks(emptyArray())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
        }

        val validDhcpDns = link.dnsServers
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != "0.0.0.0" && Mt7601uWpa2CompleteFrames.parseIpv4Address(it) != null }
            .distinct()
        val publicDhcpDns = validDhcpDns.filter { !isPrivateIpv4String(it) }
        val privateDhcpDns = validDhcpDns.filter { isPrivateIpv4String(it) }

        val finalDns = linkedSetOf<String>()
        finalDns.addAll(publicDhcpDns)
        finalDns.add("1.1.1.1")
        finalDns.add("8.8.8.8")
        finalDns.addAll(privateDhcpDns)

        val resolvedDns = DnsUpstreamPrefs.resolveDongleDnsServers(this, finalDns.toList())
        for (dns in resolvedDns) {
            runCatching { builder.addDnsServer(dns) }
        }
        val routing = VpnAppRoutingStore.resolveDirectivesForVpnBuilder(this)
        if (routing.allowedPackages.isNotEmpty()) {
            for (pkg in routing.allowedPackages) {
                runCatching { builder.addAllowedApplication(pkg) }
            }
        } else if (routing.disallowedPackages.isNotEmpty()) {
            for (pkg in routing.disallowedPackages) {
                runCatching { builder.addDisallowedApplication(pkg) }
            }
        }
        val tunFd = builder.establish()
        if (tunFd != null) {
            VpnAppRoutingStore.markAppliedInActiveVpn(this)
        }
        return tunFd
    }

    private fun isPrivateIpv4String(ip: String): Boolean {
        val b = Mt7601uWpa2CompleteFrames.parseIpv4Address(ip) ?: return false
        val b0 = b[0].toInt() and 0xFF
        val b1 = b[1].toInt() and 0xFF
        return b0 == 10 ||
            b0 == 127 ||
            (b0 == 192 && b1 == 168) ||
            (b0 == 172 && b1 in 16..31) ||
            (b0 == 169 && b1 == 254)
    }

    private fun recordConnFailureDelta(delta: Mt7601uVpnPackets.ConnectionFailureTracker.Delta) {
        if (delta.dnsFail > 0L) {
            SpeedDebugController.recordDnsFailure(delta.dnsFail)
        }
        if (delta.tcpResetOrTimeout > 0L) {
            SpeedDebugController.recordTcpResetOrTimeout(delta.tcpResetOrTimeout)
        }
        if (delta.txRstCount > 0L || delta.rxRstCount > 0L ||
            delta.synTimeoutCount > 0L || delta.dataTimeoutCount > 0L || delta.finTimeoutCount > 0L ||
            delta.portSummary != null || delta.sizeSummary != null
        ) {
            SpeedDebugController.recordTcpFailureBreakdown(
                txRst = delta.txRstCount,
                rxRst = delta.rxRstCount,
                synTimeouts = delta.synTimeoutCount,
                dataTimeouts = delta.dataTimeoutCount,
                finTimeouts = delta.finTimeoutCount,
                portSummary = delta.portSummary,
                sizeSummary = delta.sizeSummary,
            )
        }
    }

    private fun startTunWriterThread() {
        val writer = Thread({
            val batch = ArrayList<ByteArray>(16)
            while (!stopRequested.get()) {
                val first = try {
                    rxToTunQueue.poll(100L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    WorkerThreadSafety.logInterruptExit("mt7601u-tun-writer")
                    break
                } ?: continue
                batch.clear()
                batch.add(first)
                rxToTunQueue.drainUpTo(15, batch)
                val out = tunOutStream ?: continue
                val monitor = appTrafficMonitor
                synchronized(tunWriteLock) {
                    if (stopRequested.get()) return@synchronized
                    for (i in 0 until batch.size) {
                        if (stopRequested.get()) break
                        val pkt = batch[i]
                        try {
                            val t0Ns = System.nanoTime()
                            out.write(pkt)
                            SpeedDebugController.recordVpnTunLatencyNs(System.nanoTime() - t0Ns)
                            rxPackets.incrementAndGet()
                            val rxLen = pkt.size.toLong()
                            rxBytes.addAndGet(rxLen)
                            monitor?.recordPreparedRxSuccess(rxLen)
                        } catch (_: Exception) {
                            if (!stopRequested.get()) {
                                rxErrors.incrementAndGet()
                            }
                        }
                    }
                }
            }
        }, "mt7601u-tun-writer").apply {
            isDaemon = true
            uncaughtExceptionHandler = WorkerThreadSafety.makeWorkerExceptionHandler(
                threadLabel = "mt7601u-tun-writer",
                isShuttingDown = { stopRequested.get() },
            )
        }
        tunWriterThread = writer
        writer.start()
    }

    private fun injectLocalIcmpToTun(icmpPacket: ByteArray) {
        val out = tunOutStream ?: return
        if (stopRequested.get() || !vpnStarted) return
        synchronized(tunWriteLock) {
            if (stopRequested.get()) return
            runCatching {
                val t0Ns = System.nanoTime()
                out.write(icmpPacket)
                SpeedDebugController.recordVpnTunLatencyNs(System.nanoTime() - t0Ns)
            }
        }
    }

    private fun attachSessionBridgeListener() {
        Mt7601uSessionController.setVpnBridgeListener(
            object : Mt7601uSessionEngine.VpnBridgeListener {
                override fun onIpv4PacketFromDongle(rawIpv4Packet: ByteArray) {
                    if (stopRequested.get() || !vpnStarted) return
                    val settings = SpeedDebugController.currentSettings()
                    val effectivePacket = if (settings.blockDnsAaaaEnabled) {
                        val stripped = Mt7601uVpnPackets.stripDnsAaaaAnswersInIpv4(
                            packet = rawIpv4Packet,
                            offset = 0,
                            len = rawIpv4Packet.size,
                        )
                        if (stripped != null) {
                            SpeedDebugController.recordDnsAaaaStripped(1L)
                            stripped
                        } else {
                            rawIpv4Packet
                        }
                    } else {
                        rawIpv4Packet
                    }
                    val maxMss = Mt7601uVpnPackets.effectiveTcpMssForMtu(activeMtu)
                    val mssClamped = Mt7601uVpnPackets.clampTcpMssInIpv4Packet(
                        packet = effectivePacket,
                        offset = 0,
                        len = effectivePacket.size,
                        maxMss = maxMss,
                    )
                    val meta = Mt7601uVpnPackets.inspectIpv4TransportMeta(
                        packet = effectivePacket,
                        offset = 0,
                        len = effectivePacket.size,
                    )
                    if (mssClamped || meta.isDns || meta.isQuicUdp443 || meta.isFragment) {
                        SpeedDebugController.recordRxPacketInspectionCounters(
                            dnsPackets = if (meta.isDns) 1L else 0L,
                            quicUdp443 = if (meta.isQuicUdp443) 1L else 0L,
                            mssClamped = if (mssClamped) 1L else 0L,
                            ipv4Fragments = if (meta.isFragment) 1L else 0L,
                        )
                    }
                    recordConnFailureDelta(
                        connFailureTracker.onRxIpv4(
                            packet = effectivePacket,
                            offset = 0,
                            len = effectivePacket.size,
                        ),
                    )
                    val monitor = appTrafficMonitor
                    if (monitor != null && monitor.prepareRxAndCheckBlocked(effectivePacket, effectivePacket.size)) {
                        return
                    }
                    val priority = Mt7601uVpnPackets.classifyIpv4PacketPriority(effectivePacket, 0, effectivePacket.size)
                    val outcome = rxToTunQueue.offer(effectivePacket, priority)
                    if (outcome.evictedOldest) {
                        SpeedDebugController.recordRxDropBreakdown(rxQueue = 1L)
                        SpeedDebugController.recordDrops(1L)
                    }
                    if (!outcome.accepted) {
                        SpeedDebugController.recordRxDropBreakdown(rxQueue = 1L)
                        SpeedDebugController.recordDrops(1L)
                    }
                }

                override fun onArpLearned(ipBytes: ByteArray, macBytes: ByteArray) {
                    val waiting = arpCache.put(ipBytes, macBytes, System.currentTimeMillis())
                    val fastLoopOn = SpeedDebugController.currentSettings().vpnFastLoop
                    for (pkt in waiting) {
                        val priority = Mt7601uVpnPackets.classifyIpv4PacketPriority(pkt)
                        val isCritical = Mt7601uVpnPackets.isCriticalNonDroppableIpv4(pkt)
                        if (fastLoopOn) {
                            val pooled = bufferPool.acquire(pkt.size)
                            System.arraycopy(pkt, 0, pooled, 0, pkt.size)
                            val outcome = fastTxQueue.offer(PooledTunPacket(pooled, pkt.size), priority)
                            SpeedDebugController.recordQueueDepth(outcome.newDepth)
                            if (outcome.evictedOldest) {
                                txDropQueueFull.incrementAndGet()
                                SpeedDebugController.recordTxQueueFullDrops(1)
                            }
                            if (!outcome.accepted) {
                                bufferPool.release(pooled)
                                txDropQueueFull.incrementAndGet()
                                SpeedDebugController.recordTxQueueFullDrops(1)
                                if (isCritical) SpeedDebugController.recordTxAckOrDnsDrops(1)
                            }
                        } else {
                            val outcome = txQueue.offer(pkt, priority)
                            SpeedDebugController.recordQueueDepth(outcome.newDepth)
                            if (outcome.evictedOldest) {
                                txDropQueueFull.incrementAndGet()
                                SpeedDebugController.recordTxQueueFullDrops(1)
                            }
                            if (!outcome.accepted) {
                                txDropQueueFull.incrementAndGet()
                                SpeedDebugController.recordTxQueueFullDrops(1)
                                if (isCritical) SpeedDebugController.recordTxAckOrDnsDrops(1)
                            }
                        }
                    }
                }

                override fun onLinkStateChanged(connected: Boolean) {
                    val wasFailClosed = failClosed
                    failClosed = !connected
                    if (connected && wasFailClosed) {
                        emitBoth(LogLevel.SUCCESS, "Step 17b: 17a link restored — VPN bridge ACTIVE", null)
                    } else if (!connected && !wasFailClosed && !stopRequested.get()) {
                        emitBoth(LogLevel.WARN, "Step 17b: 17a session dropped — FAIL CLOSED (TUN kept open, dropping TX)", null)
                    }
                }
            },
        )
    }

    private fun startTunWorkerThreads(pfd: ParcelFileDescriptor) {
        if (SpeedDebugController.currentSettings().vpnFastLoop) {
            startFastTunWorkerThreads(pfd)
            return
        }
        val reader = Thread({
            val inStream = FileInputStream(pfd.fileDescriptor)
            val buf = ByteArray(Mt7601uVpnPackets.FAST_LOOP_READ_BUFFER_BYTES)
            var prevReadAtNs = 0L
            while (!stopRequested.get()) {
                val readStartNs = System.nanoTime()
                val readLen = try {
                    inStream.read(buf)
                } catch (_: Exception) {
                    if (stopRequested.get()) break
                    txErrors.incrementAndGet()
                    try {
                        Thread.sleep(20L)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        WorkerThreadSafety.logInterruptExit("mt7601u-tun-rx")
                        break
                    }
                    continue
                }
                val readEndNs = System.nanoTime()
                if (readLen < 0) {
                    break
                }
                if (readLen == 0) continue

                val readDurNs = readEndNs - readStartNs
                if (readEndNs - prevReadAtNs < 50_000_000L || readDurNs < 10_000_000L) {
                    SpeedDebugController.recordVpnTunLatencyNs(readDurNs)
                }
                prevReadAtNs = readEndNs

                when (val inspection = Mt7601uVpnPackets.inspectTunPacket(buf, readLen)) {
                    is Mt7601uVpnPackets.TunPacketInspection.DropIpv6 -> {
                        val icmpv6 = Mt7601uVpnPackets.buildIcmpv6DestUnreachablePacket(
                            originalIpv6Packet = buf,
                            offset = 0,
                            len = readLen,
                        )
                        if (icmpv6 != null) {
                            injectLocalIcmpToTun(icmpv6)
                        }
                        txDropIpv6.incrementAndGet()
                        SpeedDebugController.recordTxIpv6Drop(1)
                        SpeedDebugController.recordIpv6Rejected(1)
                    }
                    is Mt7601uVpnPackets.TunPacketInspection.DropNonIpv4,
                    is Mt7601uVpnPackets.TunPacketInspection.DropBadLength -> {
                        txDropOther.incrementAndGet()
                    }
                    is Mt7601uVpnPackets.TunPacketInspection.ValidIpv4 -> {
                        if (failClosed || !Mt7601uSessionController.isDataPathReady()) {
                            failClosed = true
                            txDropSessionDown.incrementAndGet()
                        } else if (appTrafficMonitor?.inspectTxAndCheckBlocked(
                                inspection.rawPacket,
                                0,
                                inspection.rawPacket.size,
                            ) == true
                        ) {
                            txDropOther.incrementAndGet()
                        } else {
                            enqueueProcessedTxPacket(inspection.rawPacket)
                        }
                    }
                }
            }
        }, "mt7601u-tun-rx").apply {
            isDaemon = true
            uncaughtExceptionHandler = WorkerThreadSafety.makeWorkerExceptionHandler(
                threadLabel = "mt7601u-tun-rx",
                isShuttingDown = { stopRequested.get() },
            )
        }

        val sender = Thread({
            var lastExpireCheckMs = System.currentTimeMillis()
            val batch = ArrayList<ByteArray>(16)
            while (!stopRequested.get()) {
                val first = try {
                    txQueue.poll(100L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    WorkerThreadSafety.logInterruptExit("mt7601u-vpn-tx")
                    break
                }
                val now = System.currentTimeMillis()
                if (now - lastExpireCheckMs >= 500L) {
                    val expired = arpCache.expirePending(now)
                    if (expired > 0) txDropArpTimeout.addAndGet(expired.toLong())
                    lastExpireCheckMs = now
                }
                if (first == null) continue
                batch.clear()
                batch.add(first)
                txQueue.drainUpTo(15, batch)

                for (i in 0 until batch.size) {
                    if (stopRequested.get()) break
                    val pkt = batch[i]
                    val procStartNs = System.nanoTime()

                    val link = Mt7601uSessionController.currentVpnLinkInfo()
                    if (link == null || !link.connected) {
                        failClosed = true
                        txDropSessionDown.incrementAndGet()
                        SpeedDebugController.recordPacketProcessingLatencyNs(System.nanoTime() - procStartNs)
                        continue
                    }

                    when (
                        val res = Mt7601uVpnPackets.resolveIpv4DestMacFromPacket(
                            packet = pkt,
                            dstIpOffset = 16,
                            ourIpBytes = link.leasedIpBytes,
                            subnetMaskBytes = link.subnetMaskBytes,
                            routerIpBytes = link.routerIpBytes,
                            routerMacBytes = link.routerMacBytes,
                            arpCacheLookup = { key -> arpCache.get(key, now) },
                        )
                    ) {
                        Mt7601uVpnPackets.DestMacResolution.Drop -> {
                            txDropOther.incrementAndGet()
                        }
                        is Mt7601uVpnPackets.DestMacResolution.NeedArp -> {
                            val arpEnqueue = arpCache.enqueueAndShouldSendProbeDetailed(
                                ipKey = res.targetIpKey,
                                packet = pkt,
                                nowMs = now,
                            )
                            if (arpEnqueue.droppedCount > 0) {
                                txDropQueueFull.addAndGet(arpEnqueue.droppedCount.toLong())
                                SpeedDebugController.recordTxQueueFullDrops(arpEnqueue.droppedCount.toLong())
                            }
                            if (arpEnqueue.criticalDroppedCount > 0) {
                                SpeedDebugController.recordTxAckOrDnsDrops(arpEnqueue.criticalDroppedCount.toLong())
                            }
                            if (arpEnqueue.shouldProbe) {
                                if (Mt7601uSessionController.sendVpnArpProbe(res.targetIpBytes)) {
                                    arpRequestsSent.incrementAndGet()
                                } else if (!Mt7601uSessionController.isDataPathReady()) {
                                    failClosed = true
                                    txDropSessionDown.incrementAndGet()
                                }
                            }
                        }
                        is Mt7601uVpnPackets.DestMacResolution.Resolved -> {
                            val monitor = appTrafficMonitor
                            if (monitor != null && !monitor.prepareTxForSend(pkt, 0, pkt.size)) {
                                txDropOther.incrementAndGet()
                                SpeedDebugController.recordPacketProcessingLatencyNs(System.nanoTime() - procStartNs)
                                continue
                            }
                            val mpdu = Mt7601uVpnPackets.buildProtectedIpv4DataMpdu(
                                apBssid = link.apBssidBytes,
                                chipMac = link.chipMacBytes,
                                dstMac = res.macBytes,
                                rawIpv4Packet = pkt,
                                protectedBit = !link.isOpenNetwork,
                                qosTid = if (link.useAmpduQos) 0 else null,
                            )
                            if (Mt7601uSessionController.transmitProtectedVpnMpdu(mpdu)) {
                                txPackets.incrementAndGet()
                                val txLen = pkt.size.toLong()
                                txBytes.addAndGet(txLen)
                                monitor?.recordPreparedTxSuccess(txLen)
                            } else if (!Mt7601uSessionController.isDataPathReady()) {
                                failClosed = true
                                txDropSessionDown.incrementAndGet()
                            }
                        }
                    }
                    SpeedDebugController.recordPacketProcessingLatencyNs(System.nanoTime() - procStartNs)
                }
            }
        }, "mt7601u-vpn-tx").apply {
            isDaemon = true
            uncaughtExceptionHandler = WorkerThreadSafety.makeWorkerExceptionHandler(
                threadLabel = "mt7601u-vpn-tx",
                isShuttingDown = { stopRequested.get() },
            )
        }

        tunReaderThread = reader
        tunTxThread = sender
        reader.start()
        sender.start()
    }

    private fun startFastTunWorkerThreads(pfd: ParcelFileDescriptor) {
        val reader = Thread({
            val inStream = FileInputStream(pfd.fileDescriptor)
            val readBuf = ByteArray(Mt7601uVpnPackets.FAST_LOOP_READ_BUFFER_BYTES)
            var prevReadAtNs = 0L
            while (!stopRequested.get()) {
                val readStartNs = System.nanoTime()
                val readLen = try {
                    inStream.read(readBuf)
                } catch (_: Exception) {
                    if (stopRequested.get()) break
                    txErrors.incrementAndGet()
                    try {
                        Thread.sleep(5L)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        WorkerThreadSafety.logInterruptExit("mt7601u-tun-rx-fast")
                        break
                    }
                    continue
                }
                val readEndNs = System.nanoTime()
                if (readLen < 0) break
                if (readLen == 0) continue

                val readDurNs = readEndNs - readStartNs
                if (readEndNs - prevReadAtNs < 50_000_000L || readDurNs < 10_000_000L) {
                    SpeedDebugController.recordVpnTunLatencyNs(readDurNs)
                }
                prevReadAtNs = readEndNs

                val ipLen = Mt7601uVpnPackets.inspectTunPacketMeta(readBuf, readLen)
                if (ipLen < 0) {
                    when (ipLen) {
                        Mt7601uVpnPackets.META_DROP_IPV6 -> {
                            val icmpv6 = Mt7601uVpnPackets.buildIcmpv6DestUnreachablePacket(
                                originalIpv6Packet = readBuf,
                                offset = 0,
                                len = readLen,
                            )
                            if (icmpv6 != null) {
                                injectLocalIcmpToTun(icmpv6)
                            }
                            txDropIpv6.incrementAndGet()
                            SpeedDebugController.recordTxIpv6Drop(1)
                            SpeedDebugController.recordIpv6Rejected(1)
                        }
                        else -> {
                            txDropOther.incrementAndGet()
                            SpeedDebugController.recordDrops(1)
                        }
                    }
                    continue
                }
                if (failClosed || !Mt7601uSessionController.isDataPathReady()) {
                    failClosed = true
                    txDropSessionDown.incrementAndGet()
                    SpeedDebugController.recordDrops(1)
                    continue
                }
                if (appTrafficMonitor?.inspectTxAndCheckBlocked(readBuf, 0, ipLen) == true) {
                    txDropOther.incrementAndGet()
                    SpeedDebugController.recordDrops(1)
                    continue
                }
                enqueueFastTxPacket(readBuf, ipLen)
            }
        }, "mt7601u-tun-rx-fast").apply {
            isDaemon = true
            uncaughtExceptionHandler = WorkerThreadSafety.makeWorkerExceptionHandler(
                threadLabel = "mt7601u-tun-rx-fast",
                isShuttingDown = { stopRequested.get() },
            )
        }

        val sender = Thread({
            var lastExpireCheckMs = System.currentTimeMillis()
            val batch = ArrayList<PooledTunPacket>(16)
            while (!stopRequested.get()) {
                val first = try {
                    fastTxQueue.poll(100L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    WorkerThreadSafety.logInterruptExit("mt7601u-vpn-tx-fast")
                    break
                }
                val now = System.currentTimeMillis()
                if (now - lastExpireCheckMs >= 500L) {
                    val expired = arpCache.expirePending(now)
                    if (expired > 0) {
                        txDropArpTimeout.addAndGet(expired.toLong())
                        SpeedDebugController.recordDrops(expired.toLong())
                    }
                    lastExpireCheckMs = now
                }
                if (first == null) continue
                batch.clear()
                batch.add(first)
                fastTxQueue.drainUpTo(15, batch)

                for (i in 0 until batch.size) {
                    val item = batch[i]
                    val procStartNs = System.nanoTime()
                    try {
                        if (stopRequested.get()) break
                        val link = Mt7601uSessionController.currentVpnLinkInfo()
                        if (link == null || !link.connected) {
                            failClosed = true
                            txDropSessionDown.incrementAndGet()
                            SpeedDebugController.recordDrops(1)
                            continue
                        }

                        when (
                            val res = Mt7601uVpnPackets.resolveIpv4DestMacFromPacket(
                                packet = item.buf,
                                dstIpOffset = 16,
                                ourIpBytes = link.leasedIpBytes,
                                subnetMaskBytes = link.subnetMaskBytes,
                                routerIpBytes = link.routerIpBytes,
                                routerMacBytes = link.routerMacBytes,
                                arpCacheLookup = { key -> arpCache.get(key, now) },
                            )
                        ) {
                            Mt7601uVpnPackets.DestMacResolution.Drop -> {
                                txDropOther.incrementAndGet()
                                SpeedDebugController.recordDrops(1)
                            }
                            is Mt7601uVpnPackets.DestMacResolution.NeedArp -> {
                                val packetCopy = item.buf.copyOfRange(0, item.len)
                                val arpEnqueue = arpCache.enqueueAndShouldSendProbeDetailed(
                                    ipKey = res.targetIpKey,
                                    packet = packetCopy,
                                    nowMs = now,
                                )
                                if (arpEnqueue.droppedCount > 0) {
                                    txDropQueueFull.addAndGet(arpEnqueue.droppedCount.toLong())
                                    SpeedDebugController.recordTxQueueFullDrops(arpEnqueue.droppedCount.toLong())
                                }
                                if (arpEnqueue.criticalDroppedCount > 0) {
                                    SpeedDebugController.recordTxAckOrDnsDrops(arpEnqueue.criticalDroppedCount.toLong())
                                }
                                if (arpEnqueue.shouldProbe) {
                                    if (Mt7601uSessionController.sendVpnArpProbe(res.targetIpBytes)) {
                                        arpRequestsSent.incrementAndGet()
                                    } else if (!Mt7601uSessionController.isDataPathReady()) {
                                        failClosed = true
                                        txDropSessionDown.incrementAndGet()
                                    }
                                }
                            }
                            is Mt7601uVpnPackets.DestMacResolution.Resolved -> {
                                val monitor = appTrafficMonitor
                                if (monitor != null && !monitor.prepareTxForSend(item.buf, 0, item.len)) {
                                    txDropOther.incrementAndGet()
                                    SpeedDebugController.recordDrops(1)
                                    continue
                                }
                                val mpdu = Mt7601uVpnPackets.buildProtectedIpv4DataMpdu(
                                    apBssid = link.apBssidBytes,
                                    chipMac = link.chipMacBytes,
                                    dstMac = res.macBytes,
                                    rawIpv4Packet = item.buf,
                                    packetLen = item.len,
                                    protectedBit = !link.isOpenNetwork,
                                    qosTid = if (link.useAmpduQos) 0 else null,
                                )
                                if (Mt7601uSessionController.transmitProtectedVpnMpdu(mpdu)) {
                                    txPackets.incrementAndGet()
                                    val txLen = item.len.toLong()
                                    txBytes.addAndGet(txLen)
                                    monitor?.recordPreparedTxSuccess(txLen)
                                } else if (!Mt7601uSessionController.isDataPathReady()) {
                                    failClosed = true
                                    txDropSessionDown.incrementAndGet()
                                    SpeedDebugController.recordDrops(1)
                                }
                            }
                        }
                    } finally {
                        SpeedDebugController.recordPacketProcessingLatencyNs(System.nanoTime() - procStartNs)
                        bufferPool.release(item.buf)
                    }
                }
            }
        }, "mt7601u-vpn-tx-fast").apply {
            isDaemon = true
            uncaughtExceptionHandler = WorkerThreadSafety.makeWorkerExceptionHandler(
                threadLabel = "mt7601u-vpn-tx-fast",
                isShuttingDown = { stopRequested.get() },
            )
        }

        tunReaderThread = reader
        tunTxThread = sender
        reader.start()
        sender.start()
    }

    private fun enqueueProcessedTxPacket(rawPacket: ByteArray) {
        val blockedDnsReply = DnsPacketFilterHook.maybeBuildBlockedReplyForIpv4(rawPacket, 0, rawPacket.size, "Dongle VPN")
        if (blockedDnsReply != null) {
            injectLocalIcmpToTun(blockedDnsReply)
            SpeedDebugController.recordTxIpv4InspectionCounters(isDns = true)
            return
        }
        val settings = SpeedDebugController.currentSettings()
        if (settings.blockDnsAaaaEnabled && Mt7601uVpnPackets.isDnsAaaaQueryIpv4(rawPacket, 0, rawPacket.size)) {
            val reply = Mt7601uVpnPackets.buildEmptyDnsNoErrorReplyIpv4(rawPacket, 0, rawPacket.size)
            if (reply != null) {
                injectLocalIcmpToTun(reply)
            }
            SpeedDebugController.recordDnsAaaaBlocked(1L)
            SpeedDebugController.recordTxIpv4InspectionCounters(isDns = true)
            return
        }
        if (settings.dropQuicUdp443 && Mt7601uVpnPackets.isQuicUdp443Ipv4(rawPacket, 0, rawPacket.size)) {
            val icmp = Mt7601uVpnPackets.buildIcmpPortUnreachablePacket(rawPacket, 0, rawPacket.size)
            if (icmp != null) {
                injectLocalIcmpToTun(icmp)
            }
            SpeedDebugController.recordTxQuicDropped(1L)
            SpeedDebugController.recordTxIpv4InspectionCounters(isQuicUdp443 = true)
            return
        }
        val mtu = activeMtu
        val maxMss = Mt7601uVpnPackets.effectiveTcpMssForMtu(mtu)
        val mssClamped = Mt7601uVpnPackets.clampTcpMssInIpv4Packet(
            packet = rawPacket,
            offset = 0,
            len = rawPacket.size,
            maxMss = maxMss,
        )
        val meta = Mt7601uVpnPackets.inspectIpv4TransportMeta(
            packet = rawPacket,
            offset = 0,
            len = rawPacket.size,
        )
        if (rawPacket.size > mtu) {
            if (meta.dontFragment) {
                val icmp = Mt7601uVpnPackets.buildIcmpFragNeededPacket(
                    originalIpv4Packet = rawPacket,
                    offset = 0,
                    len = rawPacket.size,
                    nextHopMtu = mtu,
                )
                if (icmp != null) {
                    injectLocalIcmpToTun(icmp)
                }
                SpeedDebugController.recordTxIpv4InspectionCounters(
                    isDns = meta.isDns,
                    isQuicUdp443 = meta.isQuicUdp443,
                    mssClamped = mssClamped,
                    icmpFragNeededSent = icmp != null,
                )
                return
            } else {
                val frags = Mt7601uVpnPackets.fragmentIpv4Packet(
                    packet = rawPacket,
                    offset = 0,
                    len = rawPacket.size,
                    mtu = mtu,
                )
                SpeedDebugController.recordTxIpv4InspectionCounters(
                    isDns = meta.isDns,
                    isQuicUdp443 = meta.isQuicUdp443,
                    mssClamped = mssClamped,
                    fragmentCountSent = frags.size.toLong(),
                )
                for (frag in frags) {
                    enqueueIntoTxQueue(frag)
                }
                return
            }
        }
        if (mssClamped || meta.isDns || meta.isQuicUdp443) {
            SpeedDebugController.recordTxIpv4InspectionCounters(
                isDns = meta.isDns,
                isQuicUdp443 = meta.isQuicUdp443,
                mssClamped = mssClamped,
            )
        }
        recordConnFailureDelta(
            connFailureTracker.onTxIpv4(
                packet = rawPacket,
                offset = 0,
                len = rawPacket.size,
                nowMs = System.currentTimeMillis(),
            ),
        )
        enqueueIntoTxQueue(rawPacket)
    }

    private fun enqueueIntoTxQueue(pkt: ByteArray) {
        val priority = Mt7601uVpnPackets.classifyIpv4PacketPriority(pkt)
        val outcome = txQueue.offer(pkt, priority)
        SpeedDebugController.recordQueueDepth(outcome.newDepth)
        if (outcome.evictedOldest) {
            txDropQueueFull.incrementAndGet()
            SpeedDebugController.recordTxQueueFullDrops(1)
        }
        if (!outcome.accepted) {
            txDropQueueFull.incrementAndGet()
            SpeedDebugController.recordTxQueueFullDrops(1)
            if (Mt7601uVpnPackets.isCriticalNonDroppableIpv4(pkt)) {
                SpeedDebugController.recordTxAckOrDnsDrops(1)
            }
        }
    }

    private fun enqueueFastTxPacket(srcBuf: ByteArray, ipLen: Int) {
        val blockedDnsReply = DnsPacketFilterHook.maybeBuildBlockedReplyForIpv4(srcBuf, 0, ipLen, "Dongle VPN")
        if (blockedDnsReply != null) {
            injectLocalIcmpToTun(blockedDnsReply)
            SpeedDebugController.recordTxIpv4InspectionCounters(isDns = true)
            return
        }
        val settings = SpeedDebugController.currentSettings()
        if (settings.blockDnsAaaaEnabled && Mt7601uVpnPackets.isDnsAaaaQueryIpv4(srcBuf, 0, ipLen)) {
            val reply = Mt7601uVpnPackets.buildEmptyDnsNoErrorReplyIpv4(srcBuf, 0, ipLen)
            if (reply != null) {
                injectLocalIcmpToTun(reply)
            }
            SpeedDebugController.recordDnsAaaaBlocked(1L)
            SpeedDebugController.recordTxIpv4InspectionCounters(isDns = true)
            return
        }
        if (settings.dropQuicUdp443 && Mt7601uVpnPackets.isQuicUdp443Ipv4(srcBuf, 0, ipLen)) {
            val icmp = Mt7601uVpnPackets.buildIcmpPortUnreachablePacket(srcBuf, 0, ipLen)
            if (icmp != null) {
                injectLocalIcmpToTun(icmp)
            }
            SpeedDebugController.recordTxQuicDropped(1L)
            SpeedDebugController.recordTxIpv4InspectionCounters(isQuicUdp443 = true)
            return
        }
        val mtu = activeMtu
        val maxMss = Mt7601uVpnPackets.effectiveTcpMssForMtu(mtu)
        val mssClamped = Mt7601uVpnPackets.clampTcpMssInIpv4Packet(
            packet = srcBuf,
            offset = 0,
            len = ipLen,
            maxMss = maxMss,
        )
        val meta = Mt7601uVpnPackets.inspectIpv4TransportMeta(
            packet = srcBuf,
            offset = 0,
            len = ipLen,
        )
        if (ipLen > mtu) {
            if (meta.dontFragment) {
                val icmp = Mt7601uVpnPackets.buildIcmpFragNeededPacket(
                    originalIpv4Packet = srcBuf,
                    offset = 0,
                    len = ipLen,
                    nextHopMtu = mtu,
                )
                if (icmp != null) {
                    injectLocalIcmpToTun(icmp)
                }
                SpeedDebugController.recordTxIpv4InspectionCounters(
                    isDns = meta.isDns,
                    isQuicUdp443 = meta.isQuicUdp443,
                    mssClamped = mssClamped,
                    icmpFragNeededSent = icmp != null,
                )
                return
            } else {
                val frags = Mt7601uVpnPackets.fragmentIpv4Packet(
                    packet = srcBuf,
                    offset = 0,
                    len = ipLen,
                    mtu = mtu,
                )
                SpeedDebugController.recordTxIpv4InspectionCounters(
                    isDns = meta.isDns,
                    isQuicUdp443 = meta.isQuicUdp443,
                    mssClamped = mssClamped,
                    fragmentCountSent = frags.size.toLong(),
                )
                for (frag in frags) {
                    val pooled = bufferPool.acquire(frag.size)
                    System.arraycopy(frag, 0, pooled, 0, frag.size)
                    enqueueIntoFastTxQueue(pooled, frag.size)
                }
                return
            }
        }
        if (mssClamped || meta.isDns || meta.isQuicUdp443) {
            SpeedDebugController.recordTxIpv4InspectionCounters(
                isDns = meta.isDns,
                isQuicUdp443 = meta.isQuicUdp443,
                mssClamped = mssClamped,
            )
        }
        recordConnFailureDelta(
            connFailureTracker.onTxIpv4(
                packet = srcBuf,
                offset = 0,
                len = ipLen,
                nowMs = System.currentTimeMillis(),
            ),
        )
        val pooled = bufferPool.acquire(ipLen)
        System.arraycopy(srcBuf, 0, pooled, 0, ipLen)
        enqueueIntoFastTxQueue(pooled, ipLen)
    }

    private fun enqueueIntoFastTxQueue(pooled: ByteArray, len: Int) {
        val priority = Mt7601uVpnPackets.classifyIpv4PacketPriority(pooled, 0, len)
        val outcome = fastTxQueue.offer(PooledTunPacket(pooled, len), priority)
        SpeedDebugController.recordQueueDepth(outcome.newDepth)
        if (outcome.evictedOldest) {
            txDropQueueFull.incrementAndGet()
            SpeedDebugController.recordTxQueueFullDrops(1)
        }
        if (!outcome.accepted) {
            val isCritical = Mt7601uVpnPackets.isCriticalNonDroppableIpv4(pooled, 0, len)
            bufferPool.release(pooled)
            txDropQueueFull.incrementAndGet()
            SpeedDebugController.recordTxQueueFullDrops(1)
            if (isCritical) {
                SpeedDebugController.recordTxAckOrDnsDrops(1)
            }
        }
    }

    private fun closeTunAndJoinWorkers(): Boolean {
        val pfd = tunPfd
        tunPfd = null
        synchronized(tunWriteLock) {
            runCatching { tunOutStream?.close() }
            tunOutStream = null
        }
        val closedOk = if (pfd != null) {
            runCatching { pfd.close() }.isSuccess
        } else {
            true
        }
        tunReaderThread?.interrupt()
        tunTxThread?.interrupt()
        tunWriterThread?.interrupt()
        runCatching { tunReaderThread?.join(500L) }
        runCatching { tunTxThread?.join(500L) }
        runCatching { tunWriterThread?.join(500L) }
        tunReaderThread = null
        tunTxThread = null
        tunWriterThread = null
        return pfd == null || closedOk
    }

    private fun registerVpnNetworkObserver() {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                androidVpnConnected = true
                Mt7601uVpnController.updateActiveVpnNetwork(network)
                refreshNetworkCaps(cm, network)
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                androidVpnConnected = true
                Mt7601uVpnController.updateActiveVpnNetwork(network)
                updateCapsSummary(cm, network, networkCapabilities)
            }

            override fun onLost(network: Network) {
                androidVpnConnected = false
                androidVpnValidated = false
                Mt7601uVpnController.updateActiveVpnNetwork(null)
                androidVpnCapsSummary = "network lost"
            }
        }
        networkCallback = cb
        runCatching { cm.registerNetworkCallback(req, cb) }
            .onFailure { androidVpnCapsSummary = "callback unavailable (${it.message})" }
    }

    private fun refreshNetworkCaps(cm: ConnectivityManager, network: Network) {
        val caps = runCatching { cm.getNetworkCapabilities(network) }.getOrNull()
        if (caps != null) {
            updateCapsSummary(cm, network, caps)
        } else {
            androidVpnCapsSummary = "connected=true, validated=unknown"
        }
    }

    private fun updateCapsSummary(
        cm: ConnectivityManager,
        network: Network,
        caps: NetworkCapabilities,
    ) {
        val hasVpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        val hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        val isActiveDefault = runCatching { cm.activeNetwork == network }.getOrDefault(false)
        androidVpnConnected = hasVpn
        androidVpnValidated = validated
        androidVpnCapsSummary =
            "connected=$hasVpn, internet=$hasInternet, validated=$validated, activeDefault=$isActiveDefault"
    }

    private fun unregisterVpnNetworkObserver() {
        Mt7601uVpnController.updateActiveVpnNetwork(null)
        val cb = networkCallback ?: return
        networkCallback = null
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        runCatching { cm.unregisterNetworkCallback(cb) }
    }

    private fun publishLiveSnapshot() {
        val telemetry = Mt7601uSessionController.currentVpnTelemetry()
        val uptimeSec = ((System.currentTimeMillis() - vpnStartMs) / 1000L).coerceAtLeast(0L)
        val curState = when {
            stopRequested.get() -> VpnBridgeState.STOPPING
            failClosed -> VpnBridgeState.FAIL_CLOSED
            vpnStarted -> VpnBridgeState.ACTIVE
            else -> VpnBridgeState.STARTING
        }
        val statusText = when (curState) {
            VpnBridgeState.ACTIVE ->
                "ACTIVE ${tunAddress ?: ""}/${tunPrefixLength ?: 24} · TX=${txPackets.get()}p/${txBytes.get()}B · RX=${rxPackets.get()}p/${rxBytes.get()}B · ${uptimeSec}s"
            VpnBridgeState.FAIL_CLOSED -> {
                val dropNote = Mt7601uSessionController.lastDropReason.value?.let { " · $it" }.orEmpty()
                "FAIL-CLOSED (17a down$dropNote, dropping TX=${txDropSessionDown.get()}) · TUN open"
            }
            VpnBridgeState.STOPPING -> "Stopping VPN & 17a session..."
            VpnBridgeState.STARTING -> "Starting VPN TUN..."
            VpnBridgeState.IDLE -> "Idle"
        }
        val snap = Mt7601uVpnSnapshot(
            state = curState,
            statusText = statusText,
            tunAddress = tunAddress,
            prefixLength = tunPrefixLength,
            mtu = activeMtu,
            txPackets = txPackets.get(),
            txBytes = txBytes.get(),
            rxPackets = rxPackets.get(),
            rxBytes = rxBytes.get(),
            txDropSessionDown = txDropSessionDown.get(),
            txDropIpv6 = txDropIpv6.get(),
            txDropOther = txDropOther.get(),
            txDropQueueFull = txDropQueueFull.get() + (telemetry?.txQueueFullDrops ?: 0L),
            txDropArpTimeout = txDropArpTimeout.get(),
            txErrors = txErrors.get() + (telemetry?.txUsbErrors ?: 0L),
            rxDropAmsdu = telemetry?.rxDropAmsdu ?: 0L,
            rxDropIpv6 = telemetry?.rxDropIpv6 ?: 0L,
            rxDropOther = (telemetry?.rxDropOtherProto ?: 0L) +
                (telemetry?.rxDropBadIpv4 ?: 0L) +
                (telemetry?.rxDropNotDecrypted ?: 0L) +
                (telemetry?.rxDropEchoedMulticast ?: 0L),
            rxErrors = rxErrors.get() + (telemetry?.rxFrameErrors ?: 0L),
            arpCacheEntries = arpCache.size(),
            arpRequestsSent = arpRequestsSent.get(),
            uptimeSec = uptimeSec,
            androidVpnConnected = androidVpnConnected,
            androidVpnValidated = androidVpnValidated,
            androidVpnCapabilitiesSummary = androidVpnCapsSummary,
            tunOpen = tunPfd != null,
        )
        Mt7601uVpnController.updateSnapshot(snap)
        publishAppsSnapshotNow()
        updateNotification(statusText)
    }

    private fun buildFinalResult(
        failureMessage: String?,
        tunClosedFirst: Boolean,
        sessionResult: Mt7601uSessionResult?,
    ): Mt7601uVpnResult {
        val telemetry = Mt7601uSessionController.currentVpnTelemetry()
        val vpnUptimeSec = ((System.currentTimeMillis() - vpnStartMs) / 1000L).coerceAtLeast(0L)
        val macFinal = sessionResult?.macSysCtrlFinal ?: -1
        val macZero = sessionResult?.macSysCtrlVerifiedZero ?: false
        val keysWiped = sessionResult?.keysWiped ?: false
        val cleanDisconnect = sessionResult != null && !sessionResult.failed && macZero
        val failed = !vpnStarted || failureMessage != null || (sessionResult != null && !macZero)
        val totalTxErr = txErrors.get() + (telemetry?.txUsbErrors ?: 0L)
        val totalRxFrameErr = telemetry?.rxFrameErrors ?: (sessionResult?.rxErrorCount?.toLong() ?: 0L)
        val totalRxErr = rxErrors.get() + totalRxFrameErr
        val rxDropOtherTotal = (telemetry?.rxDropOtherProto ?: 0L) +
            (telemetry?.rxDropBadIpv4 ?: 0L) +
            (telemetry?.rxDropNotDecrypted ?: 0L) +
            (telemetry?.rxDropEchoedMulticast ?: 0L)

        val headline = if (failed) {
            "Step 17b FAIL (${failureMessage ?: "cleanup check failed"})"
        } else {
            "Step 17b: TX=${txPackets.get()}p/${txBytes.get()}B | RX=${rxPackets.get()}p/${rxBytes.get()}B | up=${vpnUptimeSec}s | MAC_SYS_CTRL=0x00000000"
        }

        return Mt7601uVpnResult(
            vpnStarted = vpnStarted,
            summaryHeadline = headline,
            tunAddress = tunAddress,
            prefixLength = tunPrefixLength,
            mtu = activeMtu,
            txPackets = txPackets.get(),
            txBytes = txBytes.get(),
            rxPackets = rxPackets.get(),
            rxBytes = rxBytes.get(),
            txDropSessionDown = txDropSessionDown.get(),
            txDropIpv6 = txDropIpv6.get(),
            txDropOther = txDropOther.get(),
            txDropQueueFull = txDropQueueFull.get() + (telemetry?.txQueueFullDrops ?: 0L),
            txDropArpTimeout = txDropArpTimeout.get(),
            txErrors = totalTxErr,
            rxDropAmsdu = telemetry?.rxDropAmsdu ?: 0L,
            rxDropIpv6 = telemetry?.rxDropIpv6 ?: 0L,
            rxDropOther = rxDropOtherTotal,
            rxDropFrameErrors = totalRxFrameErr,
            rxErrors = totalRxErr,
            arpRequestsSent = arpRequestsSent.get(),
            sessionUptimeSec = sessionResult?.uptimeSec ?: telemetry?.sessionUptimeSec ?: 0L,
            vpnUptimeSec = vpnUptimeSec,
            androidVpnConnected = androidVpnConnected,
            androidVpnValidated = androidVpnValidated,
            androidVpnStatus = androidVpnCapsSummary,
            tunClosedFirst = tunClosedFirst,
            sessionCleanDisconnect = cleanDisconnect,
            keysWiped = keysWiped,
            macSysCtrlFinal = macFinal,
            macSysCtrlVerifiedZero = macZero,
            stopReason = stopReason,
            failed = failed,
            failureReason = failureMessage,
        )
    }

    private fun emitStep17bSummary(res: Mt7601uVpnResult) {
        val macHex = if (res.macSysCtrlFinal == -1) "N/A" else Mt7601uProtocol.formatU32Hex(res.macSysCtrlFinal)
        val title = "=== STEP 17b SUMMARY: ${if (res.failed) "FAIL" else "PASS"} ==="
        val detail = listOf(
            "VPN started=${if (res.vpnStarted) "yes" else "no"} | TUN=${res.tunAddress ?: "N/A"}/${res.prefixLength ?: "?"} MTU=${res.mtu} | vpnUp=${res.vpnUptimeSec}s | sessionUp=${res.sessionUptimeSec}s",
            "TX=${res.txPackets} pkts (${res.txBytes} B) | RX=${res.rxPackets} pkts (${res.rxBytes} B) | ARP probes=${res.arpRequestsSent}",
            "TX drops: sessionDown=${res.txDropSessionDown}, ipv6=${res.txDropIpv6}, other=${res.txDropOther}, qFull=${res.txDropQueueFull}, arpTimeout=${res.txDropArpTimeout}",
            "RX drops: amsdu=${res.rxDropAmsdu}, ipv6=${res.rxDropIpv6}, other=${res.rxDropOther}, frameErr=${res.rxDropFrameErrors} | errs: rx=${res.rxErrors}, tx=${res.txErrors}",
            "Android VPN: ${res.androidVpnStatus} | Cleanup: tunClosedFirst=${res.tunClosedFirst}, keysWiped=${res.keysWiped}, MAC_SYS_CTRL=$macHex (verifiedZero=${res.macSysCtrlVerifiedZero}) | reason=${res.stopReason}",
        ).joinToString("\n")
        emitBoth(if (res.failed) LogLevel.ERROR else LogLevel.SUCCESS, title, detail)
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
                    "MT7601U VPN Bridge",
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = "Bridges raw IPv4 traffic between Android TUN and MT7601U."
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
        val stopIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, Mt7601uVpnService::class.java).apply { action = ACTION_STOP_VPN },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("MT7601U VPN (Step 17b)")
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(0, "Stop VPN", stopIntent)
            .build()
    }

    private val emitBoth: (LogLevel, String, String?) -> Unit = { lvl, title, detail ->
        logFn(lvl, title, detail)
        if (fullLogFn !== logFn) fullLogFn(lvl, title, detail)
    }

    override fun onDestroy() {
        requestStop("VPN Service Destroyed")
        serviceScope.cancel()
        super.onDestroy()
    }
}
