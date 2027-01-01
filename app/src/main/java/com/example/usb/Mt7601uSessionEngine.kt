package com.example.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.hardware.usb.UsbRequest
import android.os.Build
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Step 17a persistent L2/L3 session engine (no VpnService, no HT/AMPDU, no periodic cal_work).
 *
 * Lifecycle:
 *   - Runs inside Mt7601uSessionService foreground service (5-minute hard cap in v1.30).
 *   - Uses dedicated RX thread (EP 0x84) and continuous prioritized multi-URB TX drain thread (EP out_eps[4]).
 *   - Advertises OFDM 6..54 Mbps rates (NO HT) in Assoc Request and sends data frames with OFDM
 *     rates controlled by MT_TX_STAT_FIFO ACK feedback + fallback.
 *   - Handles incoming ARP requests, Group M1->M2 key rekeys, Null-Data keepalives (WIV=1),
 *     DHCP T1 renewals, 10x 1000B pings to router + 8.8.8.8, 1x UDP DNS query, and AP reconnects.
 *   - Restores MAC/BBP/TX_PWR registers, wipes PTK/GTK/SKEY, and verifies MT_MAC_SYS_CTRL == 0x00000000
 *     in finally (chip remains powered on).
 *
 * Security rule: NEVER log passphrases, PMK, PTK, KCK, KEK, TK, GTK, Nonces, or Packet Numbers.
 */
class Mt7601uSessionEngine(
    private val manager: UsbManager,
    private val device: UsbDevice,
    private val eepromBytes: ByteArray?,
    targetSsid: String,
    passphraseChars: CharArray,
    private val log: (LogLevel, String, String?) -> Unit,
    private val fullLog: (LogLevel, String, String?) -> Unit,
    private val onSnapshot: (Mt7601uSessionSnapshot) -> Unit,
    private val onMacRestoreCriticalError: (String) -> Unit,
    private val exitOnDropForSupervisor: Boolean = false,
    private val unlimitedBackgroundSession: Boolean = false,
) {
    companion object {
        const val HARD_SESSION_CAP_MS = 300_000L // 5 minutes hard stop for v1.30
        const val LINK_HOLD_GOAL_MS = 60_000L
        const val KEEPALIVE_INTERVAL_MS = 10_000L
        const val BEACON_LOSS_TIMEOUT_MS = 10_000L
        const val NO_RX_TIMEOUT_MS = 10_000L
        const val RX_BULK_TIMEOUT_MS = 250
        const val TX_QUEUE_CAPACITY = 384
        const val TX_URGENT_QUEUE_CAPACITY = 128
        const val TX_URB_IN_FLIGHT_COUNT = 16
        const val TX_VO_URB_IN_FLIGHT_COUNT = 8
        const val TX_URB_BUFFER_BYTES = 16384
        const val TX_VO_URB_BUFFER_BYTES = 4096
        const val MT_EDCA_CFG_AC0 = 0x1300
        const val MT_EDCA_AC0_TXOP = 0x60
        const val PING_COUNT_17A = 10
        const val PING_PAYLOAD_BYTES_17A = 1000
        const val PING_WAIT_MS = 1200L
        const val DNS_WAIT_MS = 2500L
        const val MIN_T1_RENEW_SEC = 15L

        private val mcuSeqCounter = AtomicInteger(0)

        private fun nextMcuSeq(): Int {
            while (true) {
                val prev = mcuSeqCounter.get()
                val next = Mt7601uPassiveScanner.nextMcuSeq(prev)
                if (mcuSeqCounter.compareAndSet(prev, next)) return next
            }
        }
    }

    data class DiagnosticsPingProbeResult(
        val sent: Int,
        val received: Int,
        val rttsMs: List<Double>,
    )

    data class VpnSessionLinkInfo(
        val ssid: String,
        val leasedIpBytes: ByteArray,
        val leasedIpStr: String,
        val subnetMaskBytes: ByteArray?,
        val subnetMaskStr: String?,
        val routerIpBytes: ByteArray?,
        val routerMacBytes: ByteArray,
        val dnsServers: List<String>,
        val apBssidBytes: ByteArray,
        val chipMacBytes: ByteArray,
        val connected: Boolean,
        val isOpenNetwork: Boolean = false,
        val useAmpduQos: Boolean = false,
    )

    data class VpnSessionTelemetry(
        val rxDropAmsdu: Long,
        val rxDropIpv6: Long,
        val rxDropOtherProto: Long,
        val rxDropBadIpv4: Long,
        val rxDropNotDecrypted: Long,
        val rxDropEchoedMulticast: Long,
        val rxFrameErrors: Long,
        val txUsbErrors: Long,
        val txQueueFullDrops: Long,
        val sessionUptimeSec: Long,
    )

    interface VpnBridgeListener {
        fun onIpv4PacketFromDongle(rawIpv4Packet: ByteArray)
        fun onArpLearned(ipBytes: ByteArray, macBytes: ByteArray)
        fun onLinkStateChanged(connected: Boolean)
    }

    private class SessionFailException(
        val stage: String,
        val detail: String,
    ) : Exception("$stage: $detail")

    private data class SavedRegisters(
        var rxFilter: Int? = null,
        var autoRspCfg: Int? = null,
        var txAlcCfg0: Int? = null,
        var txPwrCfg0to4: IntArray? = null,
        var txPwrCfg7: Int? = null,
        var txPwrCfg9: Int? = null,
        var bssidDw0: Int? = null,
        var bssidDw1: Int? = null,
        var bkoffSlotCfg: Int? = null,
        var legacyBasicRate: Int? = null,
        var htFbkCfg0: Int? = null,
        var htFbkCfg1: Int? = null,
        var lgFbkCfg0: Int? = null,
        var lgFbkCfg1: Int? = null,
        var protCfg0to5: IntArray? = null,
        var wcidDrop0: Int? = null,
        var wcid1AddrDw0: Int? = null,
        var wcid1AddrDw1: Int? = null,
        var wcid1Attr: Int? = null,
        var wcid126Attr: Int? = null,
        var skeyMode0: Int? = null,
        var agcSave: Int? = null,
        var maxLenCfg: Int? = null,
        var edcaCfgAc0: Int? = null,
    )

    private val trimmedSsid = targetSsid.trim()
    private val passphraseBuf = passphraseChars.copyOf()
    private val rng = SecureRandom()
    private val sessionStartMs = System.currentTimeMillis()
    private val hardStopDeadlineMs = if (unlimitedBackgroundSession) {
        Long.MAX_VALUE
    } else {
        sessionStartMs + HARD_SESSION_CAP_MS
    }
    @Volatile
    private var vpnHardStopDeadlineMs: Long? = null

    private fun effectiveDeadlineMs(): Long = vpnHardStopDeadlineMs ?: hardStopDeadlineMs

    private fun capReachedReason(): String =
        if (vpnHardStopDeadlineMs != null) "10-minute VPN cap reached" else "5-minute hard cap reached"

    private val disconnectRequested = AtomicBoolean(false)
    @Volatile
    private var disconnectReason = "User Disconnect"
    @Volatile
    private var deviceDetached = false

    private val ctrlLock = Any()
    private val txExecutor = Executors.newSingleThreadExecutor(
        WorkerThreadSafety.makeDaemonThreadFactory(
            baseName = "mt7601u-tx",
            isShuttingDown = { !dataTxRunning || disconnectRequested.get() },
        ),
    )

    private var connection: UsbDeviceConnection? = null
    private var claimedInterface: UsbInterface? = null
    private lateinit var stepConn: UsbDeviceConnection
    private lateinit var epRx: UsbEndpoint
    private lateinit var epCmdIn: UsbEndpoint
    private lateinit var epCmdOut: UsbEndpoint
    private lateinit var epTxMgmt: UsbEndpoint
    private var epTxData: UsbEndpoint? = null
    private lateinit var rxBuffer: ByteArray
    private lateinit var eeCalParams: Mt7601uCalEepromParams
    private lateinit var txPowerCfg: Mt7601uActiveScanner.ComputedTxPowerConfig
    private val savedRegs = SavedRegisters()

    private var rateController = Mt7601uSessionFrames.AdaptiveSessionRateController(htEnabled = false)
    private val lastTxRateCtl = AtomicInteger(0x4007)
    @Volatile
    private var htTag45Sent: Boolean? = null
    @Volatile
    private var apHtSummaryText: String? = null
    @Volatile
    private var assocStatusText: String? = null
    @Volatile
    private var htRatesEnabledRuntime: Boolean? = null
    @Volatile
    private var ampduTxActive = false
    @Volatile
    private var ampduTxWindow = 0
    @Volatile
    private var ampduRxActive = false
    @Volatile
    private var wcid1BaMask = 0
    @Volatile
    private var addbaReqSent = false
    private val addbaDialogCounter = AtomicInteger(1)
    private val installedGtkKeyIds = linkedSetOf<Int>()
    @Volatile
    private var currentPtk: Wpa2Ptk? = null
    @Volatile
    private var pmkBytes: ByteArray? = null
    @Volatile
    private var currentAp: Mt7601uWpa2Frames.Wpa2ApCandidate? = null
    @Volatile
    private var liveApRssiDbm: Int? = null
    @Volatile
    private var cachedVpnLinkInfo: VpnSessionLinkInfo? = null
    @Volatile
    private var leasedIpBytes: ByteArray? = null
    @Volatile
    private var leasedIpStr: String? = null
    @Volatile
    private var subnetMaskBytes: ByteArray? = null
    @Volatile
    private var subnetMaskStr: String? = null
    @Volatile
    private var routerIpBytes: ByteArray? = null
    @Volatile
    private var routerIpStr: String? = null
    @Volatile
    private var routerMacBytes: ByteArray? = null
    @Volatile
    private var routerMacStr: String? = null
    @Volatile
    private var serverIdBytes: ByteArray? = null
    @Volatile
    private var serverIdStr: String? = null
    @Volatile
    private var dnsServersList: List<String> = emptyList()
    @Volatile
    private var leaseTimeSec: Long? = null
    @Volatile
    private var t1Sec: Long? = null
    @Volatile
    private var nextRenewAtMs: Long = Long.MAX_VALUE
    private var currentXid: Int = rng.nextInt()

    // Session runtime state & counters
    private var associated = false
    @Volatile
    private var isOpenSession = false
    private var ptkInstalled = false
    private var gtkInstalled = false
    private var keysWiped = false
    private var deauthSent = false
    private var dhcpReleaseSent = false
    private var macSysCtrlFinal = -1
    private var macRestoreFailed = false
    private var connectEstablishedAtMs: Long? = null
    @Volatile
    private var linkStayedUp60s = false

    private val pktIdCounter = AtomicInteger(1)
    private val icmpSeqCounter = AtomicInteger(1)
    private val keepalivesSent = AtomicInteger(0)
    private val groupRekeysHandled = AtomicInteger(0)
    private val groupFramesDecryptedOk = AtomicInteger(0)
    private val dhcpRenewalsCompleted = AtomicInteger(0)
    private val arpRepliesSent = AtomicInteger(0)
    private val reconnectCount = AtomicInteger(0)

    private val rxTotalFrames = AtomicInteger(0)
    private val rxCrcErrors = AtomicInteger(0)
    private val rxIcvErrors = AtomicInteger(0)
    private val rxMicErrors = AtomicInteger(0)
    private val rxMalformedDrops = AtomicInteger(0)
    private val rxUsbErrors = AtomicInteger(0)

    // Step 17b VPN bridge listeners and drop/error counters
    @Volatile
    private var vpnListener: VpnBridgeListener? = null
    private val vpnRxDropAmsdu = AtomicLong(0L)
    private val vpnRxDropIpv6 = AtomicLong(0L)
    private val vpnRxDropOther = AtomicLong(0L)
    private val vpnRxDropBadIpv4 = AtomicLong(0L)
    private val vpnRxDropNotDecrypted = AtomicLong(0L)
    private val vpnRxDropEchoedMulticast = AtomicLong(0L)
    private val vpnTxUsbErrors = AtomicLong(0L)
    private val vpnTxQueueFullDrops = AtomicLong(0L)
    private val diagProbeMutex = Mutex()

    // Probe metrics collected once connected
    private var initialProbesRan = false
    private var routerPingSent = 0
    private var routerPingReplies = 0
    private val routerPingRttsMs = mutableListOf<Double>()
    private var publicPingSent = 0
    private var publicPingReplies = 0
    private val publicPingRttsMs = mutableListOf<Double>()
    private var publicPingNote: String? = null
    private var dnsServerUsed: String? = null
    private var dnsQueryDomain = Mt7601uSessionFrames.DEFAULT_DNS_QUERY_DOMAIN
    private var dnsQueryResult = "not run"

    // Dedicated RX thread, optional parallel URB parser thread, shared URB reaper, and prioritized multi-URB TX queue
    private data class TxQueueItem(
        val pkt: ByteArray,
        val priority: Mt7601uVpnPackets.TxPacketPriority,
        val ackDeferred: CompletableDeferred<Boolean>? = null,
        val isDataRate: Boolean = true,
    )

    private data class RxUrbSlot(
        val request: UsbRequest,
        @Volatile var buffer: ByteBuffer,
        @Volatile var submittedAtNs: Long = 0L,
    )

    private data class TxUrbSlot(
        val request: UsbRequest,
        val buffer: ByteBuffer,
        val isUrgentPipe: Boolean = false,
        @Volatile var submittedAtNs: Long = 0L,
        @Volatile var expectedBytes: Int = 0,
        @Volatile var packetCount: Int = 1,
        @Volatile var ackDeferreds: List<CompletableDeferred<Boolean>> = emptyList(),
    )

    private data class ParsedRxChunk(
        val buffer: ByteBuffer,
        val length: Int,
    )

    @Volatile
    private var rxLoopRunning = false
    @Volatile
    private var lastAnyRxAtMs: Long = 0L
    @Volatile
    private var lastApBeaconAtMs: Long = 0L
    @Volatile
    private var rxStopReason: String? = null
    @Volatile
    private var lastDropReason: String? = null
    private var rxThread: Thread? = null
    private var rxParserThread: Thread? = null
    private val rxActiveUrbs = mutableListOf<RxUrbSlot>()
    @Volatile
    private var activeRxParseQueue: ArrayBlockingQueue<ParsedRxChunk>? = null
    @Volatile
    private var activeRxFreePool: ArrayBlockingQueue<ByteBuffer>? = null
    private val rxAsyncQueue = Channel<Mt7601uSessionFrames.SessionRxEvent>(capacity = 64)
    private val rxFragTracker = Mt7601uSessionFrames.RxFragAndDupTracker()

    private val txPipelineLock = Any()
    @Volatile
    private var dataTxRunning = false
    private var dataTxThread: Thread? = null
    private var voTxThread: Thread? = null
    private var statScheduler: java.util.concurrent.ScheduledExecutorService? = null
    private val txStatsDirty = AtomicBoolean(false)
    private val txActiveUrbs = mutableListOf<TxUrbSlot>()
    private val freeTxUrbs = ArrayBlockingQueue<TxUrbSlot>(TX_URB_IN_FLIGHT_COUNT)
    private val freeVoTxUrbs = ArrayBlockingQueue<TxUrbSlot>(TX_VO_URB_IN_FLIGHT_COUNT)
    private val inFlightTxUrbs = AtomicInteger(0)
    private val lastTxCompletedNs = AtomicLong(0L)
    private val urgentTxQueue = Mt7601uVpnPackets.PrioritizedTxQueue<TxQueueItem>(
        capacity = TX_URGENT_QUEUE_CAPACITY,
        onEvict = { evicted -> evicted.ackDeferred?.complete(false) },
        isProtected = { item ->
            item.ackDeferred != null ||
                item.priority == Mt7601uVpnPackets.TxPacketPriority.TCP_ACK ||
                isPacketDnsOrControl(item.pkt)
        },
        criticalOverflowSlack = 128,
    )
    private val dataTxQueue = Mt7601uVpnPackets.PrioritizedTxQueue<TxQueueItem>(
        capacity = TX_QUEUE_CAPACITY,
        onEvict = { evicted -> evicted.ackDeferred?.complete(false) },
        isProtected = { item ->
            item.ackDeferred != null ||
                item.priority == Mt7601uVpnPackets.TxPacketPriority.TCP_ACK ||
                isPacketDnsOrControl(item.pkt)
        },
        criticalOverflowSlack = 128,
    )

    private val urbReaperLock = Any()
    @Volatile
    private var urbReaperRunning = false
    private var urbReaperThread: Thread? = null

    @Volatile
    private var pendingDeauthReason: Int? = null
    @Volatile
    private var pendingDhcpOfferWaiter: CompletableDeferred<Mt7601uDhcpFrames.DhcpOfferMatch>? = null
    @Volatile
    private var pendingDhcpOfferXid: Int = 0
    @Volatile
    private var pendingDhcpReplyWaiter: CompletableDeferred<Mt7601uSessionFrames.SessionDhcpReply>? = null
    @Volatile
    private var pendingDhcpReplyXid: Int = 0
    @Volatile
    private var pendingArpWaiter: CompletableDeferred<Mt7601uDhcpPingFrames.RouterArpReplyMatch>? = null
    @Volatile
    private var pendingArpTargetIp: String? = null
    @Volatile
    private var pendingIcmpWaiter: CompletableDeferred<Mt7601uSessionFrames.IncomingIcmpEchoReply>? = null
    @Volatile
    private var pendingIcmpKey: Triple<String, Int, Int>? = null
    @Volatile
    private var pendingDnsWaiter: CompletableDeferred<Mt7601uSessionFrames.DnsReplyMatch>? = null
    @Volatile
    private var pendingDnsKey: Pair<Int, Int>? = null

    fun setVpnBridgeListener(listener: VpnBridgeListener?) {
        vpnListener = listener
    }

    fun setVpnHardCapDeadline(deadlineMs: Long?) {
        vpnHardStopDeadlineMs = deadlineMs
    }

    fun isDataPathReady(): Boolean =
        !disconnectRequested.get() &&
            !deviceDetached &&
            associated &&
            (isOpenSession || ptkInstalled) &&
            rxLoopRunning &&
            pendingDeauthReason == null &&
            currentAp != null &&
            leasedIpBytes != null &&
            routerMacBytes != null

    fun currentVpnLinkInfo(): VpnSessionLinkInfo? {
        val readyNow = isDataPathReady()
        val ampduNow = ampduTxActive &&
            SpeedDebugController.currentSettings().ampduAggregationEnabled &&
            rateController.isUsingHt()
        cachedVpnLinkInfo?.let { cached ->
            if (cached.connected == readyNow && cached.useAmpduQos == ampduNow) {
                return cached
            }
        }
        val ap = currentAp ?: return null
        val ipBytes = leasedIpBytes ?: return null
        val ipStr = leasedIpStr ?: return null
        val rtrMac = routerMacBytes ?: return null
        if (!::txPowerCfg.isInitialized) return null
        val built = VpnSessionLinkInfo(
            ssid = ap.ssid,
            leasedIpBytes = ipBytes.copyOf(),
            leasedIpStr = ipStr,
            subnetMaskBytes = subnetMaskBytes?.copyOf(),
            subnetMaskStr = subnetMaskStr,
            routerIpBytes = routerIpBytes?.copyOf(),
            routerMacBytes = rtrMac.copyOf(),
            dnsServers = dnsServersList.toList(),
            apBssidBytes = ap.bssidBytes.copyOf(),
            chipMacBytes = txPowerCfg.chipMac.copyOf(),
            connected = readyNow,
            isOpenNetwork = isOpenSession,
            useAmpduQos = ampduNow,
        )
        cachedVpnLinkInfo = built
        return built
    }

    fun currentVpnTelemetry(): VpnSessionTelemetry = VpnSessionTelemetry(
        rxDropAmsdu = vpnRxDropAmsdu.get(),
        rxDropIpv6 = vpnRxDropIpv6.get(),
        rxDropOtherProto = vpnRxDropOther.get(),
        rxDropBadIpv4 = vpnRxDropBadIpv4.get(),
        rxDropNotDecrypted = vpnRxDropNotDecrypted.get(),
        rxDropEchoedMulticast = vpnRxDropEchoedMulticast.get(),
        rxFrameErrors = (rxCrcErrors.get() + rxIcvErrors.get() + rxMicErrors.get() + rxMalformedDrops.get() + rxUsbErrors.get()).toLong(),
        txUsbErrors = vpnTxUsbErrors.get(),
        txQueueFullDrops = vpnTxQueueFullDrops.get(),
        sessionUptimeSec = computeUptimeSeconds(),
    )

    private fun buildTxPacketParams(mpdu: ByteArray): Triple<Int, Int, Int> {
        val isQosData = mpdu.size >= 26 && (mpdu[0].toInt() and 0x8C) == 0x88
        val hdrLen = if (isQosData) 26 else 24
        val ampduOn = isQosData &&
            ampduTxActive &&
            SpeedDebugController.currentSettings().ampduAggregationEnabled &&
            rateController.isUsingHt()
        val flags = if (ampduOn) {
            Mt7601uSessionFrames.MT_TXWI_FLAGS_AMPDU or
                (4 shl Mt7601uSessionFrames.MT_TXWI_FLAGS_MPDU_DENSITY_SHIFT)
        } else {
            0
        }
        val baWin = if (ampduOn) ampduTxWindow.coerceIn(1, 32) else 0
        val ackCtl = Mt7601uActiveScanner.MT_TXWI_ACK_CTL_REQ or
            Mt7601uActiveScanner.MT_TXWI_ACK_CTL_NSEQ or
            ((baWin shl Mt7601uSessionFrames.MT_TXWI_ACK_CTL_BA_WINDOW_SHIFT) and 0x00FC)
        return Triple(hdrLen, ackCtl, flags)
    }

    fun transmitProtectedVpnMpdu(mpdu: ByteArray): Boolean {
        if (!isDataPathReady()) return false
        val priority = Mt7601uVpnPackets.classifyProtectedMpduPriority(mpdu)
        val rc = rateController.currentRateCtl()
        val pid = rateController.currentPktId()
        lastTxRateCtl.set(rc)
        val (hdrLen, ackCtl, flags) = buildTxPacketParams(mpdu)
        val pkt = Mt7601uWpa2CompleteFrames.buildProtectedTxPacketWithAck(
            mpdu = mpdu,
            hdrLen = hdrLen,
            wcid = Mt7601uWpa2Connector.STA_WCID,
            pktId = pid,
            rateCtl = rc,
            ackCtl = ackCtl,
            wiv = isOpenSession,
            flags = flags,
        )
        return enqueueDataTxPacket(pkt = pkt, priority = priority, ackDeferred = null)
    }

    fun sendVpnArpProbe(targetIpBytes: ByteArray): Boolean {
        val ap = currentAp ?: return false
        val ourIp = leasedIpBytes ?: return false
        if (!isDataPathReady() || targetIpBytes.size != 4 || !::txPowerCfg.isInitialized) return false
        val arpMpdu = Mt7601uWpa2CompleteFrames.buildProtectedArpProbeMpdu(
            apBssid = ap.bssidBytes,
            chipMac = txPowerCfg.chipMac,
            targetIpBytes = targetIpBytes,
            clientIpBytes = ourIp,
            protectedBit = !isOpenSession,
        )
        return transmitProtectedVpnMpdu(arpMpdu)
    }

    suspend fun runDiagnosticsPing(targetIpBytes: ByteArray, count: Int = 5): DiagnosticsPingProbeResult? {
        if (!isDataPathReady()) return null
        val ap = currentAp ?: return null
        val ourIp = leasedIpBytes ?: return null
        val rtrMac = routerMacBytes ?: return null
        if (!::txPowerCfg.isInitialized || targetIpBytes.size != 4) return null

        return diagProbeMutex.withLock {
            val pingId = (rng.nextInt() and 0x7FFF) or 0x1800
            val dstIpStr = Mt7601uWpa2CompleteFrames.formatIpv4(targetIpBytes)
            var sent = 0
            var received = 0
            val rtts = mutableListOf<Double>()

            for (i in 1..count.coerceIn(1, 10)) {
                if (!isDataPathReady()) break
                val seq = icmpSeqCounter.getAndIncrement() and 0xFFFF
                val deferred = CompletableDeferred<Mt7601uSessionFrames.IncomingIcmpEchoReply>()
                pendingIcmpKey = Triple(dstIpStr, pingId and 0xFFFF, seq)
                pendingIcmpWaiter = deferred

                val mpdu = Mt7601uSessionFrames.buildProtectedIcmpEchoRequestPayloadMpdu(
                    apBssid = ap.bssidBytes,
                    chipMac = txPowerCfg.chipMac,
                    routerMac = rtrMac,
                    srcIpBytes = ourIp,
                    dstIpBytes = targetIpBytes,
                    id = pingId,
                    seq = seq,
                    payloadLen = 56,
                    protectedBit = !isOpenSession,
                )
                val t0 = System.nanoTime()
                val txOk = submitProtectedTx(mpdu)
                sent++
                if (txOk) {
                    val reply = withTimeoutOrNull(PING_WAIT_MS) { deferred.await() }
                    if (reply != null) {
                        received++
                        rtts += (System.nanoTime() - t0) / 1_000_000.0
                    }
                }
                pendingIcmpWaiter = null
                pendingIcmpKey = null
                delay(30L)
            }
            DiagnosticsPingProbeResult(sent = sent, received = received, rttsMs = rtts)
        }
    }

    suspend fun runDiagnosticsDnsLookup(domain: String = dnsQueryDomain): Pair<Boolean, String>? {
        if (!isDataPathReady()) return null
        val ap = currentAp ?: return null
        val ourIp = leasedIpBytes ?: return null
        val rtrIp = routerIpBytes ?: return null
        val rtrMac = routerMacBytes ?: return null
        val dnsStr = dnsServersList.firstOrNull()
        val dnsIp = dnsStr?.let { Mt7601uWpa2CompleteFrames.parseIpv4Address(it) }
            ?: return false to "No DNS server in DHCP lease"
        if (!::txPowerCfg.isInitialized) return null

        return diagProbeMutex.withLock {
            val dstMac = when {
                dnsIp.contentEquals(rtrIp) -> rtrMac
                isSameSubnet(ourIp, dnsIp, subnetMaskBytes) -> resolveArpMac(ourIp, dnsIp, maxTries = 2) ?: rtrMac
                else -> rtrMac
            }
            val srcPort = 40000 + rng.nextInt(20000)
            val txId = rng.nextInt(0x10000)
            val mpdu = Mt7601uSessionFrames.buildProtectedUdpDnsQueryMpdu(
                apBssid = ap.bssidBytes,
                chipMac = txPowerCfg.chipMac,
                dstMac = dstMac,
                srcIpBytes = ourIp,
                dnsIpBytes = dnsIp,
                srcPort = srcPort,
                txId = txId,
                qname = domain,
                protectedBit = !isOpenSession,
            )
            var reply: Mt7601uSessionFrames.DnsReplyMatch? = null
            for (attempt in 1..2) {
                val deferred = CompletableDeferred<Mt7601uSessionFrames.DnsReplyMatch>()
                pendingDnsKey = txId to srcPort
                pendingDnsWaiter = deferred
                if (submitProtectedTx(mpdu)) {
                    reply = withTimeoutOrNull(DNS_WAIT_MS) { deferred.await() }
                }
                pendingDnsWaiter = null
                pendingDnsKey = null
                if (reply != null) break
            }
            when {
                reply == null -> false to "No reply from $dnsStr (timeout)"
                reply.answersIpv4.isNotEmpty() -> true to "$domain resolved via $dnsStr (${reply.answersIpv4.size} A records)"
                else -> false to "RCODE=${reply.rcode}, 0 records from $dnsStr"
            }
        }
    }

    fun requestDisconnect(reason: String, detached: Boolean = false) {
        if (detached) {
            deviceDetached = true
            SpeedDebugController.recordUsbUnexpectedReset()
        }
        if (disconnectRequested.compareAndSet(false, true)) {
            disconnectReason = reason
        }
        rxLoopRunning = false
        dataTxRunning = false
        vpnListener?.onLinkStateChanged(false)
    }

    suspend fun run(): Mt7601uSessionResult {
        var failureStage: String? = null
        var failureDetail: String? = null
        try {
            openAndPrepareUsb()
            runSessionLifecycleLoop()
        } catch (ce: CancellationException) {
            if (!disconnectRequested.get()) {
                disconnectReason = "Cancelled"
            }
            throw ce
        } catch (e: SessionFailException) {
            failureStage = e.stage
            failureDetail = e.detail
            disconnectReason = "${e.stage}: ${e.detail}"
            if (isAuthOrHandshakeFailureStage(e.stage)) {
                SpeedDebugController.reportDeauthOrHandshakeFailure("${e.stage}: ${e.detail}")
            }
            emitBoth(LogLevel.ERROR, "Step 17a error at ${e.stage}: ${e.detail}", null)
        } catch (e: Exception) {
            failureStage = "SESSION_ERROR"
            failureDetail = e.message ?: e::class.java.simpleName
            disconnectReason = failureDetail
            emitBoth(LogLevel.ERROR, "Step 17a exception: $failureDetail", null)
        } finally {
            runCatching { stopDataTxPipeline() }
            runCatching { stopRxThreadAndDrain() }
            runCatching { stopUrbReaperIfNeeded() }
            runCatching { performHardwareCleanup() }
            runCatching { txExecutor.shutdownNow() }
            runCatching { txExecutor.awaitTermination(300L, TimeUnit.MILLISECONDS) }
            runCatching { zeroSensitiveData() }
            val intfToRelease = claimedInterface
            val connToClose = connection
            claimedInterface = null
            connection = null
            if (connToClose != null && intfToRelease != null) {
                runCatching { connToClose.releaseInterface(intfToRelease) }
            }
            if (connToClose != null) {
                runCatching { connToClose.close() }
            }
        }

        val failed = (failureStage != null && reconnectCount.get() == 0 && connectEstablishedAtMs == null) || macRestoreFailed
        val macZero = macSysCtrlFinal == 0x00000000
        val uptimeSec = computeUptimeSeconds()
        val result = buildFinalResult(
            failed = failed,
            failureReason = if (macRestoreFailed) "MT_MAC_SYS_CTRL restore failed" else failureDetail,
            uptimeSec = uptimeSec,
            macZero = macZero,
        )
        emitStep17aSummary(result)
        publishSnapshot(
            state = SessionConnectionState.IDLE,
            statusText = if (macZero) {
                "Disconnected ($disconnectReason) · MAC_SYS_CTRL=0x00000000"
            } else {
                "Disconnected ($disconnectReason)"
            },
            macZero = macZero,
        )
        return result
    }

    private fun openAndPrepareUsb() {
        val passLen = passphraseBuf.size
        if (passLen != 0 && passLen !in 8..63) {
            throw SessionFailException("PASSPHRASE", "Passphrase must be empty (Open Wi-Fi) or 8..63 chars (got $passLen)")
        }
        if (trimmedSsid.isEmpty()) {
            throw SessionFailException("TARGET_SSID", "Target SSID is empty")
        }
        if (device.interfaceCount == 0) {
            throw SessionFailException("USB_INTERFACE", "148F:7601 has 0 USB interfaces")
        }
        val intf0 = device.getInterface(0)
        val rx = findPktRxInEndpoint(intf0)
        val cmdIn = findCmdRespInEndpoint(intf0)
        val outs = Mt7601uActiveScanner.resolveBulkOutEndpoints(intf0)
        val cmdOut = outs.getOrNull(0)
        val txData = outs.getOrNull(Mt7601uActiveScanner.MT_EP_OUT_AC_BE_IDX)
        val txMgmt = outs.getOrNull(Mt7601uActiveScanner.MT_EP_OUT_AC_VO_IDX)
        if (rx == null || cmdIn == null || outs.size < 5 || cmdOut == null || txMgmt == null) {
            throw SessionFailException("ENDPOINTS", "Missing required MT7601U USB endpoints")
        }
        epRx = rx
        epCmdIn = cmdIn
        epCmdOut = cmdOut
        epTxMgmt = txMgmt
        epTxData = txData ?: txMgmt
        SpeedDebugController.updateUsbEndpointMode(
            rxMaxPacketSize = rx.maxPacketSize,
            txMaxPacketSize = (txData ?: txMgmt).maxPacketSize,
        )

        publishSnapshot(SessionConnectionState.CONNECTING, "Opening USB & checking firmware...")
        val conn = manager.openDevice(device)
            ?: throw SessionFailException("OPEN_DEVICE", "UsbManager.openDevice() returned null")
        connection = conn
        if (!conn.claimInterface(intf0, true)) {
            throw SessionFailException("CLAIM_INTERFACE", "claimInterface(0, force=true) failed")
        }
        claimedInterface = intf0
        stepConn = conn

        val comReg0 = readReg(conn, Mt7601uProtocol.MT_MCU_COM_REG0)
        if (comReg0 != 1) {
            SpeedDebugController.recordUsbUnexpectedReset()
            throw SessionFailException("COM_REG0", "Firmware not running (COM_REG0=${Mt7601uProtocol.formatU32Hex(comReg0)}). Run Step 3 first.")
        }
        val bbpR0 = readBbpSerial(conn, 0)
        if (!Mt7601uBbpInitializer.isBbpVersionReady(bbpR0)) {
            throw SessionFailException("BBP_R0", "BBP R0=0x%02X not ready (run Steps 7-8 first)".format(bbpR0))
        }

        val urbLen = if (Build.VERSION.SDK_INT >= 28) Mt7601uPassiveScanner.MT_RX_URB_SIZE else 16384
        rxBuffer = ByteArray(urbLen)
        drainEp85(conn, epCmdIn)
        drainEp84(conn, epRx, rxBuffer)
        prepareEepromAndSaveRegisters(conn)

        val capLabel = if (unlimitedBackgroundSession) "background unlimited" else "5-min cap"
        emitBoth(
            LogLevel.STEP,
            "Step 17a: Persistent session starting for \"$trimmedSsid\" (HT MCS / OFDM, $capLabel)",
            "Foreground service active | Dedicated RX (EP 0x84) & TX threads | Keepalive=${KEEPALIVE_INTERVAL_MS / 1000}s | No VpnService",
        )
    }

    private fun prepareEepromAndSaveRegisters(conn: UsbDeviceConnection) {
        val resolvedEeprom = if (eepromBytes != null && eepromBytes.size >= Mt7601uEepromReader.MT7601U_EEPROM_SIZE) {
            eepromBytes
        } else {
            readFull256EepromFromEfuse(conn)
        }
        eeCalParams = Mt7601uCalibrator.parseCalibrationEeprom(resolvedEeprom)
        val origAlcCfg0 = readReg(conn, Mt7601uActiveScanner.MT_TX_ALC_CFG_0)
        val txPwrOutcome = Mt7601uActiveScanner.validateAndComputeTxPower(resolvedEeprom, origAlcCfg0)
        txPowerCfg = txPwrOutcome.config
            ?: throw SessionFailException("EEPROM_TX_POWER", txPwrOutcome.errorReason ?: "Invalid EEPROM TX power")

        savedRegs.txAlcCfg0 = origAlcCfg0
        savedRegs.txPwrCfg0to4 = IntArray(5) { idx -> readReg(conn, Mt7601uActiveScanner.MT_TX_PWR_CFG_0 + idx * 4) }
        savedRegs.txPwrCfg7 = readReg(conn, Mt7601uActiveScanner.MT_TX_PWR_CFG_7)
        savedRegs.txPwrCfg9 = readReg(conn, Mt7601uActiveScanner.MT_TX_PWR_CFG_9)
        savedRegs.rxFilter = readReg(conn, Mt7601uPassiveScanner.MT_RX_FILTR_CFG)
        savedRegs.autoRspCfg = readReg(conn, Mt7601uWpa2Authenticator.MT_AUTO_RSP_CFG)
        savedRegs.bssidDw0 = readReg(conn, Mt7601uWpa2Authenticator.MT_MAC_BSSID_DW0)
        savedRegs.bssidDw1 = readReg(conn, Mt7601uWpa2Authenticator.MT_MAC_BSSID_DW1)
        savedRegs.bkoffSlotCfg = readReg(conn, Mt7601uWpa2Authenticator.MT_BKOFF_SLOT_CFG)
        savedRegs.legacyBasicRate = readReg(conn, Mt7601uWpa2Authenticator.MT_LEGACY_BASIC_RATE)
        savedRegs.htFbkCfg0 = readReg(conn, Mt7601uWpa2Authenticator.MT_HT_FBK_CFG0)
        savedRegs.htFbkCfg1 = readReg(conn, Mt7601uWpa2Authenticator.MT_HT_FBK_CFG1)
        savedRegs.lgFbkCfg0 = readReg(conn, Mt7601uWpa2Authenticator.MT_LG_FBK_CFG0)
        savedRegs.lgFbkCfg1 = readReg(conn, Mt7601uWpa2Authenticator.MT_LG_FBK_CFG1)
        savedRegs.protCfg0to5 = IntArray(6) { idx -> readReg(conn, Mt7601uMacInitializer.MT_CCK_PROT_CFG + idx * 4) }
        savedRegs.wcidDrop0 = readReg(conn, Mt7601uWpa2Authenticator.MT_WCID_DROP_0)
        savedRegs.wcid1AddrDw0 = readReg(conn, Mt7601uWpa2Authenticator.MT_WCID_1_ADDR_DW0)
        savedRegs.wcid1AddrDw1 = readReg(conn, Mt7601uWpa2Authenticator.MT_WCID_1_ADDR_DW1)
        savedRegs.wcid1Attr = readReg(conn, Mt7601uWpa2Connector.wcidAttrAddr(Mt7601uWpa2Connector.STA_WCID))
        savedRegs.wcid126Attr = readReg(conn, Mt7601uWpa2Connector.wcidAttrAddr(Mt7601uWpa2Connector.GROUP_WCID_0))
        savedRegs.skeyMode0 = readReg(conn, Mt7601uWpa2Connector.skeyModeAddr(Mt7601uWpa2Connector.VIF_IDX_0))
        savedRegs.agcSave = readBbpSerial(conn, 66)
        savedRegs.maxLenCfg = readReg(conn, Mt7601uMacInitializer.MT_MAX_LEN_CFG)
        savedRegs.edcaCfgAc0 = readReg(conn, MT_EDCA_CFG_AC0)
    }

    private suspend fun runSessionLifecycleLoop() {
        while (!disconnectRequested.get() && System.currentTimeMillis() < effectiveDeadlineMs()) {
            val attemptIdx = reconnectCount.get()
            if (attemptIdx > 0) {
                emitBoth(LogLevel.WARN, "Step 17a: Reconnecting (attempt #$attemptIdx)...", null)
                publishSnapshot(SessionConnectionState.RECONNECTING, "Reconnecting (#$attemptIdx)...")
            } else {
                publishSnapshot(SessionConnectionState.CONNECTING, "Scanning for \"$trimmedSsid\"...")
            }

            establishAssociationAndLease()
            if (disconnectRequested.get() || System.currentTimeMillis() >= effectiveDeadlineMs()) break

            val dropReason = maintainConnectedSession()
            if (disconnectRequested.get()) break
            if (System.currentTimeMillis() >= effectiveDeadlineMs()) {
                disconnectReason = capReachedReason()
                disconnectRequested.set(true)
                break
            }

            reconnectCount.incrementAndGet()
            lastDropReason = dropReason
            emitBoth(LogLevel.WARN, "Step 17a: Connection lost ($dropReason)", null)
            if (exitOnDropForSupervisor) {
                disconnectReason = dropReason
                break
            }
            teardownLinkForReconnect()
            delay(500L)
        }
        if (System.currentTimeMillis() >= effectiveDeadlineMs() && !disconnectRequested.get()) {
            disconnectReason = capReachedReason()
        }
    }

    private suspend fun establishAssociationAndLease() {
        pendingDeauthReason = null
        val (ap, staRsnIe) = discoverTargetAp()
        currentAp = ap
        val isOpen = staRsnIe == null
        isOpenSession = isOpen

        configureStationHardware(ap)
        performOpenAuthSync(ap)
        performRsnAssocWithOfdmSync(ap, staRsnIe)
        if (!isOpen && staRsnIe != null) {
            val ptk = performFourWayHandshakeAndInstallKeys(ap, staRsnIe)
            currentPtk = ptk
        } else {
            currentPtk = null
            ptkInstalled = false
            gtkInstalled = false
            emitBoth(
                LogLevel.INFO,
                "Step 17a: Open Wi-Fi associated (\"${ap.ssid}\" ch=${ap.channel}) — skipping WPA2 handshake, requesting DHCP",
                null,
            )
            publishSnapshot(SessionConnectionState.CONNECTING, "Associated (Open Wi-Fi) -> DHCP...")
        }

        startRxThread()

        if (!acquireDhcpLease()) {
            throw SessionFailException("DHCP_LEASE", "Failed to obtain DHCP lease")
        }
        val ipBytes = leasedIpBytes ?: throw SessionFailException("DHCP_IP", "Missing leased IP")
        val rtrIp = routerIpBytes ?: throw SessionFailException("ROUTER_IP", "Missing router IP in DHCP ACK")

        val learnedRouterMac = resolveArpMac(ipBytes, rtrIp, maxTries = 3)
            ?: throw SessionFailException("ROUTER_ARP", "Router ARP timed out for ${routerIpStr}")
        routerMacBytes = learnedRouterMac
        routerMacStr = Mt7601uDhcpPingFrames.formatMac(learnedRouterMac)
        cachedVpnLinkInfo = null

        if (connectEstablishedAtMs == null) {
            connectEstablishedAtMs = System.currentTimeMillis()
        }
        SpeedDebugController.clearDeauthOrHandshakeFailure()
        emitBoth(
            LogLevel.SUCCESS,
            "Step 17a: Connected to \"${ap.ssid}\" ch=${ap.channel} IP=${leasedIpStr} GW=${routerIpStr} (${routerMacStr}) TX=${rateController.currentMbps()} Mbps (${rateController.currentPhyLabel()})",
            null,
        )
        publishSnapshot(
            SessionConnectionState.CONNECTED,
            "Connected ${leasedIpStr ?: ""} · ${rateController.currentMbps()} Mbps (${rateController.currentPhyLabel()})",
        )
        vpnListener?.onLinkStateChanged(true)
    }

    private suspend fun maintainConnectedSession(): String {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val workerJob = scope.launch { processRxAsyncEvents() }
        try {
            sendAddbaRequestIfNeeded()
            if (!initialProbesRan) {
                initialProbesRan = true
                runInitialValidationProbes()
            }

            val connectedEnterMs = System.currentTimeMillis()
            lastAnyRxAtMs = connectedEnterMs
            lastApBeaconAtMs = connectedEnterMs

            var lastKeepaliveMs = connectedEnterMs
            var lastSnapshotMs = 0L

            while (!disconnectRequested.get() && System.currentTimeMillis() < effectiveDeadlineMs()) {
                pendingDeauthReason?.let { reason ->
                    SpeedDebugController.reportDeauthOrHandshakeFailure("AP Deauth/Disassoc (reason=$reason)")
                    return "AP Deauth/Disassoc (reason=$reason)"
                }
                if (!rxLoopRunning) {
                    return rxStopReason ?: "RX thread stopped"
                }

                val now = System.currentTimeMillis()
                if (now - lastApBeaconAtMs >= BEACON_LOSS_TIMEOUT_MS) {
                    return "No beacons from AP for ${BEACON_LOSS_TIMEOUT_MS / 1000L}s"
                }
                if (now - lastAnyRxAtMs >= NO_RX_TIMEOUT_MS) {
                    return "No RX frames for ${NO_RX_TIMEOUT_MS / 1000L}s"
                }
                val connStart = connectEstablishedAtMs
                if (!linkStayedUp60s && connStart != null && now - connStart >= LINK_HOLD_GOAL_MS) {
                    linkStayedUp60s = true
                    emitBoth(LogLevel.SUCCESS, "Step 17a: Link stayed up >= 60 s!", null)
                }

                if (now - lastKeepaliveMs >= KEEPALIVE_INTERVAL_MS) {
                    sendNullKeepalive()
                    lastKeepaliveMs = now
                }

                if (now >= nextRenewAtMs) {
                    val renewed = attemptDhcpRenewal()
                    if (!renewed) {
                        return "DHCP renewal failed"
                    }
                }

                if (now - lastSnapshotMs >= 1000L) {
                    SpeedDebugController.tickMbpsWindow(now)
                    publishSnapshot(
                        SessionConnectionState.CONNECTED,
                        "Connected ${leasedIpStr ?: ""} · ${rateController.currentMbps()} Mbps (${rateController.currentPhyLabel()}) · up ${computeUptimeSeconds()}s",
                    )
                    lastSnapshotMs = now
                }
                delay(200L)
            }
            return disconnectReason
        } finally {
            workerJob.cancel()
        }
    }

    private suspend fun CoroutineScope.processRxAsyncEvents() {
        while (isActive && !disconnectRequested.get()) {
            val ev = rxAsyncQueue.receiveCatching().getOrNull() ?: break
            when (ev) {
                is Mt7601uSessionFrames.SessionRxEvent.GroupM1 -> {
                    runCatching { handleIncomingGroupM1(ev.eapol) }
                        .onFailure {
                            ev.eapol.zeroSensitive()
                            emitBoth(LogLevel.WARN, "Group M1 error: ${it.message}", null)
                        }
                }
                is Mt7601uSessionFrames.SessionRxEvent.ArpRequestForUs -> {
                    runCatching { handleIncomingArpRequest(ev.req) }
                        .onFailure { emitBoth(LogLevel.WARN, "ARP reply TX error: ${it.message}", null) }
                }
                is Mt7601uSessionFrames.SessionRxEvent.AddbaRequest -> {
                    runCatching { handleIncomingAddbaRequest(ev.info) }
                        .onFailure { fullLog(LogLevel.WARN, "ADDBA Req handle error: ${it.message}", null) }
                }
                is Mt7601uSessionFrames.SessionRxEvent.AddbaResponse -> {
                    runCatching { handleIncomingAddbaResponse(ev.info) }
                        .onFailure { fullLog(LogLevel.WARN, "ADDBA Resp handle error: ${it.message}", null) }
                }
                is Mt7601uSessionFrames.SessionRxEvent.Delba -> {
                    runCatching { handleIncomingDelba(ev.info) }
                        .onFailure { fullLog(LogLevel.WARN, "DELBA handle error: ${it.message}", null) }
                }
                else -> Unit
            }
        }
    }

    private fun sendAddbaRequestIfNeeded() {
        val ap = currentAp ?: return
        val s = SpeedDebugController.currentSettings()
        if (addbaReqSent || !s.ampduAggregationEnabled || !s.htRatesEnabled || !ap.apSupportsHt || !rateController.isUsingHt()) {
            return
        }
        addbaReqSent = true
        val dialog = addbaDialogCounter.getAndIncrement() and 0xFF
        val mpdu = Mt7601uSessionFrames.buildAddbaRequestMpdu(
            apBssid = ap.bssidBytes,
            chipMac = txPowerCfg.chipMac,
            dialogToken = dialog,
            tid = 0,
            bufSize = 16,
            amsduSupported = true,
            startSeqNum = 0,
        )
        val pkt = Mt7601uMgmtFrames.buildTxPacketWithAck(
            mpdu = mpdu,
            wcid = Mt7601uWpa2Connector.STA_WCID,
            pktId = nextPktId(),
        )
        if (sendBulkTxAndUpdateRate(pkt, priority = Mt7601uVpnPackets.TxPacketPriority.SMALL_CONTROL)) {
            fullLog(LogLevel.INFO, "Step 17a: Sent ADDBA Request (TID=0, win=16)", null)
        }
    }

    private fun handleIncomingAddbaRequest(info: Mt7601uSessionFrames.AddbaRequestInfo) {
        val ap = currentAp ?: return
        val s = SpeedDebugController.currentSettings()
        val accept = s.ampduAggregationEnabled && rateController.isUsingHt() && info.tid in 0..7
        if (accept) {
            val newMask = wcid1BaMask or (1 shl (16 + info.tid))
            synchronized(ctrlLock) {
                val baseDw1 = Mt7601uMgmtFrames.macBytesToBssidDw1(ap.bssidBytes) and 0xFFFF
                writeReg32(stepConn, Mt7601uWpa2Authenticator.MT_WCID_1_ADDR_DW1, baseDw1 or newMask)
            }
            wcid1BaMask = newMask
            ampduRxActive = true
        }
        val respMpdu = Mt7601uSessionFrames.buildAddbaResponseMpdu(
            apBssid = ap.bssidBytes,
            chipMac = txPowerCfg.chipMac,
            dialogToken = info.dialogToken,
            statusCode = if (accept) 0 else 37,
            tid = info.tid,
            bufSize = if (accept) info.bufSize.coerceIn(1, 64) else 0,
            amsduSupported = info.amsduSupported,
        )
        val pkt = Mt7601uMgmtFrames.buildTxPacketWithAck(
            mpdu = respMpdu,
            wcid = Mt7601uWpa2Connector.STA_WCID,
            pktId = nextPktId(),
        )
        sendBulkTxAndUpdateRate(pkt, priority = Mt7601uVpnPackets.TxPacketPriority.SMALL_CONTROL)
        SpeedDebugController.updateAmpduStatus(ampduTxActive, ampduTxWindow, ampduRxActive)
        fullLog(
            LogLevel.INFO,
            "Step 17a: AP ADDBA Req TID=${info.tid} buf=${info.bufSize} -> ${if (accept) "ACCEPTED" else "DECLINED"}",
            null,
        )
    }

    private fun handleIncomingAddbaResponse(info: Mt7601uSessionFrames.AddbaResponseInfo) {
        if (info.tid != 0) return
        val s = SpeedDebugController.currentSettings()
        if (info.statusCode == 0 && s.ampduAggregationEnabled && rateController.isUsingHt()) {
            ampduTxActive = true
            ampduTxWindow = info.bufSize.coerceIn(1, 32)
            fullLog(LogLevel.SUCCESS, "Step 17a: TX A-MPDU Block Ack active (TID=0, win=$ampduTxWindow)", null)
        } else {
            ampduTxActive = false
            ampduTxWindow = 0
            fullLog(LogLevel.INFO, "Step 17a: AP ADDBA Resp status=${info.statusCode} (A-MPDU TX off)", null)
        }
        SpeedDebugController.updateAmpduStatus(ampduTxActive, ampduTxWindow, ampduRxActive)
    }

    private fun handleIncomingDelba(info: Mt7601uSessionFrames.DelbaInfo) {
        val ap = currentAp ?: return
        if (info.isInitiator) {
            if (info.tid in 0..7) {
                val newMask = wcid1BaMask and (1 shl (16 + info.tid)).inv()
                synchronized(ctrlLock) {
                    val baseDw1 = Mt7601uMgmtFrames.macBytesToBssidDw1(ap.bssidBytes) and 0xFFFF
                    writeReg32(stepConn, Mt7601uWpa2Authenticator.MT_WCID_1_ADDR_DW1, baseDw1 or newMask)
                }
                wcid1BaMask = newMask
                ampduRxActive = newMask != 0
            }
        } else if (info.tid == 0) {
            ampduTxActive = false
            ampduTxWindow = 0
        }
        SpeedDebugController.updateAmpduStatus(ampduTxActive, ampduTxWindow, ampduRxActive)
        fullLog(LogLevel.INFO, "Step 17a: DELBA TID=${info.tid} init=${info.isInitiator} reason=${info.reasonCode}", null)
    }

    private suspend fun runInitialValidationProbes() {
        val ap = currentAp ?: return
        val ourIp = leasedIpBytes ?: return
        val rtrIp = routerIpBytes ?: return
        val rtrMac = routerMacBytes ?: return
        val pingId = (rng.nextInt() and 0x7FFF) or 0x1700

        emitBoth(
            LogLevel.STEP,
            "Step 17a: Running 10x 1000B pings to router (${routerIpStr}), 10x 1000B pings to 8.8.8.8, and 1x UDP DNS query...",
            null,
        )

        val (rSent, rReplies, rRtts) = run1000BytePings(ap, rtrMac, ourIp, rtrIp, pingId)
        routerPingSent = rSent
        routerPingReplies = rReplies
        routerPingRttsMs.clear()
        routerPingRttsMs.addAll(rRtts)

        val (pSent, pReplies, pRtts) = run1000BytePings(ap, rtrMac, ourIp, Mt7601uDhcpPingFrames.PUBLIC_DNS_IPV4, pingId + 1)
        publicPingSent = pSent
        publicPingReplies = pReplies
        publicPingRttsMs.clear()
        publicPingRttsMs.addAll(pRtts)
        publicPingNote = if (pReplies == 0) "no reply (router may have no internet)" else null

        runUdpDnsQueryProbe(ap, ourIp, rtrIp, rtrMac)
    }

    private suspend fun run1000BytePings(
        ap: Mt7601uWpa2Frames.Wpa2ApCandidate,
        dstMac: ByteArray,
        srcIp: ByteArray,
        dstIp: ByteArray,
        icmpId: Int,
    ): Triple<Int, Int, List<Double>> {
        var sent = 0
        var replies = 0
        val rtts = mutableListOf<Double>()
        val dstIpStr = Mt7601uWpa2CompleteFrames.formatIpv4(dstIp)

        for (seq in 1..PING_COUNT_17A) {
            if (disconnectRequested.get() || pendingDeauthReason != null || System.currentTimeMillis() >= effectiveDeadlineMs()) break
            val curSeq = icmpSeqCounter.getAndIncrement() and 0xFFFF
            val deferred = CompletableDeferred<Mt7601uSessionFrames.IncomingIcmpEchoReply>()
            pendingIcmpKey = Triple(dstIpStr, icmpId and 0xFFFF, curSeq)
            pendingIcmpWaiter = deferred

            val mpdu = Mt7601uSessionFrames.buildProtectedIcmpEchoRequestPayloadMpdu(
                apBssid = ap.bssidBytes,
                chipMac = txPowerCfg.chipMac,
                routerMac = dstMac,
                srcIpBytes = srcIp,
                dstIpBytes = dstIp,
                id = icmpId,
                seq = curSeq,
                payloadLen = PING_PAYLOAD_BYTES_17A,
                protectedBit = !isOpenSession,
            )
            val t0 = System.nanoTime()
            val txOk = submitProtectedTx(mpdu)
            sent++
            if (txOk) {
                val reply = withTimeoutOrNull(PING_WAIT_MS) { deferred.await() }
                if (reply != null) {
                    val rttMs = (System.nanoTime() - t0) / 1_000_000.0
                    replies++
                    rtts += rttMs
                }
            }
            pendingIcmpWaiter = null
            pendingIcmpKey = null
            delay(40L)
        }
        emitBoth(
            if (replies > 0) LogLevel.SUCCESS else LogLevel.WARN,
            "Step 17a: 1000B Ping $dstIpStr => $replies/$sent replies (TX=${rateController.currentMbps()} Mbps)",
            if (rtts.isNotEmpty()) "RTT avg=${"%.1f".format(Locale.US, rtts.average())}ms" else null,
        )
        return Triple(sent, replies, rtts)
    }

    private suspend fun runUdpDnsQueryProbe(
        ap: Mt7601uWpa2Frames.Wpa2ApCandidate,
        ourIp: ByteArray,
        rtrIp: ByteArray,
        rtrMac: ByteArray,
    ) {
        val dnsStr = dnsServersList.firstOrNull()
        val dnsIp = dnsStr?.let { Mt7601uWpa2CompleteFrames.parseIpv4Address(it) }
        if (dnsStr == null || dnsIp == null) {
            dnsServerUsed = null
            dnsQueryResult = "skipped (no DNS server in DHCP lease)"
            return
        }
        dnsServerUsed = dnsStr

        val dstMac = when {
            dnsIp.contentEquals(rtrIp) -> rtrMac
            isSameSubnet(ourIp, dnsIp, subnetMaskBytes) -> resolveArpMac(ourIp, dnsIp, maxTries = 2) ?: rtrMac
            else -> rtrMac
        }

        val srcPort = 40000 + rng.nextInt(20000)
        val txId = rng.nextInt(0x10000)
        val mpdu = Mt7601uSessionFrames.buildProtectedUdpDnsQueryMpdu(
            apBssid = ap.bssidBytes,
            chipMac = txPowerCfg.chipMac,
            dstMac = dstMac,
            srcIpBytes = ourIp,
            dnsIpBytes = dnsIp,
            srcPort = srcPort,
            txId = txId,
            qname = dnsQueryDomain,
            protectedBit = !isOpenSession,
        )

        var reply: Mt7601uSessionFrames.DnsReplyMatch? = null
        for (attempt in 1..2) {
            val deferred = CompletableDeferred<Mt7601uSessionFrames.DnsReplyMatch>()
            pendingDnsKey = txId to srcPort
            pendingDnsWaiter = deferred
            if (submitProtectedTx(mpdu)) {
                reply = withTimeoutOrNull(DNS_WAIT_MS) { deferred.await() }
            }
            pendingDnsWaiter = null
            pendingDnsKey = null
            if (reply != null) break
        }

        dnsQueryResult = if (reply == null) {
            "no reply from $dnsStr (timeout)"
        } else if (reply.answersIpv4.isNotEmpty()) {
            "OK ($dnsQueryDomain -> ${reply.answersIpv4.joinToString(", ")}, RCODE=${reply.rcode}, server=$dnsStr)"
        } else {
            "reply RCODE=${reply.rcode}, 0 A records (server=$dnsStr)"
        }
        emitBoth(if (reply != null) LogLevel.SUCCESS else LogLevel.WARN, "Step 17a UDP DNS: $dnsQueryResult", null)
    }

    private fun isSameSubnet(a: ByteArray, b: ByteArray, mask: ByteArray?): Boolean {
        val m = mask ?: return false
        if (a.size != 4 || b.size != 4 || m.size != 4) return false
        for (i in 0 until 4) {
            if ((a[i].toInt() and m[i].toInt()) != (b[i].toInt() and m[i].toInt())) return false
        }
        return true
    }

    private suspend fun acquireDhcpLease(): Boolean {
        val ap = currentAp ?: return false
        currentXid = rng.nextInt()
        val discoverMpdu = Mt7601uDhcpFrames.buildProtectedDhcpDiscoverMpdu(
            apBssid = ap.bssidBytes,
            chipMac = txPowerCfg.chipMac,
            xid = currentXid,
            protectedBit = !isOpenSession,
        )
        var offer: Mt7601uDhcpFrames.DhcpOfferMatch? = null

        for (tryIdx in 1..Mt7601uDhcpPingClient.MAX_DISCOVER_TRIES) {
            if (disconnectRequested.get() || pendingDeauthReason != null) return false
            val deferred = CompletableDeferred<Mt7601uDhcpFrames.DhcpOfferMatch>()
            pendingDhcpOfferXid = currentXid
            pendingDhcpOfferWaiter = deferred
            submitProtectedTx(discoverMpdu)
            offer = withTimeoutOrNull(Mt7601uDhcpPingClient.DHCP_WAIT_MS) { deferred.await() }
            pendingDhcpOfferWaiter = null
            if (offer != null) break
        }
        if (offer == null) return false

        val offeredIpBytes = Mt7601uWpa2CompleteFrames.parseIpv4Address(offer.offeredIp) ?: return false
        val offerServerBytes = offer.serverId?.let { Mt7601uWpa2CompleteFrames.parseIpv4Address(it) }
        val reqMpdu = Mt7601uDhcpPingFrames.buildProtectedDhcpRequestMpdu(
            apBssid = ap.bssidBytes,
            chipMac = txPowerCfg.chipMac,
            xid = currentXid,
            offeredIpBytes = offeredIpBytes,
            serverIdBytes = offerServerBytes,
            protectedBit = !isOpenSession,
        )

        var ack: Mt7601uSessionFrames.SessionDhcpReply? = null
        for (tryIdx in 1..Mt7601uDhcpPingClient.MAX_REQUEST_TRIES) {
            if (disconnectRequested.get() || pendingDeauthReason != null) return false
            val deferred = CompletableDeferred<Mt7601uSessionFrames.SessionDhcpReply>()
            pendingDhcpReplyXid = currentXid
            pendingDhcpReplyWaiter = deferred
            submitProtectedTx(reqMpdu)
            val reply = withTimeoutOrNull(Mt7601uDhcpPingClient.DHCP_WAIT_MS) { deferred.await() }
            pendingDhcpReplyWaiter = null
            if (reply != null) {
                if (reply.msgType == Mt7601uDhcpPingFrames.DHCP_MSG_NAK) {
                    emitBoth(LogLevel.WARN, "Step 17a: DHCP NAK (${reply.nakMessage ?: "no msg"})", null)
                    return false
                }
                ack = reply
                break
            }
        }
        if (ack == null) return false

        applyDhcpAckLease(ack, offer)
        return leasedIpBytes != null && routerIpBytes != null
    }

    private suspend fun attemptDhcpRenewal(): Boolean {
        val ap = currentAp ?: return false
        val ipBytes = leasedIpBytes ?: return false
        val renewXid = rng.nextInt()
        val renewMpdu = Mt7601uSessionFrames.buildProtectedDhcpRenewMpdu(
            apBssid = ap.bssidBytes,
            chipMac = txPowerCfg.chipMac,
            dstMac = routerMacBytes,
            serverIpBytes = serverIdBytes,
            clientIpBytes = ipBytes,
            xid = renewXid,
            protectedBit = !isOpenSession,
        )

        for (tryIdx in 1..3) {
            if (disconnectRequested.get() || pendingDeauthReason != null) return false
            val deferred = CompletableDeferred<Mt7601uSessionFrames.SessionDhcpReply>()
            pendingDhcpReplyXid = renewXid
            pendingDhcpReplyWaiter = deferred
            submitProtectedTx(renewMpdu)
            val reply = withTimeoutOrNull(Mt7601uDhcpPingClient.DHCP_WAIT_MS) { deferred.await() }
            pendingDhcpReplyWaiter = null
            if (reply != null) {
                if (reply.msgType == Mt7601uDhcpPingFrames.DHCP_MSG_NAK) {
                    emitBoth(LogLevel.WARN, "Step 17a: DHCP renewal NAK", null)
                    return false
                }
                applyDhcpAckLease(reply, null)
                val renewals = dhcpRenewalsCompleted.incrementAndGet()
                emitBoth(LogLevel.SUCCESS, "Step 17a: DHCP lease renewed (#$renewals) IP=$leasedIpStr T1=${t1Sec}s", null)
                return true
            }
        }
        return false
    }

    private fun applyDhcpAckLease(
        ack: Mt7601uSessionFrames.SessionDhcpReply,
        fallbackOffer: Mt7601uDhcpFrames.DhcpOfferMatch?,
    ) {
        val ipStr = ack.leasedIp ?: fallbackOffer?.offeredIp
        leasedIpStr = ipStr
        leasedIpBytes = ipStr?.let { Mt7601uWpa2CompleteFrames.parseIpv4Address(it) }
        val srvStr = ack.serverId ?: fallbackOffer?.serverId
        serverIdStr = srvStr
        serverIdBytes = srvStr?.let { Mt7601uWpa2CompleteFrames.parseIpv4Address(it) }
        val maskStr = ack.subnetMask ?: fallbackOffer?.subnetMask
        subnetMaskStr = maskStr
        subnetMaskBytes = maskStr?.let { Mt7601uWpa2CompleteFrames.parseIpv4Address(it) }
        val rtrStr = ack.routers.firstOrNull() ?: fallbackOffer?.routers?.split(',')?.firstOrNull()?.trim()
        routerIpStr = rtrStr
        routerIpBytes = rtrStr?.let { Mt7601uWpa2CompleteFrames.parseIpv4Address(it) }
        val ackDns = ack.dnsServers.ifEmpty {
            fallbackOffer?.dnsServers?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        }
        dnsServersList = ackDns
        val lease = ack.leaseTimeSec ?: fallbackOffer?.leaseTimeSec ?: 3600L
        leaseTimeSec = lease
        val computedT1 = (ack.t1RenewalSec ?: (lease / 2L)).coerceAtLeast(MIN_T1_RENEW_SEC)
        t1Sec = computedT1
        nextRenewAtMs = System.currentTimeMillis() + (computedT1 * 1000L)
        cachedVpnLinkInfo = null
    }

    private suspend fun resolveArpMac(
        srcIpBytes: ByteArray,
        targetIpBytes: ByteArray,
        maxTries: Int,
    ): ByteArray? {
        val ap = currentAp ?: return null
        val targetIpStr = Mt7601uWpa2CompleteFrames.formatIpv4(targetIpBytes)
        val arpMpdu = Mt7601uWpa2CompleteFrames.buildProtectedArpProbeMpdu(
            apBssid = ap.bssidBytes,
            chipMac = txPowerCfg.chipMac,
            targetIpBytes = targetIpBytes,
            clientIpBytes = srcIpBytes,
            protectedBit = !isOpenSession,
        )
        for (tryIdx in 1..maxTries) {
            if (disconnectRequested.get() || pendingDeauthReason != null) return null
            val deferred = CompletableDeferred<Mt7601uDhcpPingFrames.RouterArpReplyMatch>()
            pendingArpTargetIp = targetIpStr
            pendingArpWaiter = deferred
            submitProtectedTx(arpMpdu)
            val match = withTimeoutOrNull(Mt7601uDhcpPingClient.ARP_WAIT_MS) { deferred.await() }
            pendingArpWaiter = null
            pendingArpTargetIp = null
            if (match != null) return match.routerMac
        }
        return null
    }

    private fun handleIncomingArpRequest(req: Mt7601uSessionFrames.IncomingArpRequest) {
        val ap = currentAp ?: return
        val ourIp = leasedIpBytes ?: return
        val replyMpdu = Mt7601uSessionFrames.buildProtectedArpReplyMpdu(
            apBssid = ap.bssidBytes,
            chipMac = txPowerCfg.chipMac,
            requesterMac = req.senderMac,
            requesterIpBytes = req.senderIp,
            ourIpBytes = ourIp,
            protectedBit = !isOpenSession,
        )
        if (submitProtectedTx(replyMpdu)) {
            val count = arpRepliesSent.incrementAndGet()
            fullLog(LogLevel.TX, "Step 17a: Answered ARP request #$count for ${leasedIpStr}", null)
        }
    }

    private fun handleIncomingGroupM1(groupM1: Mt7601uWpa2Frames.ParsedEapolKey) {
        val ap = currentAp ?: return
        val ptk = currentPtk ?: return
        try {
            if (!Mt7601uWpa2CompleteFrames.verifyEapolMic(ptk.kck, groupM1)) {
                emitBoth(LogLevel.WARN, "Step 17a: Group M1 MIC verification failed — ignoring", null)
                return
            }
            val newGtk = Mt7601uWpa2CompleteFrames.extractGtkFromEncryptedKeyData(ptk.kek, groupM1)
                ?: run {
                    emitBoth(LogLevel.WARN, "Step 17a: Group M1 missing valid GTK KDE", null)
                    return
                }
            val cipher = if (newGtk.gtkBytes.size == 32) {
                Mt7601uWpa2Connector.MT_CIPHER_TKIP
            } else {
                Mt7601uWpa2Connector.MT_CIPHER_AES_CCMP
            }
            try {
                synchronized(ctrlLock) {
                    installGroupKey(
                        conn = stepConn,
                        vifIdx = Mt7601uWpa2Connector.VIF_IDX_0,
                        groupWcid = Mt7601uWpa2Connector.GROUP_WCID_0,
                        keyBytes = newGtk.gtkBytes,
                        keyIdx = newGtk.keyId,
                        cipher = cipher,
                    )
                }
                installedGtkKeyIds += newGtk.keyId
                gtkInstalled = true
            } finally {
                newGtk.zeroSensitive()
            }

            val gm2Mpdu = Mt7601uWpa2CompleteFrames.buildEapolGroupM2Mpdu(
                apBssid = ap.bssidBytes,
                chipMac = txPowerCfg.chipMac,
                eapolVersion = groupM1.eapolVersion,
                replayCounter = groupM1.replayCounter,
                kck = ptk.kck,
                protectedBit = true,
            )
            try {
                if (submitProtectedTx(gm2Mpdu)) {
                    val count = groupRekeysHandled.incrementAndGet()
                    emitBoth(
                        LogLevel.SUCCESS,
                        "Step 17a: Group-key rekey #$count handled (keyId=${newGtk.keyId}) -> Group M2 sent",
                        null,
                    )
                }
            } finally {
                gm2Mpdu.fill(0)
            }
        } finally {
            groupM1.zeroSensitive()
        }
    }

    private fun sendNullKeepalive() {
        val ap = currentAp ?: return
        val nullMpdu = Mt7601uSessionFrames.buildNullDataKeepaliveMpdu(ap.bssidBytes, txPowerCfg.chipMac)
        val rc = rateController.currentRateCtl()
        val pid = rateController.currentPktId()
        lastTxRateCtl.set(rc)
        val pkt = Mt7601uMgmtFrames.buildTxPacketWithAck(
            mpdu = nullMpdu,
            hdrLen = 24,
            rateCtl = rc,
            wcid = Mt7601uWpa2Connector.STA_WCID,
            pktId = pid,
            wiv = true,
        )
        if (sendBulkTxAndUpdateRate(pkt, priority = Mt7601uVpnPackets.TxPacketPriority.SMALL_CONTROL)) {
            val count = keepalivesSent.incrementAndGet()
            fullLog(LogLevel.TX, "Step 17a: Keepalive Null-Data #$count (${rateController.currentMbps()} Mbps)", null)
        }
    }

    private fun submitProtectedTx(mpdu: ByteArray): Boolean {
        val priority = Mt7601uVpnPackets.classifyProtectedMpduPriority(mpdu)
        val rc = rateController.currentRateCtl()
        val pid = rateController.currentPktId()
        lastTxRateCtl.set(rc)
        val (hdrLen, ackCtl, flags) = buildTxPacketParams(mpdu)
        val pkt = Mt7601uWpa2CompleteFrames.buildProtectedTxPacketWithAck(
            mpdu = mpdu,
            hdrLen = hdrLen,
            wcid = Mt7601uWpa2Connector.STA_WCID,
            pktId = pid,
            rateCtl = rc,
            ackCtl = ackCtl,
            wiv = isOpenSession,
            flags = flags,
        )
        return sendBulkTxAndUpdateRate(pkt, priority = priority)
    }

    private fun isAuthOrHandshakeFailureStage(stage: String): Boolean =
        stage == "AUTH" ||
            stage == "ASSOC" ||
            stage == "DEAUTH" ||
            stage == "M1_TIMEOUT" ||
            stage == "M3_TIMEOUT" ||
            stage == "M3_MIC" ||
            stage == "M4_ACK" ||
            stage == "GTK_UNWRAP"

    private fun isPacketDnsOrControl(pkt: ByteArray): Boolean {
        // TXINFO(4) + TXWI(20) + 802.11 hdr(24, or 26+2=28 for QoS) + LLC/SNAP(8) + IPv4(20)
        if (pkt.size < 56) return true
        val isQosData = (pkt[24].toInt() and 0x8C) == 0x88
        val llcOff = 24 + (if (isQosData) 28 else 24)
        if (pkt.size < llcOff + 8) return true
        val etherType = ((pkt[llcOff + 6].toInt() and 0xFF) shl 8) or (pkt[llcOff + 7].toInt() and 0xFF)
        if (etherType == 0x0806 || etherType == 0x888E) return true
        if (etherType == 0x0800) {
            val ipOff = llcOff + 8
            val avail = pkt.size - ipOff
            val ipTotalLen = if (avail >= 4) {
                ((pkt[ipOff + 2].toInt() and 0xFF) shl 8) or (pkt[ipOff + 3].toInt() and 0xFF)
            } else {
                avail
            }
            val effectiveLen = if (ipTotalLen in 20..avail) ipTotalLen else avail
            return Mt7601uVpnPackets.isCriticalNonDroppableIpv4(pkt, offset = ipOff, len = effectiveLen)
        }
        return false
    }

    private fun enqueueDataTxPacket(
        pkt: ByteArray,
        priority: Mt7601uVpnPackets.TxPacketPriority,
        ackDeferred: CompletableDeferred<Boolean>?,
    ): Boolean {
        if (disconnectRequested.get()) return false
        ensureDataTxPipelineStarted()
        val isCritical = ackDeferred != null ||
            priority == Mt7601uVpnPackets.TxPacketPriority.TCP_ACK ||
            isPacketDnsOrControl(pkt)
        val targetQueue = if (isCritical) urgentTxQueue else dataTxQueue
        val item = TxQueueItem(pkt = pkt, priority = priority, ackDeferred = ackDeferred, isDataRate = true)
        val outcome = targetQueue.offer(item, priority = priority)
        SpeedDebugController.recordQueueDepth(dataTxQueue.size() + urgentTxQueue.size())
        if (outcome.evictedOldest) {
            vpnTxQueueFullDrops.incrementAndGet()
            SpeedDebugController.recordTxQueueFullDrops(1)
        }
        if (!outcome.accepted) {
            vpnTxQueueFullDrops.incrementAndGet()
            SpeedDebugController.recordTxQueueFullDrops(1)
            if (isCritical) {
                SpeedDebugController.recordTxAckOrDnsDrops(1)
            }
            return false
        }
        return true
    }

    private fun ensureDataTxPipelineStarted() {
        if (dataTxRunning) return
        synchronized(txPipelineLock) {
            if (dataTxRunning || disconnectRequested.get()) return
            val bulkEndpoint = epTxData ?: epTxMgmt
            freeTxUrbs.clear()
            freeVoTxUrbs.clear()
            synchronized(txActiveUrbs) {
                txActiveUrbs.clear()
                repeat(TX_URB_IN_FLIGHT_COUNT) {
                    val req = UsbRequest()
                    if (req.initialize(stepConn, bulkEndpoint)) {
                        val directBuf = ByteBuffer.allocateDirect(TX_URB_BUFFER_BYTES)
                        val slot = TxUrbSlot(request = req, buffer = directBuf, isUrgentPipe = false)
                        req.clientData = slot
                        txActiveUrbs += slot
                        freeTxUrbs.offer(slot)
                    } else {
                        runCatching { req.close() }
                    }
                }
                repeat(TX_VO_URB_IN_FLIGHT_COUNT) {
                    val req = UsbRequest()
                    if (req.initialize(stepConn, epTxMgmt)) {
                        val directBuf = ByteBuffer.allocateDirect(TX_VO_URB_BUFFER_BYTES)
                        val slot = TxUrbSlot(request = req, buffer = directBuf, isUrgentPipe = true)
                        req.clientData = slot
                        txActiveUrbs += slot
                        freeVoTxUrbs.offer(slot)
                    } else {
                        runCatching { req.close() }
                    }
                }
            }
            val useBulkAsyncUrbs = freeTxUrbs.isNotEmpty()
            val useVoAsyncUrbs = freeVoTxUrbs.isNotEmpty()
            dataTxRunning = true
            if (useBulkAsyncUrbs || useVoAsyncUrbs) {
                startUrbReaperIfNeeded()
            }

            // Offload MT_TX_STAT_FIFO control IN polling off the TX submission threads so USB bulk OUT never stalls
            val scheduler = Executors.newSingleThreadScheduledExecutor(
                WorkerThreadSafety.makeDaemonThreadFactory(
                    baseName = "mt7601u-tx-stat",
                    isShuttingDown = { !dataTxRunning || disconnectRequested.get() },
                ),
            )
            statScheduler = scheduler
            scheduler.scheduleWithFixedDelay(
                {
                    if (!dataTxRunning || disconnectRequested.get()) return@scheduleWithFixedDelay
                    if (txStatsDirty.getAndSet(false)) {
                        synchronized(ctrlLock) {
                            runCatching { drainTxStatLocked("data", maxReads = 24) }
                        }
                    }
                },
                30L,
                30L,
                TimeUnit.MILLISECONDS,
            )

            // Bulk AC_BE TX drain thread (non-blocking, bounded 4 KB transfers, max 16 KB in-flight)
            val bulkThread = Thread({
                val batch = ArrayList<TxQueueItem>(16)
                WorkerThreadSafety.runTxDrainLoop(
                    threadLabel = "mt7601u-tx-drain",
                    queue = dataTxQueue,
                    pollTimeoutMs = 100L,
                    isRunning = { dataTxRunning && !disconnectRequested.get() },
                ) { first ->
                    batch.clear()
                    batch.add(first)

                    val aggEnabled = SpeedDebugController.currentSettings().txAggregationEnabled
                    if (aggEnabled) {
                        val firstSegBudget = TX_URB_BUFFER_BYTES - first.pkt.size
                        if (first.pkt.size >= 28 && (first.pkt.size and 0x03) == 0 && firstSegBudget > 0) {
                            dataTxQueue.drainWhileFits(
                                maxAdditionalItems = 23,
                                remainingSegmentBudget = firstSegBudget,
                                segmentSizeOf = { pktItem ->
                                    val sz = pktItem.pkt.size
                                    if (sz >= 28 && (sz and 0x03) == 0) sz - 4 else Int.MAX_VALUE
                                },
                                dest = batch,
                            )
                        }
                        SpeedDebugController.recordQueueDepth(dataTxQueue.size() + urgentTxQueue.size())
                        if (!dataTxRunning || disconnectRequested.get()) {
                            for (item in batch) item.ackDeferred?.complete(false)
                            return@runTxDrainLoop
                        }
                        val packed = if (batch.size == 1) {
                            Mt7601uSessionFrames.PackedTxBatch(transferBytes = first.pkt, packetCount = 1)
                        } else {
                            Mt7601uSessionFrames.packAggregatedTxBatch(
                                packets = batch.map { it.pkt },
                                maxTransferBytes = TX_URB_BUFFER_BYTES,
                            )
                        }
                        val deferreds = if (batch.any { it.ackDeferred != null }) {
                            batch.mapNotNull { it.ackDeferred }
                        } else {
                            emptyList()
                        }
                        if (submitTxTransfer(
                                ep = bulkEndpoint,
                                urbPool = freeTxUrbs,
                                maxUrbBytes = TX_URB_BUFFER_BYTES,
                                transferBytes = packed.transferBytes,
                                packetCount = packed.packetCount,
                                ackDeferreds = deferreds,
                                useAsyncTxUrbs = useBulkAsyncUrbs,
                            )
                        ) {
                            txStatsDirty.set(true)
                        }
                    } else {
                        dataTxQueue.drainUpTo(15, batch)
                        SpeedDebugController.recordQueueDepth(dataTxQueue.size() + urgentTxQueue.size())
                        for (i in 0 until batch.size) {
                            val item = batch[i]
                            if (!dataTxRunning || disconnectRequested.get()) {
                                item.ackDeferred?.complete(false)
                                continue
                            }
                            val deferreds = item.ackDeferred?.let { listOf(it) } ?: emptyList()
                            if (submitTxTransfer(
                                    ep = bulkEndpoint,
                                    urbPool = freeTxUrbs,
                                    maxUrbBytes = TX_URB_BUFFER_BYTES,
                                    transferBytes = item.pkt,
                                    packetCount = 1,
                                    ackDeferreds = deferreds,
                                    useAsyncTxUrbs = useBulkAsyncUrbs,
                                )
                            ) {
                                txStatsDirty.set(true)
                            }
                        }
                    }
                }
            }, "mt7601u-tx-drain")
            bulkThread.isDaemon = true
            bulkThread.uncaughtExceptionHandler = WorkerThreadSafety.makeWorkerExceptionHandler(
                threadLabel = "mt7601u-tx-drain",
                isShuttingDown = { !dataTxRunning || disconnectRequested.get() },
            )
            dataTxThread = bulkThread
            bulkThread.start()

            // Urgent AC_VO TX drain thread (TCP ACKs, DNS, ARP, EAPOL, ICMP, Keepalive — zero bulk HoL blocking)
            val voThread = Thread({
                val batch = ArrayList<TxQueueItem>(16)
                WorkerThreadSafety.runTxDrainLoop(
                    threadLabel = "mt7601u-vo-tx-drain",
                    queue = urgentTxQueue,
                    pollTimeoutMs = 100L,
                    isRunning = { dataTxRunning && !disconnectRequested.get() },
                ) { first ->
                    batch.clear()
                    batch.add(first)

                    val aggEnabled = SpeedDebugController.currentSettings().txAggregationEnabled
                    if (aggEnabled) {
                        val firstSegBudget = TX_VO_URB_BUFFER_BYTES - first.pkt.size
                        if (first.pkt.size >= 28 && (first.pkt.size and 0x03) == 0 && firstSegBudget > 0) {
                            urgentTxQueue.drainWhileFits(
                                maxAdditionalItems = 15,
                                remainingSegmentBudget = firstSegBudget,
                                segmentSizeOf = { pktItem ->
                                    val sz = pktItem.pkt.size
                                    if (sz >= 28 && (sz and 0x03) == 0) sz - 4 else Int.MAX_VALUE
                                },
                                dest = batch,
                            )
                        }
                        SpeedDebugController.recordQueueDepth(dataTxQueue.size() + urgentTxQueue.size())
                        if (!dataTxRunning || disconnectRequested.get()) {
                            for (item in batch) item.ackDeferred?.complete(false)
                            return@runTxDrainLoop
                        }
                        val packed = if (batch.size == 1) {
                            Mt7601uSessionFrames.PackedTxBatch(transferBytes = first.pkt, packetCount = 1)
                        } else {
                            Mt7601uSessionFrames.packAggregatedTxBatch(
                                packets = batch.map { it.pkt },
                                maxTransferBytes = TX_VO_URB_BUFFER_BYTES,
                            )
                        }
                        val deferreds = if (batch.any { it.ackDeferred != null }) {
                            batch.mapNotNull { it.ackDeferred }
                        } else {
                            emptyList()
                        }
                        if (submitTxTransfer(
                                ep = epTxMgmt,
                                urbPool = freeVoTxUrbs,
                                maxUrbBytes = TX_VO_URB_BUFFER_BYTES,
                                transferBytes = packed.transferBytes,
                                packetCount = packed.packetCount,
                                ackDeferreds = deferreds,
                                useAsyncTxUrbs = useVoAsyncUrbs,
                            )
                        ) {
                            txStatsDirty.set(true)
                        }
                    } else {
                        urgentTxQueue.drainUpTo(15, batch)
                        SpeedDebugController.recordQueueDepth(dataTxQueue.size() + urgentTxQueue.size())
                        for (i in 0 until batch.size) {
                            val item = batch[i]
                            if (!dataTxRunning || disconnectRequested.get()) {
                                item.ackDeferred?.complete(false)
                                continue
                            }
                            val deferreds = item.ackDeferred?.let { listOf(it) } ?: emptyList()
                            if (submitTxTransfer(
                                    ep = epTxMgmt,
                                    urbPool = freeVoTxUrbs,
                                    maxUrbBytes = TX_VO_URB_BUFFER_BYTES,
                                    transferBytes = item.pkt,
                                    packetCount = 1,
                                    ackDeferreds = deferreds,
                                    useAsyncTxUrbs = useVoAsyncUrbs,
                                )
                            ) {
                                txStatsDirty.set(true)
                            }
                        }
                    }
                }
            }, "mt7601u-vo-tx-drain")
            voThread.isDaemon = true
            voTxThread = voThread
            voThread.start()
        }
    }

    private fun submitTxTransfer(
        ep: UsbEndpoint,
        urbPool: ArrayBlockingQueue<TxUrbSlot>,
        maxUrbBytes: Int,
        transferBytes: ByteArray,
        packetCount: Int,
        ackDeferreds: List<CompletableDeferred<Boolean>>,
        useAsyncTxUrbs: Boolean,
    ): Boolean {
        if (useAsyncTxUrbs && transferBytes.size <= maxUrbBytes) {
            val slot = try {
                urbPool.poll(1200L, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                WorkerThreadSafety.logInterruptExit("submitTxTransfer")
                null
            }
            if (slot == null) {
                if (dataTxRunning && !disconnectRequested.get()) {
                    vpnTxUsbErrors.incrementAndGet()
                    SpeedDebugController.recordUsbTxFailure(1)
                    SpeedDebugController.recordDrops(packetCount.toLong())
                }
                for (d in ackDeferreds) {
                    d.complete(false)
                }
                return false
            }
            if (!dataTxRunning || disconnectRequested.get()) {
                urbPool.offer(slot)
                for (d in ackDeferreds) {
                    d.complete(false)
                }
                return false
            }
            slot.buffer.clear()
            slot.buffer.put(transferBytes)
            slot.buffer.flip()
            slot.expectedBytes = transferBytes.size
            slot.packetCount = packetCount
            slot.ackDeferreds = ackDeferreds
            slot.submittedAtNs = System.nanoTime()
            inFlightTxUrbs.incrementAndGet()
            if (queueTxUsbRequestCompat(slot.request, slot.buffer, transferBytes.size)) {
                return true
            }
            inFlightTxUrbs.updateAndGet { c -> if (c > 0) c - 1 else 0 }
            if (dataTxRunning && !disconnectRequested.get()) {
                vpnTxUsbErrors.incrementAndGet()
                SpeedDebugController.recordUsbTxFailure(1)
                SpeedDebugController.recordDrops(packetCount.toLong())
            }
            slot.ackDeferreds = emptyList()
            slot.packetCount = 1
            slot.buffer.clear()
            urbPool.offer(slot)
            for (d in ackDeferreds) {
                d.complete(false)
            }
            return false
        }

        val t0 = System.nanoTime()
        val ret = stepConn.bulkTransfer(
            ep,
            transferBytes,
            transferBytes.size,
            Mt7601uWpa2Connector.TX_BULK_TIMEOUT_MS,
        )
        val endNs = System.nanoTime()
        lastTxCompletedNs.set(endNs)
        val durNs = endNs - t0
        SpeedDebugController.recordTxTransferMetrics(durNs, packetCount)
        val ok = ret == transferBytes.size
        if (ok) {
            SpeedDebugController.recordTxBytes(transferBytes.size.toLong())
        } else {
            vpnTxUsbErrors.incrementAndGet()
            SpeedDebugController.recordUsbTxFailure(1)
            SpeedDebugController.recordDrops(packetCount.toLong())
        }
        for (d in ackDeferreds) {
            d.complete(ok)
        }
        return ok
    }

    private fun stopDataTxPipeline() {
        synchronized(txPipelineLock) {
            dataTxRunning = false
            runCatching { statScheduler?.shutdownNow() }
            statScheduler = null
            dataTxThread?.interrupt()
            voTxThread?.interrupt()
            dataTxThread?.let { t -> runCatching { t.join(350L) } }
            voTxThread?.let { t -> runCatching { t.join(350L) } }
            dataTxThread = null
            voTxThread = null

            val leftover = dataTxQueue.clearAndCollect() + urgentTxQueue.clearAndCollect()
            for (item in leftover) {
                item.ackDeferred?.complete(false)
            }
            synchronized(txActiveUrbs) {
                for (slot in txActiveUrbs) {
                    for (d in slot.ackDeferreds) {
                        d.complete(false)
                    }
                    slot.ackDeferreds = emptyList()
                    slot.packetCount = 1
                    runCatching { slot.request.cancel() }
                }
            }
        }
        stopUrbReaperIfNeeded()
        synchronized(txActiveUrbs) {
            for (slot in txActiveUrbs) {
                runCatching { slot.request.close() }
            }
            txActiveUrbs.clear()
        }
        freeTxUrbs.clear()
        freeVoTxUrbs.clear()
        inFlightTxUrbs.set(0)
        txStatsDirty.set(false)
    }

    private fun sendBulkTxAndUpdateRate(
        pkt: ByteArray,
        settleDelayMs: Long = 10L,
        priority: Mt7601uVpnPackets.TxPacketPriority = Mt7601uVpnPackets.TxPacketPriority.SMALL_CONTROL,
    ): Boolean {
        if (disconnectRequested.get()) return false
        if (dataTxRunning || rxLoopRunning) {
            val deferred = CompletableDeferred<Boolean>()
            if (!enqueueDataTxPacket(pkt = pkt, priority = priority, ackDeferred = deferred)) {
                return false
            }
            return runCatching {
                kotlinx.coroutines.runBlocking {
                    withTimeoutOrNull(3500L) { deferred.await() } ?: false
                }
            }.getOrElse {
                vpnTxUsbErrors.incrementAndGet()
                SpeedDebugController.recordUsbTxFailure(1)
                false
            }
        }
        val future = txExecutor.submit<Boolean> {
            val t0 = System.nanoTime()
            val ret = stepConn.bulkTransfer(epTxMgmt, pkt, pkt.size, Mt7601uWpa2Connector.TX_BULK_TIMEOUT_MS)
            SpeedDebugController.recordUsbWriteLatencyNs(System.nanoTime() - t0)
            if (ret != pkt.size) {
                vpnTxUsbErrors.incrementAndGet()
                SpeedDebugController.recordUsbTxFailure(1)
                SpeedDebugController.recordDrops(1)
                fullLog(LogLevel.WARN, "Step 17a TX EP 0x%02X returned $ret/${pkt.size}".format(epTxMgmt.address), null)
                false
            } else {
                SpeedDebugController.recordTxBytes(pkt.size.toLong())
                if (settleDelayMs > 0L) {
                    try {
                        Thread.sleep(settleDelayMs)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        WorkerThreadSafety.logInterruptExit("mt7601u-tx")
                        return@submit true
                    }
                }
                synchronized(ctrlLock) {
                    drainTxStatLocked("data")
                }
                true
            }
        }
        return runCatching { future.get(3500L, TimeUnit.MILLISECONDS) }.getOrElse {
            vpnTxUsbErrors.incrementAndGet()
            SpeedDebugController.recordUsbTxFailure(1)
            SpeedDebugController.recordDrops(1)
            false
        }
    }

    private fun handleParsedRxBuffer(
        buf: ByteArray,
        length: Int,
        ap: Mt7601uWpa2Frames.Wpa2ApCandidate,
    ) {
        val procStartNs = System.nanoTime()
        SpeedDebugController.recordRxBytes(length.toLong())
        val parsed = Mt7601uSessionFrames.parseSessionRxBuffer(
            buffer = buf,
            length = length,
            chipMac = txPowerCfg.chipMac,
            apBssid = ap.bssidBytes,
            ourIpBytes = leasedIpBytes,
            fragTracker = rxFragTracker,
            allowUnencryptedData = isOpenSession,
            lnaGain = eeCalParams.lnaGain,
            rssiOffset0 = eeCalParams.rssiOffset0,
        )
        val rxNow = System.currentTimeMillis()
        if (parsed.framesInUrb > 0) {
            lastAnyRxAtMs = rxNow
        }
        if (parsed.apBeaconCount > 0) {
            lastApBeaconAtMs = rxNow
        }
        if (parsed.latestApRssiDbm != null) {
            liveApRssiDbm = parsed.latestApRssiDbm
        }
        rxTotalFrames.addAndGet(parsed.framesInUrb)
        if (parsed.crcErrors > 0) rxCrcErrors.addAndGet(parsed.crcErrors)
        if (parsed.icvErrors > 0) rxIcvErrors.addAndGet(parsed.icvErrors)
        if (parsed.micErrors > 0) rxMicErrors.addAndGet(parsed.micErrors)
        if (parsed.malformedSegments + parsed.badLengthDrops > 0) {
            rxMalformedDrops.addAndGet(parsed.malformedSegments + parsed.badLengthDrops)
        }
        if (parsed.malformedSegments > 0) {
            SpeedDebugController.recordUsbShortRead(parsed.malformedSegments.toLong())
        }
        val errDelta = parsed.crcErrors + parsed.icvErrors + parsed.micErrors
        if (errDelta > 0) SpeedDebugController.recordRxErrors(errDelta.toLong())
        val bcastOrOtherDrops = (parsed.echoedMulticastDrops + parsed.otherProtoDrops + parsed.amsduDrops).toLong()
        val ipv6DropDelta = parsed.ipv6Drops.toLong()
        val decryptDropDelta = parsed.notDecryptedDrops.toLong()
        val malformedDropDelta = (parsed.malformedSegments + parsed.badLengthDrops + parsed.badIpv4Drops).toLong()
        if (bcastOrOtherDrops > 0L || ipv6DropDelta > 0L || decryptDropDelta > 0L || malformedDropDelta > 0L) {
            SpeedDebugController.recordRxDropBreakdown(
                broadcastOrOther = bcastOrOtherDrops,
                ipv6 = ipv6DropDelta,
                decrypt = decryptDropDelta,
                malformed = malformedDropDelta,
            )
        }
        if (parsed.checksumHwFlagged > 0 ||
            parsed.checksumHwFalsePositives > 0 ||
            parsed.checksumSwCorruptDrops > 0 ||
            parsed.checksumSamples.isNotEmpty()
        ) {
            SpeedDebugController.recordRxChecksumEvaluation(
                hwFlagged = parsed.checksumHwFlagged.toLong(),
                hwFalsePositives = parsed.checksumHwFalsePositives.toLong(),
                swCorruptDrops = parsed.checksumSwCorruptDrops.toLong(),
                samples = parsed.checksumSamples,
            )
        }
        if (parsed.amsduDecoded > 0 ||
            parsed.amsduSubframes > 0 ||
            parsed.fragReassembled > 0 ||
            parsed.fragDrops > 0 ||
            parsed.dupDrops > 0
        ) {
            SpeedDebugController.recordRxPacketInspectionCounters(
                amsduDecoded = parsed.amsduDecoded.toLong(),
                amsduSubframes = parsed.amsduSubframes.toLong(),
                fragReassembled = parsed.fragReassembled.toLong(),
                fragDrops = parsed.fragDrops.toLong(),
                dupDrops = parsed.dupDrops.toLong(),
            )
        }

        if (parsed.groupEncryptedDecryptOk > 0) {
            groupFramesDecryptedOk.addAndGet(parsed.groupEncryptedDecryptOk)
        }
        if (parsed.amsduDrops > 0) vpnRxDropAmsdu.addAndGet(parsed.amsduDrops.toLong())
        if (parsed.ipv6Drops > 0) vpnRxDropIpv6.addAndGet(parsed.ipv6Drops.toLong())
        if (parsed.otherProtoDrops > 0) vpnRxDropOther.addAndGet(parsed.otherProtoDrops.toLong())
        if (parsed.badIpv4Drops > 0) vpnRxDropBadIpv4.addAndGet(parsed.badIpv4Drops.toLong())
        if (parsed.notDecryptedDrops > 0) vpnRxDropNotDecrypted.addAndGet(parsed.notDecryptedDrops.toLong())
        if (parsed.echoedMulticastDrops > 0) vpnRxDropEchoedMulticast.addAndGet(parsed.echoedMulticastDrops.toLong())

        val consumedEvents = dispatchRxEvents(parsed.events)
        val listener = vpnListener
        if (listener != null) {
            for (cand in parsed.tunIpv4Packets) {
                if (cand.matchedEvent == null || !consumedEvents.contains(cand.matchedEvent)) {
                    listener.onIpv4PacketFromDongle(cand.rawPacket)
                }
            }
        }
        SpeedDebugController.recordPacketProcessingLatencyNs(System.nanoTime() - procStartNs)
    }

    private fun queueRxUsbRequestCompat(req: UsbRequest, buf: ByteBuffer): Boolean {
        buf.clear()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            req.queue(buf)
        } else {
            @Suppress("DEPRECATION")
            req.queue(buf, buf.capacity())
        }
    }

    private fun queueTxUsbRequestCompat(req: UsbRequest, flippedBuf: ByteBuffer, pktSize: Int): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            req.queue(flippedBuf)
        } else {
            flippedBuf.rewind()
            @Suppress("DEPRECATION")
            req.queue(flippedBuf, pktSize)
        }
    }

    private fun startUrbReaperIfNeeded() {
        synchronized(urbReaperLock) {
            if (urbReaperRunning) return
            urbReaperRunning = true
            val reaper = Thread({
                var consecutiveRxErrors = 0
                while ((rxLoopRunning || dataTxRunning) && !disconnectRequested.get()) {
                    val completedReq: UsbRequest? = try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            stepConn.requestWait(RX_BULK_TIMEOUT_MS.toLong())
                        } else {
                            stepConn.requestWait()
                        }
                    } catch (_: TimeoutException) {
                        continue
                    } catch (e: Exception) {
                        if ((!rxLoopRunning && !dataTxRunning) || disconnectRequested.get()) break
                        consecutiveRxErrors++
                        rxUsbErrors.incrementAndGet()
                        SpeedDebugController.recordRxErrors(1)
                        SpeedDebugController.recordUsbRxFailure(1)
                        if (consecutiveRxErrors >= 10 && rxLoopRunning) {
                            rxStopReason = "USB URB error (${e.message})"
                            SpeedDebugController.recordUsbUnexpectedReset()
                            rxLoopRunning = false
                            vpnListener?.onLinkStateChanged(false)
                            break
                        }
                        try {
                            Thread.sleep(10L)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            WorkerThreadSafety.logInterruptExit("mt7601u-urb-reaper")
                            break
                        }
                        continue
                    }
                    if (completedReq == null) {
                        if ((!rxLoopRunning && !dataTxRunning) || disconnectRequested.get()) break
                        continue
                    }
                    val nowNs = System.nanoTime()
                    when (val tag = completedReq.clientData) {
                        is RxUrbSlot -> {
                            if (tag.submittedAtNs > 0L) {
                                SpeedDebugController.recordUsbReadIdleWaitNs(nowNs - tag.submittedAtNs)
                            }
                            val handleStartNs = System.nanoTime()
                            val buf = tag.buffer
                            val bytesRead = when {
                                buf.position() > 0 -> buf.position()
                                buf.limit() in 1 until buf.capacity() -> buf.limit()
                                else -> 0
                            }
                            if (bytesRead in 1 until Mt7601uPassiveScanner.MT_RX_MIN_SEG_LEN) {
                                SpeedDebugController.recordUsbShortRead(1)
                            }
                            consecutiveRxErrors = 0
                            val parseQ = activeRxParseQueue
                            val freePool = activeRxFreePool
                            if (bytesRead > 0 && rxLoopRunning && !disconnectRequested.get() && parseQ != null && freePool != null) {
                                val nextBuf = freePool.poll() ?: ByteBuffer.wrap(ByteArray(buf.capacity()))
                                if (parseQ.offer(ParsedRxChunk(buf, bytesRead))) {
                                    tag.buffer = nextBuf
                                } else {
                                    freePool.offer(nextBuf)
                                    SpeedDebugController.recordRxDropBreakdown(rxQueue = 1L)
                                    tag.buffer.clear()
                                }
                            } else {
                                tag.buffer.clear()
                            }
                            if (rxLoopRunning && !disconnectRequested.get()) {
                                tag.submittedAtNs = System.nanoTime()
                                if (!queueRxUsbRequestCompat(completedReq, tag.buffer)) {
                                    rxUsbErrors.incrementAndGet()
                                    SpeedDebugController.recordRxErrors(1)
                                    SpeedDebugController.recordUsbRxFailure(1)
                                }
                            }
                            if (bytesRead > 0) {
                                SpeedDebugController.recordUsbReadLatencyNs(System.nanoTime() - handleStartNs)
                            }
                        }
                        is TxUrbSlot -> {
                            consecutiveRxErrors = 0
                            inFlightTxUrbs.updateAndGet { c -> if (c > 0) c - 1 else 0 }
                            lastTxCompletedNs.set(nowNs)
                            val durNs = if (tag.submittedAtNs > 0L) nowNs - tag.submittedAtNs else 0L
                            val pktCount = tag.packetCount
                            val expected = tag.expectedBytes
                            val deferreds = tag.ackDeferreds
                            val pos = tag.buffer.position()
                            val activeTx = dataTxRunning && !disconnectRequested.get()
                            val ok = pos == expected || (pos == 0 && tag.buffer.limit() == expected)
                            if (activeTx && expected > 0) {
                                SpeedDebugController.recordTxTransferMetrics(durNs, pktCount)
                                if (ok) {
                                    txStatsDirty.set(true)
                                    SpeedDebugController.recordTxBytes(expected.toLong())
                                } else {
                                    vpnTxUsbErrors.incrementAndGet()
                                    SpeedDebugController.recordUsbTxFailure(1)
                                    SpeedDebugController.recordDrops(pktCount.toLong())
                                }
                            }
                            tag.ackDeferreds = emptyList()
                            tag.packetCount = 1
                            tag.submittedAtNs = 0L
                            tag.buffer.clear()
                            if (tag.isUrgentPipe) {
                                freeVoTxUrbs.offer(tag)
                            } else {
                                freeTxUrbs.offer(tag)
                            }
                            for (d in deferreds) {
                                d.complete(ok && activeTx)
                            }
                        }
                    }
                }
                urbReaperRunning = false
            }, "mt7601u-urb-reaper")
            reaper.isDaemon = true
            reaper.uncaughtExceptionHandler = WorkerThreadSafety.makeWorkerExceptionHandler(
                threadLabel = "mt7601u-urb-reaper",
                isShuttingDown = { (!rxLoopRunning && !dataTxRunning) || disconnectRequested.get() },
            )
            urbReaperThread = reaper
            reaper.start()
        }
    }

    private fun stopUrbReaperIfNeeded() {
        val hasRxUrbs = synchronized(rxActiveUrbs) { rxActiveUrbs.isNotEmpty() }
        val hasTxUrbs = synchronized(txActiveUrbs) { txActiveUrbs.isNotEmpty() }
        if ((rxLoopRunning && hasRxUrbs) || (dataTxRunning && hasTxUrbs)) return
        synchronized(urbReaperLock) {
            urbReaperRunning = false
            urbReaperThread?.interrupt()
            urbReaperThread?.let { t -> runCatching { t.join(350L) } }
            urbReaperThread = null
        }
    }

    private fun startRxThread() {
        stopRxThreadAndDrain()
        rxStopReason = null
        val rxInitNow = System.currentTimeMillis()
        lastAnyRxAtMs = rxInitNow
        lastApBeaconAtMs = rxInitNow
        rxLoopRunning = true

        ensureDataTxPipelineStarted()

        // Always use queued multi-URB async RX by default; fall back to blocking bulkTransfer only if UsbRequest init fails.
        startParallelRxUrbThreads()
    }

    private fun startSyncBulkRxFallbackThread(ap: Mt7601uWpa2Frames.Wpa2ApCandidate) {
        val thread = Thread({
            val buf = ByteArray(rxBuffer.size)
            var consecutiveFastErrors = 0
            while (rxLoopRunning && !disconnectRequested.get()) {
                val t0Ns = System.nanoTime()
                val ret = stepConn.bulkTransfer(epRx, buf, buf.size, RX_BULK_TIMEOUT_MS)
                val callNs = System.nanoTime() - t0Ns
                val callMs = callNs / 1_000_000L
                if (ret > 0) {
                    consecutiveFastErrors = 0
                    if (ret < Mt7601uPassiveScanner.MT_RX_MIN_SEG_LEN) {
                        SpeedDebugController.recordUsbShortRead(1)
                    }
                    SpeedDebugController.recordUsbReadIdleWaitNs(callNs)
                    val readHandleStartNs = System.nanoTime()
                    handleParsedRxBuffer(buf, ret, ap)
                    SpeedDebugController.recordUsbReadLatencyNs(System.nanoTime() - readHandleStartNs)
                } else if (ret < 0) {
                    // Normal idle timeout waits ~RX_BULK_TIMEOUT_MS; immediate failures indicate USB error
                    if (callMs < RX_BULK_TIMEOUT_MS / 2) {
                        consecutiveFastErrors++
                        val errTotal = rxUsbErrors.incrementAndGet()
                        SpeedDebugController.recordRxErrors(1)
                        SpeedDebugController.recordUsbRxFailure(1)
                        fullLog(LogLevel.WARN, "Step 17a RX EP 0x84 error #$errTotal ret=$ret (${callMs}ms)", null)
                        if (consecutiveFastErrors >= 10) {
                            rxStopReason = "USB RX error streak ($consecutiveFastErrors)"
                            SpeedDebugController.recordUsbUnexpectedReset()
                            rxLoopRunning = false
                            vpnListener?.onLinkStateChanged(false)
                            break
                        }
                        try {
                            Thread.sleep(20L)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            WorkerThreadSafety.logInterruptExit("mt7601u-rx")
                            break
                        }
                    }
                }
            }
        }, "mt7601u-rx")
        thread.isDaemon = true
        thread.uncaughtExceptionHandler = WorkerThreadSafety.makeWorkerExceptionHandler(
            threadLabel = "mt7601u-rx",
            isShuttingDown = { !rxLoopRunning || disconnectRequested.get() },
        )
        rxThread = thread
        thread.start()
    }

    private fun startParallelRxUrbThreads() {
        val ap = currentAp ?: return
        val urbCount = 12
        val urbSize = rxBuffer.size
        val poolCapacity = 64
        val freePool = ArrayBlockingQueue<ByteBuffer>(poolCapacity)
        repeat(poolCapacity) {
            freePool.offer(ByteBuffer.wrap(ByteArray(urbSize)))
        }
        val parseQueue = ArrayBlockingQueue<ParsedRxChunk>(poolCapacity)
        activeRxFreePool = freePool
        activeRxParseQueue = parseQueue

        synchronized(rxActiveUrbs) {
            rxActiveUrbs.clear()
            repeat(urbCount) {
                val req = UsbRequest()
                if (req.initialize(stepConn, epRx)) {
                    val buf = freePool.poll() ?: ByteBuffer.wrap(ByteArray(urbSize))
                    val slot = RxUrbSlot(req, buf, submittedAtNs = System.nanoTime())
                    req.clientData = slot
                    if (queueRxUsbRequestCompat(req, buf)) {
                        rxActiveUrbs += slot
                    } else {
                        runCatching { req.close() }
                    }
                } else {
                    runCatching { req.close() }
                }
            }
        }

        if (rxActiveUrbs.isEmpty()) {
            fullLog(LogLevel.WARN, "Async RX URB init fell back to synchronous bulkTransfer", null)
            activeRxFreePool = null
            activeRxParseQueue = null
            startSyncBulkRxFallbackThread(ap)
            return
        }

        val parserThread = Thread({
            while (rxLoopRunning && !disconnectRequested.get()) {
                val chunk = try {
                    parseQueue.poll(100L, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    WorkerThreadSafety.logInterruptExit("mt7601u-rx-parser")
                    break
                } ?: continue
                try {
                    handleParsedRxBuffer(chunk.buffer.array(), chunk.length, ap)
                } finally {
                    chunk.buffer.clear()
                    freePool.offer(chunk.buffer)
                }
            }
        }, "mt7601u-rx-parser")
        parserThread.isDaemon = true
        parserThread.uncaughtExceptionHandler = WorkerThreadSafety.makeWorkerExceptionHandler(
            threadLabel = "mt7601u-rx-parser",
            isShuttingDown = { !rxLoopRunning || disconnectRequested.get() },
        )
        rxParserThread = parserThread
        parserThread.start()

        startUrbReaperIfNeeded()
    }

    private fun dispatchRxEvents(events: List<Mt7601uSessionFrames.SessionRxEvent>): Set<Mt7601uSessionFrames.SessionRxEvent> {
        val consumed = HashSet<Mt7601uSessionFrames.SessionRxEvent>()
        for (ev in events) {
            when (ev) {
                is Mt7601uSessionFrames.SessionRxEvent.DeauthOrDisassoc -> {
                    pendingDeauthReason = ev.reason
                    vpnListener?.onLinkStateChanged(false)
                }
                is Mt7601uSessionFrames.SessionRxEvent.GroupM1 -> {
                    if (rxAsyncQueue.trySend(ev).isFailure) {
                        ev.eapol.zeroSensitive()
                    }
                }
                is Mt7601uSessionFrames.SessionRxEvent.ArpRequestForUs -> {
                    vpnListener?.onArpLearned(ev.req.senderIp, ev.req.senderMac)
                    rxAsyncQueue.trySend(ev)
                }
                is Mt7601uSessionFrames.SessionRxEvent.DhcpOffer -> {
                    if (ev.offer.xid == pendingDhcpOfferXid) {
                        pendingDhcpOfferWaiter?.complete(ev.offer)
                    }
                }
                is Mt7601uSessionFrames.SessionRxEvent.DhcpReply -> {
                    if (ev.reply.xid == pendingDhcpReplyXid) {
                        pendingDhcpReplyWaiter?.complete(ev.reply)
                    }
                }
                is Mt7601uSessionFrames.SessionRxEvent.ArpReply -> {
                    Mt7601uWpa2CompleteFrames.parseIpv4Address(ev.match.senderIp)?.let { senderIpBytes ->
                        vpnListener?.onArpLearned(senderIpBytes, ev.match.routerMac)
                    }
                    if (ev.match.senderIp == pendingArpTargetIp) {
                        pendingArpWaiter?.complete(ev.match)
                    }
                }
                is Mt7601uSessionFrames.SessionRxEvent.IcmpEchoReply -> {
                    val key = pendingIcmpKey
                    if (key != null &&
                        ev.reply.srcIp == key.first &&
                        ev.reply.id == key.second &&
                        ev.reply.seq == key.third &&
                        pendingIcmpWaiter?.complete(ev.reply) == true
                    ) {
                        consumed += ev
                    }
                }
                is Mt7601uSessionFrames.SessionRxEvent.DnsResponse -> {
                    val key = pendingDnsKey
                    if (key != null &&
                        ev.reply.txId == key.first &&
                        ev.reply.dstPort == key.second &&
                        pendingDnsWaiter?.complete(ev.reply) == true
                    ) {
                        consumed += ev
                    }
                }
                is Mt7601uSessionFrames.SessionRxEvent.AddbaRequest,
                is Mt7601uSessionFrames.SessionRxEvent.AddbaResponse,
                is Mt7601uSessionFrames.SessionRxEvent.Delba -> {
                    rxAsyncQueue.trySend(ev)
                }
            }
        }
        return consumed
    }

    private fun stopRxThreadAndDrain() {
        rxLoopRunning = false
        synchronized(rxActiveUrbs) {
            for (slot in rxActiveUrbs) {
                runCatching { slot.request.cancel() }
            }
        }
        rxThread?.let { t ->
            runCatching { t.join(450L) }
        }
        rxThread = null
        rxParserThread?.interrupt()
        rxParserThread?.let { t ->
            runCatching { t.join(350L) }
        }
        rxParserThread = null
        stopUrbReaperIfNeeded()
        synchronized(rxActiveUrbs) {
            for (slot in rxActiveUrbs) {
                runCatching { slot.request.close() }
            }
            rxActiveUrbs.clear()
        }
        activeRxParseQueue = null
        activeRxFreePool = null
        rxFragTracker.clear()
        while (true) {
            val ev = rxAsyncQueue.tryReceive().getOrNull() ?: break
            if (ev is Mt7601uSessionFrames.SessionRxEvent.GroupM1) {
                ev.eapol.zeroSensitive()
            }
        }
    }

    private suspend fun discoverTargetAp(): Pair<Mt7601uWpa2Frames.Wpa2ApCandidate, ByteArray?> {
        val rxAggOn = SpeedDebugController.currentSettings().rxAggregationEnabled
        val dmaCfg = Mt7601uPassiveScanner.buildUsbDmaConfigValue(epRx.maxPacketSize, rxAggregationEnabled = rxAggOn)
        synchronized(ctrlLock) {
            writeReg32(stepConn, Mt7601uPassiveScanner.MT_USB_DMA_CFG, dmaCfg)
            writeReg32(stepConn, Mt7601uPassiveScanner.MT_USB_DMA_CFG, dmaCfg or Mt7601uPassiveScanner.MT_USB_DMA_CFG_UDMA_RX_WL_DROP)
            writeReg32(stepConn, Mt7601uPassiveScanner.MT_USB_DMA_CFG, dmaCfg and Mt7601uPassiveScanner.MT_USB_DMA_CFG_UDMA_RX_WL_DROP.inv())
            chipOnOff(stepConn, enable = true)
            writeReg32(stepConn, Mt7601uPassiveScanner.MT_RX_FILTR_CFG, Mt7601uWpa2Authenticator.RX_FILTER_DISCOVERY)
            waitWpdmaIdle(stepConn, "pre-discovery", 200)
        }

        val matches = mutableListOf<Mt7601uWpa2Frames.Wpa2ApCandidate>()
        for (ch in Mt7601uWpa2Connector.SCAN_CHANNELS) {
            if (disconnectRequested.get()) throw SessionFailException("DISCONNECTED", "Disconnected during scan")
            synchronized(ctrlLock) {
                writeReg32(stepConn, Mt7601uPassiveScanner.MT_MAC_SYS_CTRL, 0x00000000)
                waitWpdmaIdle(stepConn, "pre-ch$ch", 20)
                drainEp85(stepConn, epCmdIn)
                drainEp84(stepConn, epRx, rxBuffer)
            }
            setChannelWithTxPower(stepConn, ch, eeCalParams.lnaGain, txPowerCfg.chanPwr[ch - 1], txPowerCfg.ch0DynPwrCfg0)
            synchronized(ctrlLock) {
                writeReg32(stepConn, Mt7601uPassiveScanner.MT_MAC_SYS_CTRL, Mt7601uPassiveScanner.MT_MAC_SYS_CTRL_ENABLE_RX)
            }
            var chFrames = 0
            var chMatches = 0
            val dwellStart = System.currentTimeMillis()
            val dwellEnd = dwellStart + Mt7601uWpa2Connector.DISCOVERY_DWELL_MS
            while (System.currentTimeMillis() < dwellEnd && !disconnectRequested.get()) {
                val rem = (dwellEnd - System.currentTimeMillis()).toInt().coerceIn(10, Mt7601uWpa2Connector.EP84_READ_TIMEOUT_MS)
                val ret = stepConn.bulkTransfer(epRx, rxBuffer, rxBuffer.size, rem)
                if (ret > 0) {
                    val parsed = Mt7601uWpa2Frames.parseBeaconOrProbeBufferForWpa2Target(
                        buffer = rxBuffer,
                        length = ret,
                        targetSsid = trimmedSsid,
                        tunedChannel = ch,
                        lnaGain = eeCalParams.lnaGain,
                        rssiOffset0 = eeCalParams.rssiOffset0,
                    )
                    chFrames += parsed.framesInUrb
                    chMatches += parsed.candidates.size
                    matches += parsed.candidates
                } else if (ret < 0) {
                    delay(2L)
                }
            }
            val actualDwell = (System.currentTimeMillis() - dwellStart).coerceAtLeast(0L)
            emitBoth(
                LogLevel.INFO,
                "Discovery ch$ch (${actualDwell}ms): frames=$chFrames, matches=$chMatches",
                null,
            )
        }

        val wantOpen = passphraseBuf.isEmpty()
        val targetAp = matches.sortedWith(
            compareByDescending<Mt7601uWpa2Frames.Wpa2ApCandidate> {
                if (wantOpen) (!it.privacyEnabled && it.rsnInfo == null) else (it.rsnInfo != null)
            }
                .thenByDescending { it.apSupportsHt }
                .thenByDescending { it.rssiDbm },
        ).firstOrNull()
            ?: throw SessionFailException(
                "AP_NOT_FOUND",
                "AP \"$trimmedSsid\" not found on ch ${Mt7601uWpa2Connector.SCAN_CHANNELS.first()}..${Mt7601uWpa2Connector.SCAN_CHANNELS.last()}",
            )

        val apHtDesc = targetAp.apHtSummary ?: if (targetAp.apSupportsHt) "HT supported" else "none (legacy)"
        if (wantOpen) {
            if (targetAp.privacyEnabled || targetAp.rsnInfo != null) {
                throw SessionFailException("RSN_CHECK", "Selected AP requires a password (WPA2/encrypted); no passphrase provided")
            }
            pmkBytes?.fill(0)
            pmkBytes = null
            emitBoth(
                LogLevel.INFO,
                "Step 17a: Open AP \"${targetAp.ssid}\" ch=${targetAp.channel} RSSI=${targetAp.rssiDbm} dBm | AP HT Caps: $apHtDesc",
                null,
            )
            return targetAp to null
        }

        val rsn = targetAp.rsnInfo
            ?: if (!targetAp.privacyEnabled) {
                throw SessionFailException("RSN_CHECK", "AP \"${targetAp.ssid}\" is Open (no WPA2); tap it directly without a password")
            } else {
                throw SessionFailException("RSN_CHECK", "AP lacks RSN IE")
            }
        if (!rsn.isValidWpa2PskCcmp) {
            throw SessionFailException("RSN_CHECK", "Unsupported RSN (${rsn.validationError ?: rsn.summaryText})")
        }
        emitBoth(
            LogLevel.INFO,
            "Step 17a: AP \"${targetAp.ssid}\" ch=${targetAp.channel} RSSI=${targetAp.rssiDbm} dBm | AP HT Caps: $apHtDesc",
            null,
        )
        pmkBytes?.fill(0)
        pmkBytes = Mt7601uWpa2Crypto.pmk(String(passphraseBuf), targetAp.ssidRawBytes)
        val staRsnIe = Mt7601uWpa2Frames.buildStaRsnIe(rsn.groupCipherType ?: Mt7601uWpa2Frames.CIPHER_CCMP)
        return targetAp to staRsnIe
    }

    private suspend fun configureStationHardware(targetAp: Mt7601uWpa2Frames.Wpa2ApCandidate) {
        synchronized(ctrlLock) {
            writeReg32(stepConn, Mt7601uPassiveScanner.MT_MAC_SYS_CTRL, 0x00000000)
            waitWpdmaIdle(stepConn, "pre-sta", 50)
            drainEp85(stepConn, epCmdIn)
            drainEp84(stepConn, epRx, rxBuffer)
            writeReg32(stepConn, Mt7601uMacInitializer.MT_MAC_ADDR_DW0, Mt7601uMacInitializer.buildMacAddrDw0(txPowerCfg.chipMac))
            writeReg32(stepConn, Mt7601uMacInitializer.MT_MAC_ADDR_DW1, Mt7601uMacInitializer.buildMacAddrDw1(txPowerCfg.chipMac))
            val activeMacStr = Mt7601uMacInitializer.formatMacBytes(txPowerCfg.chipMac)
            val macMode = if (DongleMacManager.currentOverrideMacBytes() != null) "Randomised" else "Factory"
            emitBoth(
                LogLevel.INFO,
                "Step 17a: Active dongle MAC=$activeMacStr ($macMode) written to MT_MAC_ADDR_DW0/DW1",
                null,
            )

            val bssidDw0 = Mt7601uMgmtFrames.macBytesToBssidDw0(targetAp.bssidBytes)
            val bssidDw1 = Mt7601uMgmtFrames.macBytesToBssidDw1(targetAp.bssidBytes) and 0xFFFF
            writeReg32(stepConn, Mt7601uWpa2Authenticator.MT_MAC_BSSID_DW0, bssidDw0)
            writeReg32(stepConn, Mt7601uWpa2Authenticator.MT_MAC_BSSID_DW1, bssidDw1)
            writeReg32(stepConn, Mt7601uWpa2Connector.wcidAttrAddr(Mt7601uWpa2Connector.STA_WCID), 0x00000000)
            writeReg32(stepConn, Mt7601uWpa2Authenticator.MT_WCID_1_ADDR_DW0, bssidDw0)
            writeReg32(stepConn, Mt7601uWpa2Authenticator.MT_WCID_1_ADDR_DW1, bssidDw1)
            val drop0 = savedRegs.wcidDrop0 ?: 0
            writeReg32(stepConn, Mt7601uWpa2Authenticator.MT_WCID_DROP_0, drop0 and Mt7601uWpa2Authenticator.MT_WCID_DROP_MASK_1.inv())

            for (i in 0 until 5) {
                val w = txPowerCfg.byRateWords[i]
                if (w != -1) writeReg32(stepConn, Mt7601uActiveScanner.MT_TX_PWR_CFG_0 + i * 4, w)
            }
            val pwr1 = readReg(stepConn, Mt7601uActiveScanner.MT_TX_PWR_CFG_1)
            val pwr2 = readReg(stepConn, Mt7601uActiveScanner.MT_TX_PWR_CFG_2)
            val pwr4 = readReg(stepConn, Mt7601uActiveScanner.MT_TX_PWR_CFG_4)
            writeReg32(stepConn, Mt7601uActiveScanner.MT_TX_PWR_CFG_7, ((pwr1 and 0xFF00) ushr 8) or ((pwr2 and 0xFF00) shl 8))
            writeReg32(stepConn, Mt7601uActiveScanner.MT_TX_PWR_CFG_9, (pwr4 and 0xFF00) ushr 8)
        }

        setChannelWithTxPower(
            stepConn,
            targetAp.channel,
            eeCalParams.lnaGain,
            txPowerCfg.chanPwr[(targetAp.channel - 1).coerceIn(0, 13)],
            txPowerCfg.ch0DynPwrCfg0,
        )

        ampduTxActive = false
        ampduTxWindow = 0
        ampduRxActive = false
        wcid1BaMask = 0
        addbaReqSent = false
        SpeedDebugController.updateAmpduStatus(false, 0, false)

        synchronized(ctrlLock) {
            val settingsNow = SpeedDebugController.currentSettings()
            val staDmaCfg = Mt7601uPassiveScanner.buildUsbDmaConfigValue(
                inMaxPacket = epRx.maxPacketSize,
                rxAggregationEnabled = settingsNow.rxAggregationEnabled,
            )
            writeReg32(stepConn, Mt7601uPassiveScanner.MT_USB_DMA_CFG, staDmaCfg)
            val maxLenVal = if (settingsNow.ampduAggregationEnabled && settingsNow.htRatesEnabled && targetAp.apSupportsHt) {
                Mt7601uSessionFrames.MT_MAX_LEN_CFG_AMPDU_64K
            } else {
                savedRegs.maxLenCfg ?: 0x00003FFF
            }
            writeReg32(stepConn, Mt7601uMacInitializer.MT_MAX_LEN_CFG, maxLenVal)

            writeReg32(stepConn, Mt7601uWpa2Authenticator.MT_LEGACY_BASIC_RATE, targetAp.basicRatesMask)
            writeReg32(stepConn, Mt7601uWpa2Authenticator.MT_HT_FBK_CFG0, Mt7601uWpa2Authenticator.HT_FBK_CFG0_DEFAULT)
            writeReg32(stepConn, Mt7601uWpa2Authenticator.MT_HT_FBK_CFG1, Mt7601uWpa2Authenticator.HT_FBK_CFG1_DEFAULT)
            writeReg32(stepConn, Mt7601uWpa2Authenticator.MT_LG_FBK_CFG0, Mt7601uWpa2Authenticator.LG_FBK_CFG0_DEFAULT)
            writeReg32(stepConn, Mt7601uWpa2Authenticator.MT_LG_FBK_CFG1, Mt7601uWpa2Authenticator.LG_FBK_CFG1_DEFAULT)

            val slot = if (targetAp.shortSlot) 9 else 20
            val bkoff = ((savedRegs.bkoffSlotCfg ?: 0x00000209) and Mt7601uWpa2Authenticator.MT_BKOFF_SLOT_CFG_SLOTTIME_MASK.inv()) or slot
            writeReg32(stepConn, Mt7601uWpa2Authenticator.MT_BKOFF_SLOT_CFG, bkoff)

            val baseAuto = savedRegs.autoRspCfg ?: Mt7601uActiveScanner.MT_AUTO_RSP_CFG_DEFAULT
            val newAuto = if (targetAp.shortPreamble) {
                baseAuto or Mt7601uWpa2Authenticator.MT_AUTO_RSP_PREAMB_SHORT
            } else {
                baseAuto and Mt7601uWpa2Authenticator.MT_AUTO_RSP_PREAMB_SHORT.inv()
            }
            writeReg32(stepConn, Mt7601uWpa2Authenticator.MT_AUTO_RSP_CFG, newAuto)
            val baseEdcaAc0 = savedRegs.edcaCfgAc0 ?: 0x00004320
            writeReg32(stepConn, MT_EDCA_CFG_AC0, (baseEdcaAc0 and 0xFFFFFF00.toInt()) or MT_EDCA_AC0_TXOP)
            writeReg32(stepConn, Mt7601uPassiveScanner.MT_MAC_SYS_CTRL, Mt7601uActiveScanner.MT_MAC_SYS_CTRL_ENABLE_TX)
            waitWpdmaIdle(stepConn, "sta-en-tx", 200)
            writeReg32(stepConn, Mt7601uPassiveScanner.MT_RX_FILTR_CFG, Mt7601uWpa2Authenticator.RX_FILTER_STA)
            writeReg32(stepConn, Mt7601uPassiveScanner.MT_MAC_SYS_CTRL, Mt7601uActiveScanner.MT_MAC_SYS_CTRL_ENABLE_TX_RX)
            waitWpdmaIdle(stepConn, "sta-en-txrx", 50)
        }
    }

    private suspend fun performOpenAuthSync(targetAp: Mt7601uWpa2Frames.Wpa2ApCandidate) {
        val authMpdu = Mt7601uMgmtFrames.buildAuthRequestMpdu(targetAp.bssidBytes, txPowerCfg.chipMac)
        var status: Int? = null
        for (attempt in 1..Mt7601uWpa2Connector.MAX_AUTH_TRIES) {
            val pkt = Mt7601uMgmtFrames.buildTxPacketWithAck(authMpdu, wcid = Mt7601uWpa2Connector.STA_WCID, pktId = nextPktId())
            if (stepConn.bulkTransfer(epTxMgmt, pkt, pkt.size, Mt7601uWpa2Connector.TX_BULK_TIMEOUT_MS) != pkt.size) {
                throw SessionFailException("TX_AUTH", "bulkTransfer OUT failed")
            }
            val end = System.currentTimeMillis() + Mt7601uWpa2Connector.AUTH_WAIT_MS
            while (System.currentTimeMillis() < end && !disconnectRequested.get()) {
                val ret = stepConn.bulkTransfer(epRx, rxBuffer, rxBuffer.size, (end - System.currentTimeMillis()).toInt().coerceIn(10, 200))
                if (ret > 0) {
                    val parsed = Mt7601uMgmtFrames.parseAuthResponseBuffer(rxBuffer, ret, txPowerCfg.chipMac, targetAp.bssidBytes)
                    if (parsed.authResponse != null) {
                        status = parsed.authResponse.statusCode
                        break
                    }
                } else if (ret < 0) delay(2L)
            }
            synchronized(ctrlLock) { drainTxStatLocked("auth") }
            if (status != null) break
        }
        if (status != 0) throw SessionFailException("AUTH", "Auth failed status=$status")
    }

    private var cachedM1FromAssoc: Mt7601uWpa2Frames.ParsedEapolKey? = null

    private suspend fun performRsnAssocWithOfdmSync(
        targetAp: Mt7601uWpa2Frames.Wpa2ApCandidate,
        staRsnIe: ByteArray?,
    ) {
        cachedM1FromAssoc?.zeroSensitive()
        cachedM1FromAssoc = null
        val (ofdmSupp, ofdmExt) = Mt7601uSessionFrames.mergeOfdmRatesForAssoc(targetAp.supportedRates, targetAp.extendedRates)
        val htToggleRuntime = SpeedDebugController.currentSettings().htRatesEnabled
        htRatesEnabledRuntime = htToggleRuntime
        val apHtDesc = targetAp.apHtSummary ?: if (targetAp.apSupportsHt) "HT supported (no details)" else "none (legacy)"
        apHtSummaryText = apHtDesc
        val wantHt = htToggleRuntime && targetAp.apSupportsHt
        var useHtThisAssoc = wantHt
        var status: Int? = null
        var matchedAssoc: Mt7601uMgmtFrames.AssocResponseMatch? = null
        var htRejectedStatus: Int? = null

        val ampduToggleRuntime = SpeedDebugController.currentSettings().ampduAggregationEnabled

        for (phaseAttempt in 0..1) {
            val htIe = if (useHtThisAssoc) {
                Mt7601uWpa2Frames.buildStaHtCapabilitiesIe20Mhz(
                    noAggregation = !ampduToggleRuntime,
                )
            } else {
                null
            }
            val assocMpdu = Mt7601uWpa2Frames.buildWpa2AssocRequestMpdu(
                apBssid = targetAp.bssidBytes,
                chipMac = txPowerCfg.chipMac,
                apCapInfo = targetAp.capInfo,
                listenInterval = Mt7601uMgmtFrames.DEFAULT_LISTEN_INTERVAL,
                ssidRawBytes = targetAp.ssidRawBytes,
                supportedRates = ofdmSupp,
                extendedRates = ofdmExt,
                rsnIe = staRsnIe,
                htCapabilitiesIe = htIe,
            )
            status = null
            matchedAssoc = null
            for (attempt in 1..Mt7601uWpa2Connector.MAX_ASSOC_TRIES) {
                val pkt = Mt7601uMgmtFrames.buildTxPacketWithAck(assocMpdu, wcid = Mt7601uWpa2Connector.STA_WCID, pktId = nextPktId())
                if (stepConn.bulkTransfer(epTxMgmt, pkt, pkt.size, Mt7601uWpa2Connector.TX_BULK_TIMEOUT_MS) != pkt.size) {
                    throw SessionFailException("TX_ASSOC", "bulkTransfer OUT failed")
                }
                val end = System.currentTimeMillis() + Mt7601uWpa2Connector.ASSOC_WAIT_MS
                while (System.currentTimeMillis() < end && !disconnectRequested.get()) {
                    val ret = stepConn.bulkTransfer(epRx, rxBuffer, rxBuffer.size, (end - System.currentTimeMillis()).toInt().coerceIn(10, 200))
                    if (ret > 0) {
                        val parsed = Mt7601uWpa2Frames.parseAssocResponseAndOptionalM1Buffer(rxBuffer, ret, txPowerCfg.chipMac, targetAp.bssidBytes)
                        if (parsed.eapolM1 != null && cachedM1FromAssoc == null) cachedM1FromAssoc = parsed.eapolM1 else parsed.eapolM1?.zeroSensitive()
                        if (parsed.assocResponse != null) {
                            matchedAssoc = parsed.assocResponse
                            status = parsed.assocResponse.statusCode
                            break
                        }
                    } else if (ret < 0) delay(2L)
                }
                synchronized(ctrlLock) { drainTxStatLocked("assoc") }
                if (status != null) break
            }
            if (status == 0) break
            if (useHtThisAssoc && status != null) {
                htRejectedStatus = status
                emitBoth(LogLevel.WARN, "Step 17a: HT Assoc rejected (status=$status), falling back to non-HT OFDM", null)
                useHtThisAssoc = false
                cachedM1FromAssoc?.zeroSensitive()
                cachedM1FromAssoc = null
            } else {
                break
            }
        }

        if (status != 0) throw SessionFailException("ASSOC", "Assoc failed status=$status")
        associated = true
        htTag45Sent = useHtThisAssoc
        val assocIeSummary = when {
            matchedAssoc?.hasHtCapIe == true && matchedAssoc.hasHtOpIe -> "Tag 45+61"
            matchedAssoc?.hasHtCapIe == true -> "Tag 45 only"
            matchedAssoc?.hasHtOpIe == true -> "Tag 61 only"
            else -> "no HT IE"
        }
        val rejectSuffix = htRejectedStatus?.let { " | HT rejected=$it" }.orEmpty()
        assocStatusText = "0 (OK, $assocIeSummary$rejectSuffix)"

        if (useHtThisAssoc) {
            val legacyProt = targetAp.erpUseProtection ||
                ((targetAp.basicRatesMask and 0x0F) != 0 && (targetAp.basicRatesMask and 0xFF0) == 0)
            val htOpMode = matchedAssoc?.htOpMode ?: targetAp.htOpMode ?: 0
            val protRegs = Mt7601uSessionFrames.computeHtProtectionRegisters(
                legacyProt = legacyProt,
                htOpMode = htOpMode,
            )
            synchronized(ctrlLock) {
                for (i in protRegs.indices) {
                    writeReg32(stepConn, Mt7601uMacInitializer.MT_CCK_PROT_CFG + i * 4, protRegs[i])
                }
            }
        }

        val initialFallback = when {
            !htToggleRuntime -> "htRatesEnabled=false"
            !targetAp.apSupportsHt -> "AP beacon lacks Tag 45"
            htRejectedStatus != null -> "AP rejected HT assoc (status=$htRejectedStatus)"
            !useHtThisAssoc -> "non-HT assoc"
            else -> "none"
        }
        rateController = Mt7601uSessionFrames.AdaptiveSessionRateController(
            htEnabled = useHtThisAssoc,
            initialFallbackReason = initialFallback,
        )
        val initRateCtl = rateController.currentRateCtl()
        lastTxRateCtl.set(initRateCtl)
        val initRateCtlHex = "0x%04X".format(initRateCtl and 0xFFFF)
        emitBoth(
            LogLevel.INFO,
            "Step 17a Assoc: status=$assocStatusText | Tag45Sent=$useHtThisAssoc | rate_ctl=$initRateCtlHex | htRatesEnabled=$htToggleRuntime | fallback=${rateController.currentFallbackReason()}",
            null,
        )
        SpeedDebugController.updateHtNegotiationInfo(
            tag45Sent = htTag45Sent,
            apHtSummary = apHtSummaryText,
            assocStatusText = assocStatusText,
        )
        SpeedDebugController.updatePhyAndRate(
            phyLabel = rateController.currentPhyLabel(),
            rateMbps = rateController.currentMbps(),
            rateCtlHex = initRateCtlHex,
            fallbackReason = rateController.currentFallbackReason(),
            perRateTxStats = rateController.formatPerRateStatsSummary(),
        )
    }

    private suspend fun performFourWayHandshakeAndInstallKeys(
        targetAp: Mt7601uWpa2Frames.Wpa2ApCandidate,
        staRsnIe: ByteArray,
    ): Wpa2Ptk {
        val m1 = cachedM1FromAssoc ?: awaitSyncM1(targetAp)
        cachedM1FromAssoc = null
        val pmk = pmkBytes ?: throw SessionFailException("PMK", "PMK missing")
        val snonce = ByteArray(32).also { rng.nextBytes(it) }
        val ptk = Mt7601uWpa2Crypto.ptk(pmk, targetAp.bssidBytes, txPowerCfg.chipMac, m1.keyNonce, snonce)

        val m2Mpdu = Mt7601uWpa2Frames.buildEapolM2Mpdu(
            apBssid = targetAp.bssidBytes,
            chipMac = txPowerCfg.chipMac,
            eapolVersion = m1.eapolVersion,
            replayCounter = m1.replayCounter,
            snonce = snonce,
            rsnIe = staRsnIe,
            kck = ptk.kck,
        )
        snonce.fill(0)
        m1.zeroSensitive()

        var m3: Mt7601uWpa2Frames.ParsedEapolKey? = null
        try {
            for (tryIdx in 1..Mt7601uWpa2Connector.MAX_M2_TRIES) {
                val pkt = Mt7601uMgmtFrames.buildTxPacketWithAck(m2Mpdu, wcid = Mt7601uWpa2Connector.STA_WCID, pktId = nextPktId())
                if (stepConn.bulkTransfer(epTxMgmt, pkt, pkt.size, Mt7601uWpa2Connector.TX_BULK_TIMEOUT_MS) != pkt.size) {
                    throw SessionFailException("TX_M2", "bulkTransfer OUT failed")
                }
                val end = System.currentTimeMillis() + Mt7601uWpa2Connector.M3_WAIT_MAX_MS
                while (System.currentTimeMillis() < end && !disconnectRequested.get()) {
                    val ret = stepConn.bulkTransfer(epRx, rxBuffer, rxBuffer.size, (end - System.currentTimeMillis()).toInt().coerceIn(10, 200))
                    if (ret > 0) {
                        val parsed = Mt7601uWpa2Frames.parseEapolBuffer(rxBuffer, ret, txPowerCfg.chipMac, targetAp.bssidBytes, wantM1 = false, wantM3 = true)
                        if (parsed.mgmtDeauthReason != null) {
                            throw SessionFailException("DEAUTH", "Deauth during M2/M3 reason=${parsed.mgmtDeauthReason}")
                        }
                        if (parsed.eapolM3 != null) {
                            m3 = parsed.eapolM3
                            break
                        }
                    } else if (ret < 0) delay(2L)
                }
                synchronized(ctrlLock) { drainTxStatLocked("m2") }
                if (m3 != null) break
            }
        } finally {
            m2Mpdu.fill(0)
        }

        val validM3 = m3 ?: throw SessionFailException("M3_TIMEOUT", "EAPOL M3 timed out")
        try {
            if (!Mt7601uWpa2Frames.verifyEapolM3Mic(ptk.kck, validM3)) {
                throw SessionFailException("M3_MIC", "M3 MIC verify failed")
            }
            val gtk = Mt7601uWpa2CompleteFrames.extractGtkFromEncryptedKeyData(ptk.kek, validM3)
                ?: throw SessionFailException("GTK_UNWRAP", "GTK unwrap failed")

            val m4Mpdu = Mt7601uWpa2CompleteFrames.buildEapolM4Mpdu(
                apBssid = targetAp.bssidBytes,
                chipMac = txPowerCfg.chipMac,
                eapolVersion = validM3.eapolVersion,
                replayCounter = validM3.replayCounter,
                kck = ptk.kck,
            )
            try {
                val m4PktId = nextPktId()
                val m4Pkt = Mt7601uMgmtFrames.buildTxPacketWithAck(m4Mpdu, wcid = Mt7601uWpa2Connector.STA_WCID, pktId = m4PktId)
                if (stepConn.bulkTransfer(epTxMgmt, m4Pkt, m4Pkt.size, Mt7601uWpa2Connector.TX_BULK_TIMEOUT_MS) != m4Pkt.size) {
                    throw SessionFailException("TX_M4", "bulkTransfer OUT failed")
                }
                val ackEnd = System.currentTimeMillis() + Mt7601uWpa2Connector.M4_ACK_WAIT_MS
                var m4Acked = false
                while (System.currentTimeMillis() < ackEnd && !m4Acked) {
                    synchronized(ctrlLock) {
                        val stats = drainTxStatLocked("m4")
                        if (stats.any { it.pktId == m4PktId && it.success }) m4Acked = true
                    }
                    if (!m4Acked) delay(15L)
                }
                if (!m4Acked) throw SessionFailException("M4_ACK", "EAPOL M4 ACK not seen")
                synchronized(ctrlLock) {
                    drainTxStatLocked("m4", maxReads = 32)
                }
            } finally {
                m4Mpdu.fill(0)
            }

            try {
                val gtkCipher = if (gtk.gtkBytes.size == 32) Mt7601uWpa2Connector.MT_CIPHER_TKIP else Mt7601uWpa2Connector.MT_CIPHER_AES_CCMP
                synchronized(ctrlLock) {
                    installWcidKey(stepConn, Mt7601uWpa2Connector.STA_WCID, ptk.tk, 0, Mt7601uWpa2Connector.MT_CIPHER_AES_CCMP, true)
                    ptkInstalled = true
                    installGroupKey(stepConn, Mt7601uWpa2Connector.VIF_IDX_0, Mt7601uWpa2Connector.GROUP_WCID_0, gtk.gtkBytes, gtk.keyId, gtkCipher)
                    installedGtkKeyIds += gtk.keyId
                    gtkInstalled = true
                }
            } finally {
                gtk.zeroSensitive()
            }
            return ptk
        } finally {
            validM3.zeroSensitive()
        }
    }

    private suspend fun awaitSyncM1(targetAp: Mt7601uWpa2Frames.Wpa2ApCandidate): Mt7601uWpa2Frames.ParsedEapolKey {
        val end = System.currentTimeMillis() + Mt7601uWpa2Connector.M1_WAIT_MS
        while (System.currentTimeMillis() < end && !disconnectRequested.get()) {
            val ret = stepConn.bulkTransfer(epRx, rxBuffer, rxBuffer.size, (end - System.currentTimeMillis()).toInt().coerceIn(10, 200))
            if (ret > 0) {
                val parsed = Mt7601uWpa2Frames.parseEapolBuffer(rxBuffer, ret, txPowerCfg.chipMac, targetAp.bssidBytes, wantM1 = true, wantM3 = false)
                if (parsed.eapolM1 != null) return parsed.eapolM1
            } else if (ret < 0) delay(2L)
        }
        throw SessionFailException("M1_TIMEOUT", "EAPOL M1 timed out")
    }

    private fun teardownLinkForReconnect() {
        vpnListener?.onLinkStateChanged(false)
        stopDataTxPipeline()
        stopRxThreadAndDrain()
        bestEffortDeauth()
        synchronized(ctrlLock) {
            stopMacAndWipeKeys(restoreSaved = false)
        }
        associated = false
        isOpenSession = false
        ptkInstalled = false
        gtkInstalled = false
        liveApRssiDbm = null
        cachedVpnLinkInfo = null
        ampduTxActive = false
        ampduTxWindow = 0
        ampduRxActive = false
        wcid1BaMask = 0
        addbaReqSent = false
        SpeedDebugController.updateAmpduStatus(false, 0, false)
        currentPtk?.let { p ->
            p.kck.fill(0); p.kek.fill(0); p.tk.fill(0); p.raw48.fill(0)
        }
        currentPtk = null
        nextRenewAtMs = Long.MAX_VALUE
    }

    private fun performHardwareCleanup() {
        cachedVpnLinkInfo = null
        liveApRssiDbm = null
        vpnListener?.onLinkStateChanged(false)
        if (!::stepConn.isInitialized) return
        if (!deviceDetached) {
            bestEffortDhcpRelease()
            bestEffortDeauth()
        }
        val errors = mutableListOf<String>()
        synchronized(ctrlLock) {
            runCatching { stopMacAndWipeKeys(restoreSaved = true) }
                .onFailure { errors += "${it.message}" }
            verifyMacSysCtrlStopped()
            runCatching {
                drainEp84(stepConn, epRx, rxBuffer)
                drainEp85(stepConn, epCmdIn)
            }
        }
        if (errors.isNotEmpty()) {
            fullLog(LogLevel.WARN, "Step 17a cleanup notes: ${errors.joinToString("; ")}", null)
        }
    }

    private fun bestEffortDhcpRelease() {
        val ap = currentAp ?: return
        val ip = leasedIpBytes ?: return
        val dstMac = routerMacBytes ?: return
        if ((!isOpenSession && !ptkInstalled) || !associated) return
        runCatching {
            val relMpdu = Mt7601uDhcpPingFrames.buildProtectedDhcpReleaseMpdu(
                apBssid = ap.bssidBytes,
                chipMac = txPowerCfg.chipMac,
                dstMac = dstMac,
                xid = currentXid,
                leasedIpBytes = ip,
                serverIdBytes = serverIdBytes,
                protectedBit = !isOpenSession,
            )
            val rc = rateController.currentRateCtl()
            val pid = rateController.currentPktId()
            lastTxRateCtl.set(rc)
            val pkt = Mt7601uWpa2CompleteFrames.buildProtectedTxPacketWithAck(
                mpdu = relMpdu,
                wcid = Mt7601uWpa2Connector.STA_WCID,
                pktId = pid,
                rateCtl = rc,
                wiv = isOpenSession,
            )
            if (stepConn.bulkTransfer(epTxMgmt, pkt, pkt.size, 800) == pkt.size) {
                dhcpReleaseSent = true
                Thread.sleep(20L)
            }
        }
    }

    private fun bestEffortDeauth() {
        val ap = currentAp ?: return
        if (!associated) return
        runCatching {
            val deauthMpdu = Mt7601uMgmtFrames.buildDeauthMpdu(ap.bssidBytes, txPowerCfg.chipMac, 3)
            val pkt = Mt7601uMgmtFrames.buildTxPacketWithAck(deauthMpdu, wcid = Mt7601uWpa2Connector.STA_WCID, pktId = nextPktId())
            if (stepConn.bulkTransfer(epTxMgmt, pkt, pkt.size, 800) == pkt.size) {
                deauthSent = true
                Thread.sleep(20L)
                synchronized(ctrlLock) { drainTxStatLocked("deauth") }
            }
        }
    }

    private fun stopMacAndWipeKeys(restoreSaved: Boolean) {
        runCatching {
            val bcn = readReg(stepConn, Mt7601uPassiveScanner.MT_BEACON_TIME_CFG)
            writeReg32(stepConn, Mt7601uPassiveScanner.MT_BEACON_TIME_CFG, bcn and Mt7601uPassiveScanner.MT_BEACON_TIME_CFG_STOP_MASK.inv())
        }
        runCatching { pollRegClear(stepConn, Mt7601uPassiveScanner.MT_USB_DMA_CFG, Mt7601uPassiveScanner.MT_USB_DMA_CFG_TX_BUSY, 50) }
        runCatching { pollRegClear(stepConn, Mt7601uPassiveScanner.MT_MAC_STATUS, Mt7601uPassiveScanner.MT_MAC_STATUS_TX, 50) }
        runCatching { writeReg32(stepConn, Mt7601uPassiveScanner.MT_MAC_SYS_CTRL, 0x00000000) }
        runCatching { pollRegClear(stepConn, Mt7601uPassiveScanner.MT_MAC_STATUS, Mt7601uPassiveScanner.MT_MAC_STATUS_RX, 50) }
        runCatching { pollRegClear(stepConn, Mt7601uPassiveScanner.MT_USB_DMA_CFG, Mt7601uPassiveScanner.MT_USB_DMA_CFG_RX_BUSY, 50) }
        runCatching { drainTxStatLocked("cleanup") }

        runCatching {
            var wiped = false
            if (ptkInstalled) {
                wipeWcidKey(stepConn, Mt7601uWpa2Connector.STA_WCID, savedRegs.wcid1Attr)
                wiped = true
            }
            if (gtkInstalled || installedGtkKeyIds.isNotEmpty()) {
                wipeWcidKey(stepConn, Mt7601uWpa2Connector.GROUP_WCID_0, savedRegs.wcid126Attr)
                for (kid in installedGtkKeyIds) wipeSharedKey(stepConn, Mt7601uWpa2Connector.VIF_IDX_0, kid)
                savedRegs.skeyMode0?.let { writeReg32(stepConn, Mt7601uWpa2Connector.skeyModeAddr(Mt7601uWpa2Connector.VIF_IDX_0), it) }
                wiped = true
            }
            keysWiped = wiped
        }

        if (restoreSaved) {
            fun put(addr: Int, v: Int?) { if (v != null) runCatching { writeReg32(stepConn, addr, v) } }
            put(Mt7601uWpa2Authenticator.MT_WCID_DROP_0, savedRegs.wcidDrop0)
            if (!ptkInstalled) put(Mt7601uWpa2Connector.wcidAttrAddr(Mt7601uWpa2Connector.STA_WCID), savedRegs.wcid1Attr)
            put(Mt7601uWpa2Authenticator.MT_WCID_1_ADDR_DW0, savedRegs.wcid1AddrDw0)
            put(Mt7601uWpa2Authenticator.MT_WCID_1_ADDR_DW1, savedRegs.wcid1AddrDw1)
            put(Mt7601uWpa2Authenticator.MT_MAC_BSSID_DW0, savedRegs.bssidDw0)
            put(Mt7601uWpa2Authenticator.MT_MAC_BSSID_DW1, savedRegs.bssidDw1)
            put(Mt7601uWpa2Authenticator.MT_BKOFF_SLOT_CFG, savedRegs.bkoffSlotCfg)
            put(Mt7601uWpa2Authenticator.MT_LEGACY_BASIC_RATE, savedRegs.legacyBasicRate)
            put(Mt7601uWpa2Authenticator.MT_HT_FBK_CFG0, savedRegs.htFbkCfg0)
            put(Mt7601uWpa2Authenticator.MT_HT_FBK_CFG1, savedRegs.htFbkCfg1)
            put(Mt7601uWpa2Authenticator.MT_LG_FBK_CFG0, savedRegs.lgFbkCfg0)
            put(Mt7601uWpa2Authenticator.MT_LG_FBK_CFG1, savedRegs.lgFbkCfg1)
            savedRegs.protCfg0to5?.forEachIndexed { idx, v -> put(Mt7601uMacInitializer.MT_CCK_PROT_CFG + idx * 4, v) }
            put(Mt7601uActiveScanner.MT_TX_ALC_CFG_0, savedRegs.txAlcCfg0)
            savedRegs.txPwrCfg0to4?.forEachIndexed { idx, v -> put(Mt7601uActiveScanner.MT_TX_PWR_CFG_0 + idx * 4, v) }
            put(Mt7601uActiveScanner.MT_TX_PWR_CFG_7, savedRegs.txPwrCfg7)
            put(Mt7601uActiveScanner.MT_TX_PWR_CFG_9, savedRegs.txPwrCfg9)
            put(Mt7601uWpa2Authenticator.MT_AUTO_RSP_CFG, savedRegs.autoRspCfg)
            put(Mt7601uPassiveScanner.MT_RX_FILTR_CFG, savedRegs.rxFilter)
            put(Mt7601uMacInitializer.MT_MAX_LEN_CFG, savedRegs.maxLenCfg)
            put(MT_EDCA_CFG_AC0, savedRegs.edcaCfgAc0)
            savedRegs.agcSave?.let { agc -> runCatching { writeBbpSerial(stepConn, 66, agc) } }
        }
    }

    private fun verifyMacSysCtrlStopped() {
        try {
            var rb = readReg(stepConn, Mt7601uPassiveScanner.MT_MAC_SYS_CTRL)
            if (rb != 0x00000000) {
                writeReg32(stepConn, Mt7601uPassiveScanner.MT_MAC_SYS_CTRL, 0x00000000)
                rb = readReg(stepConn, Mt7601uPassiveScanner.MT_MAC_SYS_CTRL)
            }
            macSysCtrlFinal = rb
            if (rb != 0x00000000) {
                macRestoreFailed = true
                val msg = "CRITICAL: MT_MAC_SYS_CTRL=${Mt7601uProtocol.formatU32Hex(rb)} != 0x00000000"
                emitBoth(LogLevel.ERROR, msg, null)
                onMacRestoreCriticalError(msg)
            } else {
                emitBoth(LogLevel.INFO, "Step 17a finally verified: MT_MAC_SYS_CTRL == 0x00000000", null)
            }
        } catch (e: Exception) {
            if (!deviceDetached) {
                macRestoreFailed = true
                val msg = "CRITICAL: MT_MAC_SYS_CTRL verify failed: ${e.message}"
                emitBoth(LogLevel.ERROR, msg, null)
                onMacRestoreCriticalError(msg)
            }
        }
    }

    private fun drainTxStatLocked(tag: String, maxReads: Int = 8): List<Mt7601uTxStatEntry> {
        val list = mutableListOf<Mt7601uTxStatEntry>()
        var dataStatUpdated = false
        for (i in 0 until maxReads) {
            val raw = readRegisterSafe(stepConn, Mt7601uActiveScanner.MT_TX_STAT_FIFO) ?: break
            val st = Mt7601uMgmtFrames.decodeTxStatFifo(raw)
            if (!st.valid) break
            val entry = st.toEntry()
            list += entry
            if (entry.ackReq && !entry.success) {
                SpeedDebugController.recordTxRetries(1)
            }
            if (tag == "data") {
                dataStatUpdated = true
                rateController.onTxStat(entry, strictPktIdMatch = true)?.let { note ->
                    fullLog(LogLevel.INFO, "Step 17a: $note", null)
                }
            }
        }
        if (dataStatUpdated) {
            val curRc = rateController.currentRateCtl()
            lastTxRateCtl.set(curRc)
            SpeedDebugController.updatePhyAndRate(
                phyLabel = rateController.currentPhyLabel(),
                rateMbps = rateController.currentMbps(),
                rateCtlHex = "0x%04X".format(curRc and 0xFFFF),
                fallbackReason = rateController.currentFallbackReason(),
                perRateTxStats = rateController.formatPerRateStatsSummary(),
            )
        }
        return list
    }

    private fun installWcidKey(conn: UsbDeviceConnection, wcid: Int, keyBytes: ByteArray, keyIdx: Int, cipher: Int, pairwise: Boolean) {
        val padded = ByteArray(32)
        try {
            keyBytes.copyInto(padded, 0, 0, minOf(keyBytes.size, 32))
            val base = Mt7601uWpa2Connector.wcidKeyAddr(wcid)
            for (w in 0 until 8) writeReg32(conn, base + w * 4, Mt7601uProtocol.decodeLe32(padded, w * 4))
        } finally {
            padded.fill(0)
        }
        val ivBase = Mt7601uWpa2Connector.wcidIvAddr(wcid)
        writeReg32(conn, ivBase, 0x20000001 or ((keyIdx and 0x03) shl 30))
        writeReg32(conn, ivBase + 4, 0x00000000)
        val attrAddr = Mt7601uWpa2Connector.wcidAttrAddr(wcid)
        var nextAttr = readReg(conn, attrAddr) and Mt7601uWpa2Connector.MT_WCID_ATTR_CIPHER_CLEAR_MASK.inv()
        nextAttr = nextAttr or ((cipher and 0x07) shl 1) or (((cipher ushr 3) and 0x01) shl 10)
        if (pairwise) nextAttr = nextAttr or Mt7601uWpa2Connector.MT_WCID_ATTR_PAIRWISE
        writeReg32(conn, attrAddr, nextAttr)
    }

    private fun installGroupKey(conn: UsbDeviceConnection, vifIdx: Int, groupWcid: Int, keyBytes: ByteArray, keyIdx: Int, cipher: Int) {
        installWcidKey(conn, groupWcid, keyBytes, keyIdx, cipher, pairwise = false)
        val padded = ByteArray(32)
        try {
            keyBytes.copyInto(padded, 0, 0, minOf(keyBytes.size, 32))
            val skeyBase = Mt7601uWpa2Connector.skeyAddr(vifIdx, keyIdx)
            for (w in 0 until 8) writeReg32(conn, skeyBase + w * 4, Mt7601uProtocol.decodeLe32(padded, w * 4))
        } finally {
            padded.fill(0)
        }
        val modeAddr = Mt7601uWpa2Connector.skeyModeAddr(vifIdx)
        val shift = 4 * ((keyIdx and 0x03) + 4 * (vifIdx and 0x01))
        val nextMode = (readReg(conn, modeAddr) and (0x0F shl shift).inv()) or ((cipher and 0x0F) shl shift)
        writeReg32(conn, modeAddr, nextMode)
    }

    private fun wipeWcidKey(conn: UsbDeviceConnection, wcid: Int, savedAttr: Int?) {
        val base = Mt7601uWpa2Connector.wcidKeyAddr(wcid)
        for (w in 0 until 8) writeReg32(conn, base + w * 4, 0x00000000)
        val ivBase = Mt7601uWpa2Connector.wcidIvAddr(wcid)
        writeReg32(conn, ivBase, 0x00000000)
        writeReg32(conn, ivBase + 4, 0x00000000)
        writeReg32(conn, Mt7601uWpa2Connector.wcidAttrAddr(wcid), savedAttr ?: 0x00000001)
    }

    private fun wipeSharedKey(conn: UsbDeviceConnection, vifIdx: Int, keyIdx: Int) {
        val skeyBase = Mt7601uWpa2Connector.skeyAddr(vifIdx, keyIdx)
        for (w in 0 until 8) writeReg32(conn, skeyBase + w * 4, 0x00000000)
    }

    private suspend fun setChannelWithTxPower(conn: UsbDeviceConnection, channel: Int, lnaGain: Int, chanPower: Int, pwrCfg0: Int) {
        sendMcuCmd(conn, Mt7601uPassiveScanner.CMD_RANDOM_WRITE, Mt7601uPassiveScanner.buildRandomWriteRfPayload(Mt7601uPassiveScanner.buildFreqPlanRfPairs(channel)))
        val alcCur = synchronized(ctrlLock) { readReg(conn, Mt7601uActiveScanner.MT_TX_ALC_CFG_0) }
        synchronized(ctrlLock) { writeReg32(conn, Mt7601uActiveScanner.MT_TX_ALC_CFG_0, (alcCur and 0x3F3F.inv()) or (chanPower and 0x3F)) }
        sendMcuCmd(conn, Mt7601uPassiveScanner.CMD_RANDOM_WRITE, Mt7601uCalibrator.buildRandomWriteBbpPayload(Mt7601uPassiveScanner.buildChannelBbpGainPairs(lnaGain)))
        synchronized(ctrlLock) {
            writeRfCsr(conn, 0, 4, 0x0A)
            writeRfCsr(conn, 0, 5, 0x20)
            val b0r4 = readRfCsr(conn, 0, 4)
            writeRfCsr(conn, 0, 4, (b0r4 and 0xFF) or 0x80)
        }
        delay(2L)
        synchronized(ctrlLock) {
            val r4Old = readBbpSerial(conn, 4)
            if ((r4Old and 0x18) != 0) writeBbpSerial(conn, 4, r4Old and 0x18.inv())
        }
        sendMcuCmd(conn, Mt7601uPassiveScanner.CMD_CALIBRATION_OP, Mt7601uCalibrator.buildCalibrationPayload(Mt7601uPassiveScanner.MCU_CAL_BW, 0x00010001))
        sendMcuCmd(conn, Mt7601uPassiveScanner.CMD_CALIBRATION_OP, Mt7601uCalibrator.buildCalibrationPayload(Mt7601uPassiveScanner.MCU_CAL_BW, 0x00010000))
        synchronized(ctrlLock) {
            if (channel != 14) {
                writeBbpSerial(conn, 4, readBbpSerial(conn, 4) and 0x20.inv())
                writeBbpSerial(conn, 178, 0xFF)
            } else {
                writeBbpSerial(conn, 4, 0x60)
                writeBbpSerial(conn, 178, 0x00)
            }
            writeReg32(conn, Mt7601uActiveScanner.MT_TX_PWR_CFG_0, pwrCfg0)
            writeBbpSerial(conn, 66, Mt7601uPassiveScanner.computeAgcDefault(lnaGain))
        }
    }

    private suspend fun sendMcuCmd(conn: UsbDeviceConnection, cmd: Int, payload: ByteArray) {
        val buf = ByteArray(maxOf(Mt7601uMcuTester.MCU_RESP_URB_SIZE, epCmdIn.maxPacketSize))
        for (retry in 0..1) {
            val seq = nextMcuSeq()
            val pkt = Mt7601uMcuTester.buildMcuCommandPacket(payload, seq, cmd)
            val outRet = conn.bulkTransfer(epCmdOut, pkt, pkt.size, Mt7601uCalibrator.MCU_CMD_SEND_TIMEOUT_MS)
            if (outRet != pkt.size) throw SessionFailException("MCU_OUT", "ret=$outRet")
            for (attempt in 1..Mt7601uCalibrator.MCU_CAL_WAIT_ATTEMPTS) {
                val inRet = conn.bulkTransfer(epCmdIn, buf, buf.size, Mt7601uCalibrator.MCU_CAL_WAIT_TIMEOUT_MS)
                if (inRet > 0) {
                    val hdr = Mt7601uMcuTester.parseResponseHeader(buf.copyOfRange(0, inRet.coerceAtMost(buf.size)))
                    if (hdr != null && hdr.isCmdDone && hdr.seq == seq) return
                }
            }
            drainEp85(conn, epCmdIn)
        }
        throw SessionFailException("MCU_TIMEOUT", "cmd=0x%02X".format(cmd))
    }

    private fun chipOnOff(conn: UsbDeviceConnection, enable: Boolean) {
        val cur = readReg(conn, Mt7601uPassiveScanner.MT_WLAN_FUN_CTRL)
        writeReg32(conn, Mt7601uPassiveScanner.MT_WLAN_FUN_CTRL, cur)
        Thread.sleep(1L)
        val next = if (enable) cur or 0x03 else cur and 0x01.inv()
        writeReg32(conn, Mt7601uPassiveScanner.MT_WLAN_FUN_CTRL, next)
        Thread.sleep(1L)
        if (enable) {
            for (i in 1..200) {
                val cmb = readReg(conn, Mt7601uPassiveScanner.MT_CMB_CTRL)
                if ((cmb and Mt7601uPassiveScanner.MT_CMB_CTRL_XTAL_RDY) != 0 &&
                    (cmb and Mt7601uPassiveScanner.MT_CMB_CTRL_PLL_LD) != 0
                ) return
                Thread.sleep(1L)
            }
        }
    }

    private fun waitWpdmaIdle(conn: UsbDeviceConnection, stage: String, maxPolls: Int) {
        val mask = Mt7601uPassiveScanner.MT_WPDMA_GLO_CFG_TX_DMA_BUSY or Mt7601uPassiveScanner.MT_WPDMA_GLO_CFG_RX_DMA_BUSY
        for (i in 1..maxPolls) {
            if ((readReg(conn, Mt7601uPassiveScanner.MT_WPDMA_GLO_CFG) and mask) == 0) return
            Thread.sleep(1L)
        }
        throw SessionFailException("WPDMA($stage)", "DMA busy")
    }

    private fun pollRegClear(conn: UsbDeviceConnection, offset: Int, mask: Int, maxPolls: Int): Boolean {
        for (i in 1..maxPolls) {
            if ((readReg(conn, offset) and mask) == 0) return true
            if (i < maxPolls) Thread.sleep(2L)
        }
        return false
    }

    private fun readFull256EepromFromEfuse(conn: UsbDeviceConnection): ByteArray {
        val out = ByteArray(Mt7601uEepromReader.MT7601U_EEPROM_SIZE)
        for (addr in 0 until Mt7601uEepromReader.MT7601U_EEPROM_SIZE step 16) {
            val ctrl0 = readReg(conn, Mt7601uEepromReader.MT_EFUSE_CTRL)
            writeReg32(conn, Mt7601uEepromReader.MT_EFUSE_CTRL, Mt7601uEepromReader.buildEfuseCtrlKickValue(ctrl0, addr, Mt7601uEepromReader.MT_EE_READ))
            var ctrlAfter = 0
            for (p in 1..100) {
                ctrlAfter = readReg(conn, Mt7601uEepromReader.MT_EFUSE_CTRL)
                if ((ctrlAfter and Mt7601uEepromReader.MT_EFUSE_CTRL_KICK) == 0) break
                Thread.sleep(1L)
            }
            if ((ctrlAfter and Mt7601uEepromReader.MT_EFUSE_CTRL_AOUT_MASK) == Mt7601uEepromReader.MT_EFUSE_CTRL_AOUT_MASK) {
                for (b in 0 until 16) out[addr + b] = 0xFF.toByte()
            } else {
                for (w in 0 until 4) Mt7601uProtocol.writeLe32(out, addr + w * 4, readReg(conn, Mt7601uEepromReader.MT_EFUSE_DATA_BASE + (w shl 2)))
            }
        }
        return out
    }

    private fun drainEp85(conn: UsbDeviceConnection, epIn: UsbEndpoint) {
        val b = ByteArray(maxOf(Mt7601uMcuTester.MCU_RESP_URB_SIZE, epIn.maxPacketSize))
        repeat(Mt7601uActiveScanner.MAX_EP_DRAIN_READS) {
            if (conn.bulkTransfer(epIn, b, b.size, Mt7601uActiveScanner.MCU_DRAIN_TIMEOUT_MS) <= 0) return
        }
    }

    private fun drainEp84(conn: UsbDeviceConnection, ep: UsbEndpoint, b: ByteArray) {
        repeat(Mt7601uActiveScanner.MAX_EP_DRAIN_READS) {
            if (conn.bulkTransfer(ep, b, b.size, Mt7601uActiveScanner.MCU_DRAIN_TIMEOUT_MS) <= 0) return
        }
    }

    private fun writeBbpSerial(conn: UsbDeviceConnection, reg: Int, v: Int) {
        waitBbpBusy(conn)
        writeReg32(conn, Mt7601uBbpInitializer.MT_BBP_CSR_CFG, Mt7601uBbpInitializer.buildBbpSerialWriteCommand(reg, v))
        waitBbpBusy(conn)
    }

    private fun readBbpSerial(conn: UsbDeviceConnection, reg: Int): Int {
        waitBbpBusy(conn)
        writeReg32(conn, Mt7601uBbpInitializer.MT_BBP_CSR_CFG, Mt7601uBbpInitializer.buildBbpSerialReadCommand(reg))
        return Mt7601uBbpInitializer.extractBbpValue(waitBbpBusy(conn))
    }

    private fun waitBbpBusy(conn: UsbDeviceConnection): Int {
        for (i in 1..Mt7601uBbpInitializer.BBP_CSR_BUSY_POLL_ATTEMPTS) {
            val v = readReg(conn, Mt7601uBbpInitializer.MT_BBP_CSR_CFG)
            if (!Mt7601uBbpInitializer.isBbpBusy(v)) return v
            Thread.sleep(Mt7601uBbpInitializer.BBP_CSR_BUSY_POLL_DELAY_MS)
        }
        throw SessionFailException("BBP_CSR", "BUSY timeout")
    }

    private fun writeRfCsr(conn: UsbDeviceConnection, bank: Int, offset: Int, v: Int) {
        waitRfKick(conn)
        writeReg32(conn, Mt7601uRfInitializer.MT_RF_CSR_CFG, Mt7601uRfInitializer.buildRfCsrWriteCommand(bank, offset, v))
    }

    private fun readRfCsr(conn: UsbDeviceConnection, bank: Int, offset: Int): Int {
        waitRfKick(conn)
        writeReg32(conn, Mt7601uRfInitializer.MT_RF_CSR_CFG, Mt7601uRfInitializer.buildRfCsrReadCommand(bank, offset))
        return Mt7601uRfInitializer.extractRfData(waitRfKick(conn))
    }

    private fun waitRfKick(conn: UsbDeviceConnection): Int {
        for (i in 1..Mt7601uRfInitializer.RF_CSR_KICK_POLL_ATTEMPTS) {
            val v = readReg(conn, Mt7601uRfInitializer.MT_RF_CSR_CFG)
            if (!Mt7601uRfInitializer.isRfKickBusy(v)) return v
            Thread.sleep(Mt7601uRfInitializer.RF_CSR_KICK_POLL_DELAY_MS)
        }
        throw SessionFailException("RF_CSR", "KICK timeout")
    }

    private fun readRegisterSafe(conn: UsbDeviceConnection, offset: Int): Int? {
        val b = ByteArray(Mt7601uProtocol.MT_VEND_BUF_SIZE)
        val r = conn.controlTransfer(Mt7601uProtocol.BM_REQUEST_TYPE_VENDOR_IN, Mt7601uProtocol.MT_VEND_MULTI_READ, 0, offset, b, b.size, Mt7601uProtocol.MT_VEND_REQ_TOUT_MS)
        return if (r == b.size) Mt7601uProtocol.decodeLe32(b) else null
    }

    private fun readReg(conn: UsbDeviceConnection, offset: Int): Int {
        val b = ByteArray(Mt7601uProtocol.MT_VEND_BUF_SIZE)
        for (attempt in 1..Mt7601uProtocol.MT_VEND_REQ_MAX_RETRY) {
            val r = conn.controlTransfer(Mt7601uProtocol.BM_REQUEST_TYPE_VENDOR_IN, Mt7601uProtocol.MT_VEND_MULTI_READ, 0, offset, b, b.size, Mt7601uProtocol.MT_VEND_REQ_TOUT_MS)
            if (r == b.size) return Mt7601uProtocol.decodeLe32(b)
            if (attempt < Mt7601uProtocol.MT_VEND_REQ_MAX_RETRY) Thread.sleep(Mt7601uProtocol.MT_VEND_RETRY_DELAY_MS)
        }
        throw SessionFailException("REG_IN(0x%04X)".format(offset), "controlTransfer IN failed")
    }

    private fun writeReg32(conn: UsbDeviceConnection, offset: Int, value: Int) {
        writeVendorSingle(conn, value and 0xFFFF, offset)
        writeVendorSingle(conn, (value ushr 16) and 0xFFFF, offset + 2)
    }

    private fun writeVendorSingle(conn: UsbDeviceConnection, wVal: Int, wIdx: Int) {
        for (attempt in 1..Mt7601uProtocol.MT_VEND_REQ_MAX_RETRY) {
            val r = conn.controlTransfer(Mt7601uProtocol.BM_REQUEST_TYPE_VENDOR_OUT, Mt7601uProtocol.MT_VEND_WRITE, wVal, wIdx, null, 0, Mt7601uProtocol.MT_VEND_REQ_TOUT_MS)
            if (r >= 0) return
            if (attempt < Mt7601uProtocol.MT_VEND_REQ_MAX_RETRY) Thread.sleep(Mt7601uProtocol.MT_VEND_RETRY_DELAY_MS)
        }
        throw SessionFailException("REG_OUT(0x%04X)".format(wIdx), "controlTransfer OUT failed")
    }

    private fun findPktRxInEndpoint(intf: UsbInterface): UsbEndpoint? {
        var fallback: UsbEndpoint? = null
        for (i in 0 until intf.endpointCount) {
            val ep = intf.getEndpoint(i)
            if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK && ep.direction == UsbConstants.USB_DIR_IN) {
                if (ep.address == Mt7601uActiveScanner.MT_EP_IN_PKT_RX) return ep
                if (fallback == null) fallback = ep
            }
        }
        return fallback
    }

    private fun findCmdRespInEndpoint(intf: UsbInterface): UsbEndpoint? {
        val ins = mutableListOf<UsbEndpoint>()
        for (i in 0 until intf.endpointCount) {
            val ep = intf.getEndpoint(i)
            if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK && ep.direction == UsbConstants.USB_DIR_IN) {
                if (ep.address == Mt7601uActiveScanner.MT_EP_IN_CMD_RESP) return ep
                ins += ep
            }
        }
        return ins.getOrNull(1) ?: ins.firstOrNull()
    }

    private fun nextPktId(): Int = ((pktIdCounter.getAndIncrement() - 1) % 15) + 1

    private fun computeUptimeSeconds(): Long {
        val cStart = connectEstablishedAtMs ?: return 0L
        return ((System.currentTimeMillis() - cStart) / 1000L).coerceAtLeast(0L)
    }

    private fun publishSnapshot(
        state: SessionConnectionState,
        statusText: String,
        macZero: Boolean? = null,
    ) {
        val rc = rateController.currentRateCtl()
        lastTxRateCtl.set(rc)
        val rcHex = "0x%04X".format(rc and 0xFFFF)
        val fallbackStr = rateController.currentFallbackReason()
        val perRateStr = rateController.formatPerRateStatsSummary()
        SpeedDebugController.updatePhyAndRate(
            phyLabel = rateController.currentPhyLabel(),
            rateMbps = rateController.currentMbps(),
            rateCtlHex = rcHex,
            fallbackReason = fallbackStr,
            perRateTxStats = perRateStr,
        )
        onSnapshot(
            Mt7601uSessionSnapshot(
                state = state,
                statusText = statusText,
                ssid = currentAp?.ssid ?: trimmedSsid,
                apBssid = currentAp?.bssidString,
                channel = currentAp?.channel,
                apRssiDbm = liveApRssiDbm ?: currentAp?.rssiDbm,
                leasedIp = leasedIpStr,
                subnetMask = subnetMaskStr,
                routerIp = routerIpStr,
                dnsServers = dnsServersList.joinToString(", ").ifEmpty { null },
                currentTxRateMbps = rateController.currentMbps(),
                currentPhyMode = rateController.currentPhyLabel(),
                activeRateCtlHex = rcHex,
                rateFallbackReason = fallbackStr,
                htTag45Sent = htTag45Sent,
                apHtSummary = apHtSummaryText,
                assocStatusText = assocStatusText,
                htRatesEnabledRuntime = htRatesEnabledRuntime ?: SpeedDebugController.currentSettings().htRatesEnabled,
                perRateTxStats = perRateStr,
                uptimeSec = computeUptimeSeconds(),
                keepalivesSent = keepalivesSent.get(),
                groupRekeysHandled = groupRekeysHandled.get(),
                groupFramesDecryptedOk = groupFramesDecryptedOk.get(),
                dhcpRenewalsCompleted = dhcpRenewalsCompleted.get(),
                arpRepliesSent = arpRepliesSent.get(),
                rxDropCount = rxMalformedDrops.get(),
                rxErrorCount = rxCrcErrors.get() + rxIcvErrors.get() + rxMicErrors.get() + rxUsbErrors.get(),
                reconnectCount = reconnectCount.get(),
                linkStayedUp60s = linkStayedUp60s,
                macSysCtrlVerifiedZero = macZero,
                restoreFailed = macRestoreFailed,
            ),
        )
    }

    private fun buildFinalResult(
        failed: Boolean,
        failureReason: String?,
        uptimeSec: Long,
        macZero: Boolean,
    ): Mt7601uSessionResult {
        val rxDrop = rxMalformedDrops.get()
        val rxErr = rxCrcErrors.get() + rxIcvErrors.get() + rxMicErrors.get() + rxUsbErrors.get()
        val errDetails = "crc=${rxCrcErrors.get()}, icv=${rxIcvErrors.get()}, mic=${rxMicErrors.get()}, usb=${rxUsbErrors.get()}, badLenOrSeg=$rxDrop"
        val perRateStr = rateController.formatPerRateStatsSummary()
        val headline = if (failed) {
            "Step 17a FAIL ($disconnectReason)"
        } else {
            "Step 17a: ${leasedIpStr ?: "N/A"} | 60s=${if (linkStayedUp60s) "yes" else "no"} | TX=${rateController.currentMbps()}M | Rekeys=${groupRekeysHandled.get()} | MAC_SYS_CTRL=${if (macZero) "0x00000000" else "FAIL"}"
        }
        return Mt7601uSessionResult(
            targetSsid = trimmedSsid,
            apBssid = currentAp?.bssidString,
            apChannel = currentAp?.channel,
            apRssiDbm = currentAp?.rssiDbm,
            leasedIp = leasedIpStr,
            subnetMask = subnetMaskStr,
            routerIp = routerIpStr,
            routerMac = routerMacStr,
            dnsServers = dnsServersList.joinToString(", ").ifEmpty { null },
            leaseTimeSec = leaseTimeSec,
            t1Sec = t1Sec,
            linkStayedUp60s = linkStayedUp60s,
            uptimeSec = uptimeSec,
            currentTxRateMbps = rateController.currentMbps(),
            txRateSummary = rateController.formatSummary(),
            perRateTxStats = perRateStr,
            routerPingSent = routerPingSent,
            routerPingReplies = routerPingReplies,
            routerPingRttsMs = routerPingRttsMs.toList(),
            publicPingSent = publicPingSent,
            publicPingReplies = publicPingReplies,
            publicPingRttsMs = publicPingRttsMs.toList(),
            publicPingNote = publicPingNote,
            dnsServerUsed = dnsServerUsed,
            dnsQueryDomain = dnsQueryDomain,
            dnsQueryResult = dnsQueryResult,
            keepalivesSent = keepalivesSent.get(),
            groupRekeysHandled = groupRekeysHandled.get(),
            groupFramesDecryptedOk = groupFramesDecryptedOk.get(),
            dhcpRenewalsCompleted = dhcpRenewalsCompleted.get(),
            arpRepliesSent = arpRepliesSent.get(),
            reconnectCount = reconnectCount.get(),
            rxTotalFrames = rxTotalFrames.get(),
            rxDropCount = rxDrop,
            rxErrorCount = rxErr,
            rxErrorDetails = errDetails,
            dhcpReleaseSent = dhcpReleaseSent,
            keysWiped = keysWiped,
            deauthSent = deauthSent,
            macSysCtrlFinal = macSysCtrlFinal,
            macSysCtrlVerifiedZero = macZero,
            disconnectedReason = disconnectReason,
            elapsedMs = (System.currentTimeMillis() - sessionStartMs).coerceAtLeast(0L),
            summaryHeadline = headline,
            failed = failed,
            failureReason = failureReason,
            dropReason = lastDropReason,
        )
    }

    private fun emitStep17aSummary(result: Mt7601uSessionResult) {
        val macHex = if (result.macSysCtrlFinal == -1) "N/A" else Mt7601uProtocol.formatU32Hex(result.macSysCtrlFinal)
        val title = "=== STEP 17a SUMMARY: ${if (result.failed) "FAIL" else "PASS"} ==="
        val detail = listOf(
            "Link 60s=${if (result.linkStayedUp60s) "yes" else "no"} (uptime=${result.uptimeSec}s) | TX rate=${result.txRateSummary}",
            "Per-rate TX stats: ${result.perRateTxStats}",
            "1000B Ping Router=${result.routerPingReplies}/${result.routerPingSent} | 8.8.8.8=${result.publicPingReplies}/${result.publicPingSent} | DNS=${result.dnsQueryResult}",
            "Keepalives=${result.keepalivesSent} | GroupRekeys=${result.groupRekeysHandled} | GroupDecryptOK=${result.groupFramesDecryptedOk} | RX errs=${result.rxErrorCount} drops=${result.rxDropCount}",
            "MAC_SYS_CTRL=$macHex (verifiedZero=${result.macSysCtrlVerifiedZero}) | Reason=${result.disconnectedReason}",
        ).joinToString("\n")
        emitBoth(if (result.failed) LogLevel.ERROR else LogLevel.SUCCESS, title, detail)
    }

    private fun zeroSensitiveData() {
        passphraseBuf.fill('\u0000')
        pmkBytes?.fill(0)
        pmkBytes = null
        currentPtk?.let {
            it.kck.fill(0); it.kek.fill(0); it.tk.fill(0); it.raw48.fill(0)
        }
        currentPtk = null
        cachedM1FromAssoc?.zeroSensitive()
        cachedM1FromAssoc = null
    }

    private val emitBoth: (LogLevel, String, String?) -> Unit = { lvl, title, detail ->
        log(lvl, title, detail)
        if (fullLog !== log) fullLog(lvl, title, detail)
    }
}
