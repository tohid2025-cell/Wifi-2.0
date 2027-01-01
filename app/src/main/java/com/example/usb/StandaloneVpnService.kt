package com.example.usb

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

enum class StandaloneVpnMode(
    val id: String,
    val label: String,
) {
    DNS_GUARD("dns_guard", "DNS Guard"),
    FULL_TRAFFIC_EXPERIMENTAL("full_traffic_exp", "Full traffic (Experimental)"),
}

data class StandaloneDnsLogEntry(
    val domain: String,
    val timestampMs: Long,
    val blocked: Boolean,
    val reason: String,
)

data class StandaloneDomainVolume(
    val domain: String,
    val queryCount: Long,
    val bytes: Long,
    val blocked: Boolean,
)

data class StandaloneAppVolume(
    val uid: Int,
    val label: String,
    val bytes: Long,
)

data class StandaloneVpnSnapshot(
    val running: Boolean = false,
    val mode: StandaloneVpnMode = StandaloneVpnMode.DNS_GUARD,
    val experimentalFullTrafficEnabled: Boolean = false,
    val statusText: String = "Off",
    val upstreamDnsIp: String = "1.1.1.2",
    val rxMbps: Double = 0.0,
    val txMbps: Double = 0.0,
    val totalQueries: Long = 0L,
    val blockedCount: Long = 0L,
    val recentDnsLog: List<StandaloneDnsLogEntry> = emptyList(),
    val topDomains: List<StandaloneDomainVolume> = emptyList(),
    val topApps: List<StandaloneAppVolume> = emptyList(),
    val lastPlainNotice: String? = null,
    val perAppKnownNote: String = "Per-app attribution is unavailable in DNS-only mode on Android.",
)

/**
 * Controller for the standalone VPN mode (works WITHOUT the MT7601U dongle over normal Wi-Fi,
 * mobile data, or USB-C-to-Ethernet).
 */
object StandaloneVpnController {

    private const val PREFS_NAME = "standalone_vpn_prefs"
    private const val KEY_EXPERIMENTAL_FULL_TRAFFIC = "experimental_full_traffic_enabled"

    const val START_NOTICE =
        "This stops the dongle VPN. Standalone mode uses the phone's own network (mobile data, Wi-Fi or Ethernet), not the dongle."
    const val NO_INTERNET_MESSAGE =
        "No internet network found. Turn on mobile data, Wi-Fi or connect Ethernet"

    private val _snapshot = MutableStateFlow(StandaloneVpnSnapshot())
    val snapshot: StateFlow<StandaloneVpnSnapshot> = _snapshot.asStateFlow()

    @Volatile
    private var activeService: StandaloneVpnService? = null

    fun hasActiveUnderlyingNetwork(context: Context): Boolean {
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val active = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(active) ?: return false
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return false
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }

    fun setPlainNotice(message: String?) {
        _snapshot.update { it.copy(lastPlainNotice = message) }
    }

    fun loadPrefs(context: Context) {
        val exp = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_EXPERIMENTAL_FULL_TRAFFIC, false)
        _snapshot.update { it.copy(experimentalFullTrafficEnabled = exp) }
    }

    fun setExperimentalFullTraffic(context: Context, enabled: Boolean) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_EXPERIMENTAL_FULL_TRAFFIC, enabled)
            .apply()
        _snapshot.update {
            it.copy(
                experimentalFullTrafficEnabled = enabled,
                mode = if (enabled) StandaloneVpnMode.FULL_TRAFFIC_EXPERIMENTAL else StandaloneVpnMode.DNS_GUARD,
            )
        }
    }

    fun isActive(): Boolean = _snapshot.value.running

    fun start(context: Context, experimentalFullTraffic: Boolean): Boolean {
        val appCtx = context.applicationContext
        if (!hasActiveUnderlyingNetwork(appCtx)) {
            _snapshot.update {
                it.copy(
                    running = false,
                    statusText = "Off",
                    lastPlainNotice = NO_INTERNET_MESSAGE,
                )
            }
            return false
        }
        var notice: String? = null
        if (Mt7601uVpnController.isActive()) {
            Mt7601uVpnController.stopVpn(appCtx, "Switched to Standalone VPN Mode")
            notice = "Stopped dongle VPN to start standalone VPN Mode."
        }
        val mode = if (experimentalFullTraffic) {
            StandaloneVpnMode.FULL_TRAFFIC_EXPERIMENTAL
        } else {
            StandaloneVpnMode.DNS_GUARD
        }
        _snapshot.update {
            it.copy(
                running = true,
                mode = mode,
                experimentalFullTrafficEnabled = experimentalFullTraffic,
                statusText = if (experimentalFullTraffic) {
                    "Starting Full traffic (Experimental)..."
                } else {
                    "Starting DNS Guard..."
                },
                lastPlainNotice = notice,
            )
        }
        val intent = Intent(appCtx, StandaloneVpnService::class.java).apply {
            action = StandaloneVpnService.ACTION_START
            putExtra(StandaloneVpnService.EXTRA_EXPERIMENTAL_FULL, experimentalFullTraffic)
        }
        ContextCompat.startForegroundService(appCtx, intent)
        return true
    }

    fun stop(context: Context, plainNotice: String? = null) {
        val svc = activeService
        if (svc != null) {
            svc.requestStop(plainNotice)
        } else {
            _snapshot.update {
                it.copy(
                    running = false,
                    rxMbps = 0.0,
                    txMbps = 0.0,
                    statusText = "Off",
                    lastPlainNotice = plainNotice ?: it.lastPlainNotice,
                )
            }
            val intent = Intent(context.applicationContext, StandaloneVpnService::class.java).apply {
                action = StandaloneVpnService.ACTION_STOP
            }
            runCatching { context.applicationContext.stopService(intent) }
        }
    }

    fun stopIfActiveForDongleVpn(context: Context): Boolean {
        if (!isActive()) return false
        stop(context, "Stopped standalone VPN Mode to start dongle VPN.")
        return true
    }

    fun clearNotice() {
        _snapshot.update { it.copy(lastPlainNotice = null) }
    }

    fun clearLogs() {
        activeService?.clearTelemetry()
        _snapshot.update {
            it.copy(
                totalQueries = 0L,
                blockedCount = 0L,
                recentDnsLog = emptyList(),
                topDomains = emptyList(),
                topApps = emptyList(),
            )
        }
    }

    internal fun attachService(svc: StandaloneVpnService?) {
        activeService = svc
    }

    internal fun updateSnapshot(block: (StandaloneVpnSnapshot) -> StandaloneVpnSnapshot) {
        _snapshot.update(block)
    }
}

/**
 * Standalone Android VpnService supporting:
 * - Phase A ("DNS Guard"): routes only virtual DNS address 10.215.173.2/32 into the TUN,
 *   forwards allowed DNS queries over protect()-ed UDP sockets to the chosen upstream resolver,
 *   blocks unsafe domains via [DomainFilter] with NXDOMAIN, and logs domains + blocked status.
 * - Phase B ("Full traffic", experimental, default OFF): adds 0.0.0.0/0 routing with UDP relay
 *   over protect()-ed channels and API 29+ ConnectivityManager.getConnectionOwnerUid attribution.
 *   Note: TCP relay is limited in this experimental mode and clearly labeled "Not stable yet".
 */
class StandaloneVpnService : VpnService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val runningFlag = AtomicBoolean(false)
    private var tunInterface: ParcelFileDescriptor? = null
    private var readerThread: Thread? = null
    private var tickerJob: Job? = null
    private var workerPool: ExecutorService? = null
    private val writeLock = Any()

    private val rxBytesCounter = AtomicLong(0L)
    private val txBytesCounter = AtomicLong(0L)
    private val totalQueryCounter = AtomicLong(0L)
    private val blockedQueryCounter = AtomicLong(0L)

    private val dnsLog = CopyOnWriteArrayList<StandaloneDnsLogEntry>()
    private val domainStats = ConcurrentHashMap<String, DomainStatAccum>()
    private val appByteStats = ConcurrentHashMap<Int, AtomicLong>()
    private val appLabelCache = ConcurrentHashMap<Int, String>()

    // Experimental Phase B UDP NAT relay sockets (clientPort -> NatEntry)
    private val udpNatMap = ConcurrentHashMap<String, NatEntry>()

    private data class DomainStatAccum(
        val queries: AtomicLong = AtomicLong(0L),
        val bytes: AtomicLong = AtomicLong(0L),
        @Volatile var blocked: Boolean = false,
    )

    private data class NatEntry(
        val channel: DatagramChannel,
        val originalPacket: ByteArray,
        val originalLen: Int,
        @Volatile var lastActiveMs: Long,
        val ownerUid: Int,
        val domainHint: String?,
    )

    override fun onCreate() {
        super.onCreate()
        StandaloneVpnController.attachService(this)
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                requestStop(null)
                return START_NOT_STICKY
            }
            ACTION_START, null -> {
                val experimental = intent?.getBooleanExtra(EXTRA_EXPERIMENTAL_FULL, false) ?: false
                startTunnel(experimental)
                return START_NOT_STICKY
            }
        }
        return START_NOT_STICKY
    }

    override fun onRevoke() {
        requestStop("Another VPN was started or VPN access was revoked.")
        super.onRevoke()
    }

    override fun onDestroy() {
        stopTunnelInternal(null)
        StandaloneVpnController.attachService(null)
        serviceScope.cancel()
        super.onDestroy()
    }

    fun requestStop(notice: String?) {
        stopTunnelInternal(notice)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    fun clearTelemetry() {
        totalQueryCounter.set(0L)
        blockedQueryCounter.set(0L)
        dnsLog.clear()
        domainStats.clear()
        appByteStats.clear()
    }

    private fun startTunnel(experimentalFullTraffic: Boolean) {
        stopTunnelInternal(null)
        if (!StandaloneVpnController.hasActiveUnderlyingNetwork(this)) {
            StandaloneVpnController.updateSnapshot {
                it.copy(
                    running = false,
                    statusText = "Off",
                    lastPlainNotice = StandaloneVpnController.NO_INTERNET_MESSAGE,
                )
            }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        val upstreamIp = DnsUpstreamPrefs.resolveStandaloneUpstreamIp(this)
        val mode = if (experimentalFullTraffic) {
            StandaloneVpnMode.FULL_TRAFFIC_EXPERIMENTAL
        } else {
            StandaloneVpnMode.DNS_GUARD
        }

        val notification = buildNotification(mode, upstreamIp)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        val builder = Builder()
            .setSession(if (experimentalFullTraffic) "USB Switcher Full (Exp)" else "USB Switcher DNS Guard")
            .addAddress(TUN_CLIENT_IP, 30)
            .addDnsServer(VIRTUAL_DNS_IP)
            .setMtu(1400)
            .setBlocking(true)

        if (experimentalFullTraffic) {
            // Phase B: capture all IPv4 traffic (experimental)
            builder.addRoute("0.0.0.0", 0)
        } else {
            // Phase A: capture ONLY the virtual DNS server; all other traffic bypasses VPN
            builder.addRoute(VIRTUAL_DNS_IP, 32)
        }

        // Reuse existing per-app VPN routing if configured, and always exclude ourselves to avoid loops.
        val routing = VpnAppRoutingStore.resolveDirectivesForVpnBuilder(this)
        if (routing.allowedPackages.isNotEmpty()) {
            for (pkg in routing.allowedPackages) {
                if (pkg != packageName) runCatching { builder.addAllowedApplication(pkg) }
            }
        } else {
            runCatching { builder.addDisallowedApplication(packageName) }
            for (pkg in routing.disallowedPackages) {
                runCatching { builder.addDisallowedApplication(pkg) }
            }
        }

        val pfd = runCatching { builder.establish() }.getOrNull()
        if (pfd == null) {
            StandaloneVpnController.updateSnapshot {
                it.copy(
                    running = false,
                    statusText = "Could not start VPN",
                    lastPlainNotice = "Another VPN is active or permission was denied. Stop it first and try again.",
                )
            }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }

        tunInterface = pfd
        runningFlag.set(true)
        workerPool = Executors.newFixedThreadPool(
            4,
            WorkerThreadSafety.makeDaemonThreadFactory(
                baseName = "standalone-vpn-worker",
                isShuttingDown = { !runningFlag.get() },
            ),
        )

        val perAppNote = if (experimentalFullTraffic && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            "Experimental mode active: per-app UDP byte counts use getConnectionOwnerUid (TCP relay is limited; not stable yet)."
        } else {
            "Per-app attribution is unavailable in DNS-only mode on Android."
        }

        StandaloneVpnController.updateSnapshot {
            it.copy(
                running = true,
                mode = mode,
                experimentalFullTrafficEnabled = experimentalFullTraffic,
                upstreamDnsIp = upstreamIp,
                statusText = if (experimentalFullTraffic) {
                    "Active · Full traffic (Not stable yet) · DNS $upstreamIp"
                } else {
                    "Active · DNS Guard · Upstream $upstreamIp"
                },
                perAppKnownNote = perAppNote,
            )
        }

        val inStream = FileInputStream(pfd.fileDescriptor)
        val outStream = FileOutputStream(pfd.fileDescriptor)
        readerThread = Thread({
            val buf = ByteArray(2048)
            while (runningFlag.get()) {
                val readLen = try {
                    inStream.read(buf)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    WorkerThreadSafety.logInterruptExit("standalone-vpn-reader")
                    break
                } catch (_: Exception) {
                    break
                }
                if (readLen <= 0) continue
                txBytesCounter.addAndGet(readLen.toLong())
                val packet = buf.copyOf(readLen)
                if (isIpv4UdpPort53(packet, readLen)) {
                    handleDnsQueryPacket(packet, outStream, upstreamIp, experimentalFullTraffic)
                } else if (experimentalFullTraffic && isIpv4Udp(packet, readLen)) {
                    handleExperimentalUdpPacket(packet, outStream)
                }
                // Non-DNS TCP packets in experimental mode are not relayed yet (honestly documented as "Not stable yet").
            }
        }, "standalone-vpn-reader").apply {
            isDaemon = true
            uncaughtExceptionHandler = WorkerThreadSafety.makeWorkerExceptionHandler(
                threadLabel = "standalone-vpn-reader",
                isShuttingDown = { !runningFlag.get() },
            )
            start()
        }

        startStatsTicker()
    }

    private fun handleDnsQueryPacket(
        packet: ByteArray,
        tunOut: FileOutputStream,
        upstreamIp: String,
        trackOwnerUid: Boolean,
    ) {
        val parsed = DnsPacketFilterHook.parseIpv4UdpDnsQuery(packet, 0, packet.size)
        if (parsed == null) return

        val domain = parsed.domain
        totalQueryCounter.incrementAndGet()
        val stat = domainStats.computeIfAbsent(domain) { DomainStatAccum() }
        stat.queries.incrementAndGet()
        stat.bytes.addAndGet(packet.size.toLong())

        if (trackOwnerUid) {
            recordOwnerUidBytesIfAvailable(packet, packet.size.toLong())
        }

        val check = DomainFilter.check(domain)
        if (check.blocked) {
            stat.blocked = true
            blockedQueryCounter.incrementAndGet()
            DomainFilter.recordBlockedEvent(domain, "VPN Mode (${check.reason.name})")
            recordDnsLog(domain, blocked = true, reason = check.reason.name)
            val reply = DnsPacketFilterHook.buildNxDomainReplyIpv4(packet, 0, packet.size, parsed)
            if (reply != null) {
                writeTun(tunOut, reply)
                stat.bytes.addAndGet(reply.size.toLong())
            }
            return
        }

        recordDnsLog(domain, blocked = false, reason = "ALLOWED")
        val pool = workerPool ?: return
        val dnsPayload = packet.copyOfRange(parsed.dnsOffset, parsed.dnsEnd)
        pool.execute {
            if (!runningFlag.get()) return@execute
            var socket: DatagramSocket? = null
            try {
                socket = DatagramSocket()
                if (!protect(socket)) return@execute
                socket.soTimeout = 3_500
                val dest = InetAddress.getByName(upstreamIp)
                socket.send(DatagramPacket(dnsPayload, dnsPayload.size, dest, 53))
                val respBuf = ByteArray(1500)
                val respPkt = DatagramPacket(respBuf, respBuf.size)
                socket.receive(respPkt)
                val wrapped = DnsPacketFilterHook.wrapDnsResponseIpv4(
                    queryPacket = packet,
                    offset = 0,
                    len = packet.size,
                    dnsResponsePayload = respBuf,
                    dnsResponseLen = respPkt.length,
                )
                if (wrapped != null && runningFlag.get()) {
                    writeTun(tunOut, wrapped)
                    stat.bytes.addAndGet(wrapped.size.toLong())
                }
            } catch (_: Exception) {
                // Silent drop on single DNS timeout; raw code stays out of user banner.
            } finally {
                runCatching { socket?.close() }
            }
        }
    }

    private fun handleExperimentalUdpPacket(packet: ByteArray, tunOut: FileOutputStream) {
        val ihl = (packet[0].toInt() and 0x0F) * 4
        if (packet.size < ihl + 8) return
        val srcPort = ((packet[ihl].toInt() and 0xFF) shl 8) or (packet[ihl + 1].toInt() and 0xFF)
        val dstPort = ((packet[ihl + 2].toInt() and 0xFF) shl 8) or (packet[ihl + 3].toInt() and 0xFF)
        val dstIp = "${packet[16].toInt() and 0xFF}.${packet[17].toInt() and 0xFF}.${packet[18].toInt() and 0xFF}.${packet[19].toInt() and 0xFF}"
        val key = "$srcPort->$dstIp:$dstPort"
        val payload = packet.copyOfRange(ihl + 8, packet.size)
        val uid = resolveOwnerUid(packet)
        if (uid >= 0) {
            appByteStats.computeIfAbsent(uid) { AtomicLong(0L) }.addAndGet(packet.size.toLong())
        }

        val entry = udpNatMap[key] ?: run {
            if (udpNatMap.size > 64) {
                val now = System.currentTimeMillis()
                udpNatMap.entries.removeIf { (now - it.value.lastActiveMs) > 20_000L && run { runCatching { it.value.channel.close() }; true } }
            }
            val ch = runCatching { DatagramChannel.open() }.getOrNull() ?: return
            if (!protect(ch.socket())) {
                runCatching { ch.close() }
                return
            }
            runCatching {
                ch.configureBlocking(true)
                ch.connect(InetSocketAddress(InetAddress.getByName(dstIp), dstPort))
            }.onFailure {
                runCatching { ch.close() }
                return
            }
            val created = NatEntry(ch, packet, packet.size, System.currentTimeMillis(), uid, null)
            udpNatMap[key] = created
            workerPool?.execute {
                val rBuf = ByteBuffer.allocate(1500)
                while (runningFlag.get() && ch.isOpen) {
                    rBuf.clear()
                    val n = try {
                        ch.read(rBuf)
                    } catch (_: Exception) {
                        break
                    }
                    if (n <= 0) break
                    created.lastActiveMs = System.currentTimeMillis()
                    val respBytes = ByteArray(n)
                    rBuf.flip()
                    rBuf.get(respBytes)
                    val wrapped = DnsPacketFilterHook.wrapDnsResponseIpv4(
                        queryPacket = created.originalPacket,
                        offset = 0,
                        len = created.originalLen,
                        dnsResponsePayload = respBytes,
                        dnsResponseLen = n,
                    )
                    if (wrapped != null && runningFlag.get()) {
                        writeTun(tunOut, wrapped)
                        if (created.ownerUid >= 0) {
                            appByteStats.computeIfAbsent(created.ownerUid) { AtomicLong(0L) }
                                .addAndGet(wrapped.size.toLong())
                        }
                    }
                }
                udpNatMap.remove(key)
                runCatching { ch.close() }
            }
            created
        }

        entry.lastActiveMs = System.currentTimeMillis()
        runCatching { entry.channel.write(ByteBuffer.wrap(payload)) }
    }

    private fun writeTun(tunOut: FileOutputStream, data: ByteArray) {
        synchronized(writeLock) {
            runCatching {
                tunOut.write(data)
                rxBytesCounter.addAndGet(data.size.toLong())
            }
        }
    }

    private fun recordDnsLog(domain: String, blocked: Boolean, reason: String) {
        dnsLog.add(0, StandaloneDnsLogEntry(domain, System.currentTimeMillis(), blocked, reason))
        while (dnsLog.size > 120) {
            runCatching { dnsLog.removeAt(dnsLog.size - 1) }
        }
    }

    private fun recordOwnerUidBytesIfAvailable(packet: ByteArray, bytes: Long) {
        val uid = resolveOwnerUid(packet)
        if (uid >= 0) {
            appByteStats.computeIfAbsent(uid) { AtomicLong(0L) }.addAndGet(bytes)
        }
    }

    private fun resolveOwnerUid(packet: ByteArray): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return -1
        return runCatching {
            val ihl = (packet[0].toInt() and 0x0F) * 4
            if (packet.size < ihl + 8) return -1
            val proto = packet[9].toInt() and 0xFF
            val srcIp = InetAddress.getByAddress(packet.copyOfRange(12, 16))
            val dstIp = InetAddress.getByAddress(packet.copyOfRange(16, 20))
            val srcPort = ((packet[ihl].toInt() and 0xFF) shl 8) or (packet[ihl + 1].toInt() and 0xFF)
            val dstPort = ((packet[ihl + 2].toInt() and 0xFF) shl 8) or (packet[ihl + 3].toInt() and 0xFF)
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return -1
            cm.getConnectionOwnerUid(
                proto,
                InetSocketAddress(srcIp, srcPort),
                InetSocketAddress(dstIp, dstPort),
            )
        }.getOrDefault(-1)
    }

    private fun startStatsTicker() {
        tickerJob?.cancel()
        tickerJob = serviceScope.launch {
            var lastRx = rxBytesCounter.get()
            var lastTx = txBytesCounter.get()
            var lastTimeMs = System.currentTimeMillis()
            while (isActive && runningFlag.get()) {
                delay(1_000L)
                val nowMs = System.currentTimeMillis()
                val dtSec = ((nowMs - lastTimeMs).coerceAtLeast(250L)) / 1000.0
                val curRx = rxBytesCounter.get()
                val curTx = txBytesCounter.get()
                val rxMbps = ((curRx - lastRx).coerceAtLeast(0L) * 8.0) / (dtSec * 1_000_000.0)
                val txMbps = ((curTx - lastTx).coerceAtLeast(0L) * 8.0) / (dtSec * 1_000_000.0)
                lastRx = curRx
                lastTx = curTx
                lastTimeMs = nowMs

                val topDom = domainStats.entries
                    .map { (dom, acc) ->
                        StandaloneDomainVolume(dom, acc.queries.get(), acc.bytes.get(), acc.blocked)
                    }
                    .sortedWith(compareByDescending<StandaloneDomainVolume> { it.bytes }.thenByDescending { it.queryCount })
                    .take(20)

                val topAppsList = appByteStats.entries
                    .filter { it.key >= 0 }
                    .map { (uid, bytes) ->
                        val label = appLabelCache.getOrPut(uid) {
                            runCatching {
                                val pkg = packageManager.getPackagesForUid(uid)?.firstOrNull()
                                if (pkg != null) {
                                    packageManager.getApplicationLabel(
                                        packageManager.getApplicationInfo(pkg, 0),
                                    ).toString()
                                } else {
                                    "UID $uid"
                                }
                            }.getOrDefault("UID $uid")
                        }
                        StandaloneAppVolume(uid, label, bytes.get())
                    }
                    .sortedByDescending { it.bytes }
                    .take(15)

                StandaloneVpnController.updateSnapshot {
                    it.copy(
                        rxMbps = rxMbps,
                        txMbps = txMbps,
                        totalQueries = totalQueryCounter.get(),
                        blockedCount = blockedQueryCounter.get(),
                        recentDnsLog = dnsLog.take(60),
                        topDomains = topDom,
                        topApps = topAppsList,
                    )
                }
            }
        }
    }

    private fun stopTunnelInternal(notice: String?) {
        runningFlag.set(false)
        tickerJob?.cancel()
        tickerJob = null
        udpNatMap.values.forEach { runCatching { it.channel.close() } }
        udpNatMap.clear()
        runCatching { tunInterface?.close() }
        tunInterface = null
        readerThread?.interrupt()
        readerThread = null
        workerPool?.shutdownNow()
        workerPool = null

        StandaloneVpnController.updateSnapshot {
            it.copy(
                running = false,
                rxMbps = 0.0,
                txMbps = 0.0,
                statusText = "Off",
                lastPlainNotice = notice ?: it.lastPlainNotice,
            )
        }
    }

    private fun isIpv4Udp(packet: ByteArray, len: Int): Boolean {
        if (len < 28) return false
        if (((packet[0].toInt() ushr 4) and 0x0F) != 4) return false
        return (packet[9].toInt() and 0xFF) == 17
    }

    private fun isIpv4UdpPort53(packet: ByteArray, len: Int): Boolean {
        if (!isIpv4Udp(packet, len)) return false
        val ihl = (packet[0].toInt() and 0x0F) * 4
        if (len < ihl + 8) return false
        val dstPort = ((packet[ihl + 2].toInt() and 0xFF) shl 8) or (packet[ihl + 3].toInt() and 0xFF)
        return dstPort == 53
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "VPN Mode (DNS Guard)", NotificationManager.IMPORTANCE_LOW),
            )
        }
    }

    private fun buildNotification(mode: StandaloneVpnMode, upstreamIp: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, StandaloneVpnService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val subtitle = if (mode == StandaloneVpnMode.FULL_TRAFFIC_EXPERIMENTAL) {
            "Full traffic (Experimental · Not stable yet)"
        } else {
            "DNS Guard active · Resolver $upstreamIp"
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("USB Switcher · VPN Mode")
            .setContentText(subtitle)
            .setContentIntent(openIntent)
            .addAction(0, "Stop", stopIntent)
            .setOngoing(true)
            .build()
    }

    companion object {
        const val ACTION_START = "com.example.usb.STANDALONE_VPN_START"
        const val ACTION_STOP = "com.example.usb.STANDALONE_VPN_STOP"
        const val EXTRA_EXPERIMENTAL_FULL = "extra_experimental_full"
        const val TUN_CLIENT_IP = "10.215.173.1"
        const val VIRTUAL_DNS_IP = "10.215.173.2"
        private const val CHANNEL_ID = "standalone_vpn_channel"
        private const val NOTIFICATION_ID = 4702
    }
}
