package com.example.usb

import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class SpeedTestHistoryEntry(
    val timestampMs: Long,
    val downloadMbps: Double,
    val uploadMbps: Double,
    val summary: String,
    val succeeded: Boolean,
)

data class SpeedDebugSettings(
    val parallelRxUrbs: Boolean = false,
    val txBatchQueue: Boolean = false,
    val vpnFastLoop: Boolean = false,
    val mtu1500: Boolean = false,
    val htRatesEnabled: Boolean = true,
    val txAggregationEnabled: Boolean = false,
    val rxAggregationEnabled: Boolean = false,
    val ampduAggregationEnabled: Boolean = false,
    val blockDnsAaaaEnabled: Boolean = true,
    val dropQuicUdp443: Boolean = false,
    val speedTestTargetUrl: String = DEFAULT_SPEED_TEST_URL,
) {
    val activeMtu: Int
        get() = if (mtu1500) 1500 else 1400

    companion object {
        const val DEFAULT_SPEED_TEST_URL = "https://speed.cloudflare.com/__down?bytes=25000000"
        const val DEFAULT_SPEED_TEST_UPLOAD_URL = "https://speed.cloudflare.com/__up"
    }
}

data class SpeedDebugTelemetry(
    val txMbps: Double = 0.0,
    val rxMbps: Double = 0.0,
    val peakTxMbps: Double = 0.0,
    val peakRxMbps: Double = 0.0,
    val totalTxBytes: Long = 0L,
    val totalRxBytes: Long = 0L,
    val totalTxPackets: Long = 0L,
    val txRetries: Long = 0L,
    val rxErrors: Long = 0L,
    val drops: Long = 0L,
    val txQueueFullDrops: Long = 0L,
    val rxDropBroadcastOther: Long = 0L,
    val rxDropIpv6: Long = 0L,
    val rxDropDecrypt: Long = 0L,
    val rxDropQueue: Long = 0L,
    val rxDropMalformed: Long = 0L,
    val queueDepthAvg: Double = 0.0,
    val queueDepthMax: Int = 0,
    val currentQueueDepth: Int = 0,
    val usbReadAvgMs: Double = 0.0,
    val usbReadMaxMs: Double = 0.0,
    val usbReadIdleWaitAvgMs: Double = 0.0,
    val usbReadIdleWaitMaxMs: Double = 0.0,
    val usbWriteAvgMs: Double = 0.0,
    val usbWriteMaxMs: Double = 0.0,
    val usbWritePerTransferAvgMs: Double = 0.0,
    val usbWritePerTransferMaxMs: Double = 0.0,
    val txPacketsPerTransferAvg: Double = 0.0,
    val packetProcAvgMs: Double = 0.0,
    val packetProcMaxMs: Double = 0.0,
    val vpnTunAvgMs: Double = 0.0,
    val vpnTunMaxMs: Double = 0.0,
    val deauthOrHandshakeFailed: Boolean = false,
    val lastAuthFailureDetail: String? = null,
    val activePhyLabel: String = "OFDM",
    val activeRateMbps: Int = 54,
    val activeRateCtlHex: String = "0x4007",
    val rateFallbackReason: String = "none",
    val htTag45Sent: Boolean? = null,
    val apHtSummary: String? = null,
    val assocStatusText: String? = null,
    val perRateTxStats: String = "none",
    val speedTestRunning: Boolean = false,
    val speedTestPhase: String = "Idle",
    val speedTestDownloadMbps: Double = 0.0,
    val speedTestUploadMbps: Double = 0.0,
    val speedTestSummary: String = "Tap Start Dongle Speed Test to measure throughput.",
    val speedTestHistory: List<SpeedTestHistoryEntry> = emptyList(),
    val lastOneSecSummary: String = "",
    val txAckOrDnsDrops: Long = 0L,
    val txDnsPackets: Long = 0L,
    val rxDnsPackets: Long = 0L,
    val txQuicUdp443: Long = 0L,
    val rxQuicUdp443: Long = 0L,
    val txMssClamped: Long = 0L,
    val rxMssClamped: Long = 0L,
    val txIpv4Fragmented: Long = 0L,
    val rxIpv4Fragments: Long = 0L,
    val txIcmpFragNeededSent: Long = 0L,
    val txDropIpv6: Long = 0L,
    val rxChecksumErrors: Long = 0L,
    val rxChecksumHwFlagged: Long = 0L,
    val rxChecksumHwFalsePositives: Long = 0L,
    val rxChecksumSwCorruptDrops: Long = 0L,
    val rxChecksumSamples: List<String> = emptyList(),
    val rxAmsduDecoded: Long = 0L,
    val rxAmsduSubframes: Long = 0L,
    val rxFragReassembled: Long = 0L,
    val rxFragDrops: Long = 0L,
    val rxDupDrops: Long = 0L,
    val usbRxMaxPacketSize: Int = 0,
    val usbTxMaxPacketSize: Int = 0,
    val usbSpeedModeLabel: String = "Unknown",
    val usbRxFailuresTotal: Long = 0L,
    val usbTxFailuresTotal: Long = 0L,
    val usbShortReadsTotal: Long = 0L,
    val usbUnexpectedResets: Long = 0L,
    val usbRxFailuresPerSec: Double = 0.0,
    val usbTxFailuresPerSec: Double = 0.0,
    val usbShortReadsPerSec: Double = 0.0,
    val usbPeakFailuresPerSec: Double = 0.0,
    val sustainedWindowSec: Int = 0,
    val sustainedQueueDepthAvg: Double = 0.0,
    val sustainedQueueDepthMax: Int = 0,
    val sustainedTxQueueDrops: Long = 0L,
    val sustainedTxCriticalDrops: Long = 0L,
    val sustainedTxPacketsPerTransferAvg: Double = 0.0,
    val sustainedUsbFailures: Long = 0L,
    val dnsFailCount: Long = 0L,
    val tcpResetOrTimeoutCount: Long = 0L,
    val ipv6RejectedCount: Long = 0L,
    val dnsAaaaBlockedCount: Long = 0L,
    val dnsAaaaStrippedCount: Long = 0L,
    val txQuicDropped: Long = 0L,
    val tcpTxRstCount: Long = 0L,
    val tcpRxRstCount: Long = 0L,
    val tcpSynTimeoutCount: Long = 0L,
    val tcpDataTimeoutCount: Long = 0L,
    val tcpFinTimeoutCount: Long = 0L,
    val tcpFailPortsSummary: String = "none",
    val tcpFailSizesSummary: String = "none",
    val ampduTxActive: Boolean = false,
    val ampduTxWindow: Int = 0,
    val ampduRxActive: Boolean = false,
)

private class LatencyWindowAccumulator {
    private var count: Long = 0L
    private var sumNs: Long = 0L
    private var maxNs: Long = 0L

    @Synchronized
    fun recordNs(durationNs: Long) {
        if (durationNs < 0L) return
        count++
        sumNs += durationNs
        if (durationNs > maxNs) maxNs = durationNs
    }

    @Synchronized
    fun snapshotAndReset(): Pair<Double, Double> {
        val avgMs = if (count > 0L) (sumNs.toDouble() / count.toDouble()) / 1_000_000.0 else 0.0
        val maxMs = maxNs.toDouble() / 1_000_000.0
        count = 0L
        sumNs = 0L
        maxNs = 0L
        return avgMs to maxMs
    }

    @Synchronized
    fun reset() {
        count = 0L
        sumNs = 0L
        maxNs = 0L
    }
}

private class QueueDepthWindowAccumulator {
    private var samples: Long = 0L
    private var sumDepth: Long = 0L
    private var windowMaxDepth: Int = 0
    private var allTimeMaxDepth: Int = 0
    @Volatile
    private var latestDepth: Int = 0

    @Synchronized
    fun record(depth: Int) {
        val clamped = depth.coerceAtLeast(0)
        latestDepth = clamped
        samples++
        sumDepth += clamped
        if (clamped > windowMaxDepth) windowMaxDepth = clamped
        if (clamped > allTimeMaxDepth) allTimeMaxDepth = clamped
    }

    @Synchronized
    fun snapshotAndResetWindow(): Triple<Double, Int, Int> {
        val avg = if (samples > 0L) sumDepth.toDouble() / samples.toDouble() else latestDepth.toDouble()
        val max = maxOf(windowMaxDepth, allTimeMaxDepth)
        samples = 0L
        sumDepth = 0L
        windowMaxDepth = 0
        return Triple(avg, max, latestDepth)
    }

    @Synchronized
    fun reset() {
        samples = 0L
        sumDepth = 0L
        windowMaxDepth = 0
        allTimeMaxDepth = 0
        latestDepth = 0
    }
}

private class TxTransferWindowAccumulator {
    private var transferCount: Long = 0L
    private var totalPackets: Long = 0L
    private var sumNs: Long = 0L
    private var maxNs: Long = 0L

    @Synchronized
    fun record(durationNs: Long, packetCount: Int) {
        if (durationNs >= 0L) {
            sumNs += durationNs
            if (durationNs > maxNs) maxNs = durationNs
        }
        transferCount++
        totalPackets += packetCount.coerceAtLeast(1)
    }

    @Synchronized
    fun snapshotAndReset(): Triple<Double, Double, Double> {
        val avgMs = if (transferCount > 0L) (sumNs.toDouble() / transferCount.toDouble()) / 1_000_000.0 else 0.0
        val maxMs = maxNs.toDouble() / 1_000_000.0
        val avgPkts = if (transferCount > 0L) totalPackets.toDouble() / transferCount.toDouble() else 0.0
        transferCount = 0L
        totalPackets = 0L
        sumNs = 0L
        maxNs = 0L
        return Triple(avgMs, maxMs, avgPkts)
    }

    @Synchronized
    fun reset() {
        transferCount = 0L
        totalPackets = 0L
        sumNs = 0L
        maxNs = 0L
    }
}

object SpeedDebugController {

    private val _settings = MutableStateFlow(SpeedDebugSettings())
    val settings: StateFlow<SpeedDebugSettings> = _settings.asStateFlow()

    private val _telemetry = MutableStateFlow(SpeedDebugTelemetry())
    val telemetry: StateFlow<SpeedDebugTelemetry> = _telemetry.asStateFlow()

    private val windowTxBytes = AtomicLong(0L)
    private val windowRxBytes = AtomicLong(0L)
    private val cumulativeTxBytes = AtomicLong(0L)
    private val cumulativeRxBytes = AtomicLong(0L)
    private val cumulativeTxPackets = AtomicLong(0L)
    private val txRetryCount = AtomicLong(0L)
    private val rxErrorCount = AtomicLong(0L)
    private val dropCount = AtomicLong(0L)
    private val txQueueFullDropCount = AtomicLong(0L)
    private val rxDropBroadcastOtherCount = AtomicLong(0L)
    private val rxDropIpv6Count = AtomicLong(0L)
    private val rxDropDecryptCount = AtomicLong(0L)
    private val rxDropQueueCount = AtomicLong(0L)
    private val rxDropMalformedCount = AtomicLong(0L)
    private val lastWindowAtMs = AtomicLong(0L)
    private val txAckOrDnsDropCount = AtomicLong(0L)
    private val txDnsPacketCount = AtomicLong(0L)
    private val rxDnsPacketCount = AtomicLong(0L)
    private val txQuicUdp443Count = AtomicLong(0L)
    private val rxQuicUdp443Count = AtomicLong(0L)
    private val txMssClampedCount = AtomicLong(0L)
    private val rxMssClampedCount = AtomicLong(0L)
    private val txIpv4FragmentedCount = AtomicLong(0L)
    private val rxIpv4FragmentCount = AtomicLong(0L)
    private val txIcmpFragNeededCount = AtomicLong(0L)
    private val txDropIpv6Count = AtomicLong(0L)
    private val rxChecksumErrorCount = AtomicLong(0L)
    private val rxChecksumHwFlaggedCount = AtomicLong(0L)
    private val rxChecksumHwFalsePositiveCount = AtomicLong(0L)
    private val rxChecksumSwCorruptDropCount = AtomicLong(0L)
    private val rxAmsduDecodedCount = AtomicLong(0L)
    private val rxAmsduSubframeCount = AtomicLong(0L)
    private val rxFragReassembledCount = AtomicLong(0L)
    private val rxFragDropCount = AtomicLong(0L)
    private val rxDupDropCount = AtomicLong(0L)
    private val dnsFailTotalCount = AtomicLong(0L)
    private val tcpResetOrTimeoutTotalCount = AtomicLong(0L)
    private val ipv6RejectedTotalCount = AtomicLong(0L)
    private val dnsAaaaBlockedTotalCount = AtomicLong(0L)
    private val dnsAaaaStrippedTotalCount = AtomicLong(0L)
    private val txQuicDroppedTotalCount = AtomicLong(0L)
    private val tcpTxRstTotalCount = AtomicLong(0L)
    private val tcpRxRstTotalCount = AtomicLong(0L)
    private val tcpSynTimeoutTotalCount = AtomicLong(0L)
    private val tcpDataTimeoutTotalCount = AtomicLong(0L)
    private val tcpFinTimeoutTotalCount = AtomicLong(0L)

    @Volatile
    private var currentTcpFailPortsSummary: String = "none"
    @Volatile
    private var currentTcpFailSizesSummary: String = "none"

    @Volatile
    private var currentAmpduTxActive: Boolean = false
    @Volatile
    private var currentAmpduTxWindow: Int = 0
    @Volatile
    private var currentAmpduRxActive: Boolean = false

    // USB Health counters (cumulative + 1s delta windows)
    private val usbRxFailureCount = AtomicLong(0L)
    private val usbTxFailureCount = AtomicLong(0L)
    private val usbShortReadCount = AtomicLong(0L)
    private val usbUnexpectedResetCount = AtomicLong(0L)
    private val windowUsbRxFailureCount = AtomicLong(0L)
    private val windowUsbTxFailureCount = AtomicLong(0L)
    private val windowUsbShortReadCount = AtomicLong(0L)
    private val windowTxPacketCount = AtomicLong(0L)
    private val windowTxTransferCount = AtomicLong(0L)
    private val windowTxQueueDropCount = AtomicLong(0L)
    private val windowTxCriticalDropCount = AtomicLong(0L)

    @Volatile
    private var currentUsbRxMaxPacketSize: Int = 0
    @Volatile
    private var currentUsbTxMaxPacketSize: Int = 0
    @Volatile
    private var currentUsbSpeedModeLabel: String = "Unknown"
    @Volatile
    private var peakUsbFailPerSec: Double = 0.0

    private const val MAX_RX_CSUM_SAMPLES = 6
    private val rxChecksumSampleList = ArrayDeque<String>(MAX_RX_CSUM_SAMPLES)

    private const val MAX_SPEED_TEST_HISTORY = 20
    private val speedTestHistoryList = ArrayDeque<SpeedTestHistoryEntry>(MAX_SPEED_TEST_HISTORY)

    private data class SustainedSecondBucket(
        val atMs: Long,
        val queueDepthAvg: Double,
        val queueDepthMax: Int,
        val txQueueDrops: Long,
        val txCriticalDrops: Long,
        val txPackets: Long,
        val txTransfers: Long,
        val usbFailures: Long,
    )

    private const val SUSTAINED_WINDOW_MAX_MS = 60_000L
    private const val SUSTAINED_MAX_BUCKETS = 60
    private val sustainedBuckets = ArrayDeque<SustainedSecondBucket>(SUSTAINED_MAX_BUCKETS)

    private val usbReadLatency = LatencyWindowAccumulator()
    private val usbReadIdleWaitLatency = LatencyWindowAccumulator()
    private val usbWriteLatency = LatencyWindowAccumulator()
    private val txTransferStats = TxTransferWindowAccumulator()
    private val packetProcLatency = LatencyWindowAccumulator()
    private val vpnTunLatency = LatencyWindowAccumulator()
    private val queueDepthStats = QueueDepthWindowAccumulator()

    @Volatile
    private var currentPhyLabel: String = "OFDM"

    @Volatile
    private var currentRateMbps: Int = 54

    @Volatile
    private var currentRateCtlHex: String = "0x4007"

    @Volatile
    private var currentFallbackReason: String = "none"

    @Volatile
    private var currentHtTag45Sent: Boolean? = null

    @Volatile
    private var currentApHtSummary: String? = null

    @Volatile
    private var currentAssocStatusText: String? = null

    @Volatile
    private var currentPerRateTxStats: String = "none"

    @Volatile
    private var deauthOrHandshakeFailedFlag: Boolean = false

    @Volatile
    private var lastAuthFailureDetailText: String? = null

    fun currentSettings(): SpeedDebugSettings = _settings.value

    fun setParallelRxUrbs(enabled: Boolean) {
        _settings.update { it.copy(parallelRxUrbs = enabled) }
    }

    fun setTxBatchQueue(enabled: Boolean) {
        _settings.update { it.copy(txBatchQueue = enabled) }
    }

    fun setVpnFastLoop(enabled: Boolean) {
        _settings.update { it.copy(vpnFastLoop = enabled) }
    }

    fun setMtu1500(enabled: Boolean) {
        _settings.update { it.copy(mtu1500 = enabled) }
    }

    fun setHtRatesEnabled(enabled: Boolean) {
        _settings.update { it.copy(htRatesEnabled = enabled) }
    }

    fun setTxAggregationEnabled(enabled: Boolean) {
        _settings.update { it.copy(txAggregationEnabled = enabled) }
    }

    fun setRxAggregationEnabled(enabled: Boolean) {
        _settings.update { it.copy(rxAggregationEnabled = enabled) }
    }

    fun setAmpduAggregationEnabled(enabled: Boolean) {
        _settings.update { it.copy(ampduAggregationEnabled = enabled) }
    }

    fun setBlockDnsAaaaEnabled(enabled: Boolean) {
        _settings.update { it.copy(blockDnsAaaaEnabled = enabled) }
    }

    fun setDropQuicUdp443(enabled: Boolean) {
        _settings.update { it.copy(dropQuicUdp443 = enabled) }
    }

    fun setSpeedTestTargetUrl(url: String) {
        _settings.update { it.copy(speedTestTargetUrl = url) }
    }

    fun resetSettingsToDefaults() {
        _settings.value = SpeedDebugSettings()
    }

    fun recordTxBytes(bytes: Long) {
        if (bytes <= 0L) return
        windowTxBytes.addAndGet(bytes)
        cumulativeTxBytes.addAndGet(bytes)
    }

    fun recordRxBytes(bytes: Long) {
        if (bytes <= 0L) return
        windowRxBytes.addAndGet(bytes)
        cumulativeRxBytes.addAndGet(bytes)
    }

    fun recordTxRetries(count: Long = 1L) {
        if (count <= 0L) return
        txRetryCount.addAndGet(count)
    }

    fun recordRxErrors(count: Long = 1L) {
        if (count <= 0L) return
        rxErrorCount.addAndGet(count)
    }

    fun recordDrops(count: Long = 1L) {
        if (count <= 0L) return
        dropCount.addAndGet(count)
    }

    fun recordRxDropBreakdown(
        broadcastOrOther: Long = 0L,
        ipv6: Long = 0L,
        decrypt: Long = 0L,
        rxQueue: Long = 0L,
        malformed: Long = 0L,
    ) {
        var total = 0L
        if (broadcastOrOther > 0L) {
            rxDropBroadcastOtherCount.addAndGet(broadcastOrOther)
            total += broadcastOrOther
        }
        if (ipv6 > 0L) {
            rxDropIpv6Count.addAndGet(ipv6)
            total += ipv6
        }
        if (decrypt > 0L) {
            rxDropDecryptCount.addAndGet(decrypt)
            total += decrypt
        }
        if (rxQueue > 0L) {
            rxDropQueueCount.addAndGet(rxQueue)
            total += rxQueue
        }
        if (malformed > 0L) {
            rxDropMalformedCount.addAndGet(malformed)
            total += malformed
        }
        if (total > 0L) {
            dropCount.addAndGet(total)
        }
    }

    fun recordTxQueueFullDrops(count: Long = 1L) {
        if (count <= 0L) return
        txQueueFullDropCount.addAndGet(count)
        windowTxQueueDropCount.addAndGet(count)
        dropCount.addAndGet(count)
    }

    fun recordTxAckOrDnsDrops(count: Long = 1L) {
        if (count <= 0L) return
        txAckOrDnsDropCount.addAndGet(count)
        windowTxCriticalDropCount.addAndGet(count)
        dropCount.addAndGet(count)
    }

    fun updateUsbEndpointMode(rxMaxPacketSize: Int, txMaxPacketSize: Int) {
        currentUsbRxMaxPacketSize = rxMaxPacketSize.coerceAtLeast(0)
        currentUsbTxMaxPacketSize = txMaxPacketSize.coerceAtLeast(0)
        currentUsbSpeedModeLabel = when {
            currentUsbRxMaxPacketSize >= 512 && currentUsbTxMaxPacketSize >= 512 ->
                "High-Speed (${currentUsbRxMaxPacketSize}/${currentUsbTxMaxPacketSize}B)"
            currentUsbRxMaxPacketSize > 0 || currentUsbTxMaxPacketSize > 0 ->
                "Full-Speed (${currentUsbRxMaxPacketSize}/${currentUsbTxMaxPacketSize}B - downgraded!)"
            else -> "Unknown"
        }
        _telemetry.update {
            it.copy(
                usbRxMaxPacketSize = currentUsbRxMaxPacketSize,
                usbTxMaxPacketSize = currentUsbTxMaxPacketSize,
                usbSpeedModeLabel = currentUsbSpeedModeLabel,
            )
        }
    }

    fun recordUsbRxFailure(count: Long = 1L) {
        if (count <= 0L) return
        usbRxFailureCount.addAndGet(count)
        windowUsbRxFailureCount.addAndGet(count)
    }

    fun recordUsbTxFailure(count: Long = 1L) {
        if (count <= 0L) return
        usbTxFailureCount.addAndGet(count)
        windowUsbTxFailureCount.addAndGet(count)
    }

    fun recordUsbShortRead(count: Long = 1L) {
        if (count <= 0L) return
        usbShortReadCount.addAndGet(count)
        windowUsbShortReadCount.addAndGet(count)
    }

    fun recordUsbUnexpectedReset() {
        usbUnexpectedResetCount.incrementAndGet()
    }

    fun recordTxIpv4InspectionCounters(
        isDns: Boolean = false,
        isQuicUdp443: Boolean = false,
        mssClamped: Boolean = false,
        fragmentCountSent: Long = 0L,
        icmpFragNeededSent: Boolean = false,
    ) {
        if (isDns) txDnsPacketCount.incrementAndGet()
        if (isQuicUdp443) txQuicUdp443Count.incrementAndGet()
        if (mssClamped) txMssClampedCount.incrementAndGet()
        if (fragmentCountSent > 0L) txIpv4FragmentedCount.addAndGet(fragmentCountSent)
        if (icmpFragNeededSent) txIcmpFragNeededCount.incrementAndGet()
    }

    fun recordTxIpv6Drop(count: Long = 1L) {
        if (count <= 0L) return
        txDropIpv6Count.addAndGet(count)
        dropCount.addAndGet(count)
    }

    fun recordDnsFailure(count: Long = 1L) {
        if (count <= 0L) return
        val total = dnsFailTotalCount.addAndGet(count)
        _telemetry.update { it.copy(dnsFailCount = total) }
    }

    fun recordTcpResetOrTimeout(count: Long = 1L) {
        if (count <= 0L) return
        val total = tcpResetOrTimeoutTotalCount.addAndGet(count)
        _telemetry.update { it.copy(tcpResetOrTimeoutCount = total) }
    }

    fun recordIpv6Rejected(count: Long = 1L) {
        if (count <= 0L) return
        val total = ipv6RejectedTotalCount.addAndGet(count)
        _telemetry.update { it.copy(ipv6RejectedCount = total) }
    }

    fun recordDnsAaaaBlocked(count: Long = 1L) {
        if (count <= 0L) return
        val total = dnsAaaaBlockedTotalCount.addAndGet(count)
        _telemetry.update { it.copy(dnsAaaaBlockedCount = total) }
    }

    fun recordDnsAaaaStripped(count: Long = 1L) {
        if (count <= 0L) return
        val total = dnsAaaaStrippedTotalCount.addAndGet(count)
        _telemetry.update { it.copy(dnsAaaaStrippedCount = total) }
    }

    fun recordTxQuicDropped(count: Long = 1L) {
        if (count <= 0L) return
        val totalDropped = txQuicDroppedTotalCount.addAndGet(count)
        val totalDrops = dropCount.addAndGet(count)
        _telemetry.update {
            it.copy(
                txQuicDropped = totalDropped,
                drops = totalDrops,
            )
        }
    }

    fun recordTcpFailureBreakdown(
        txRst: Long = 0L,
        rxRst: Long = 0L,
        synTimeouts: Long = 0L,
        dataTimeouts: Long = 0L,
        finTimeouts: Long = 0L,
        portSummary: String? = null,
        sizeSummary: String? = null,
    ) {
        val totalTxRst = if (txRst > 0L) tcpTxRstTotalCount.addAndGet(txRst) else tcpTxRstTotalCount.get()
        val totalRxRst = if (rxRst > 0L) tcpRxRstTotalCount.addAndGet(rxRst) else tcpRxRstTotalCount.get()
        val totalSynTo = if (synTimeouts > 0L) tcpSynTimeoutTotalCount.addAndGet(synTimeouts) else tcpSynTimeoutTotalCount.get()
        val totalDataTo = if (dataTimeouts > 0L) tcpDataTimeoutTotalCount.addAndGet(dataTimeouts) else tcpDataTimeoutTotalCount.get()
        val totalFinTo = if (finTimeouts > 0L) tcpFinTimeoutTotalCount.addAndGet(finTimeouts) else tcpFinTimeoutTotalCount.get()
        if (!portSummary.isNullOrBlank()) currentTcpFailPortsSummary = portSummary
        if (!sizeSummary.isNullOrBlank()) currentTcpFailSizesSummary = sizeSummary
        if (txRst > 0L || rxRst > 0L || synTimeouts > 0L || dataTimeouts > 0L || finTimeouts > 0L ||
            !portSummary.isNullOrBlank() || !sizeSummary.isNullOrBlank()
        ) {
            _telemetry.update {
                it.copy(
                    tcpTxRstCount = totalTxRst,
                    tcpRxRstCount = totalRxRst,
                    tcpSynTimeoutCount = totalSynTo,
                    tcpDataTimeoutCount = totalDataTo,
                    tcpFinTimeoutCount = totalFinTo,
                    tcpFailPortsSummary = currentTcpFailPortsSummary,
                    tcpFailSizesSummary = currentTcpFailSizesSummary,
                )
            }
        }
    }

    fun updateAmpduStatus(
        txActive: Boolean = currentAmpduTxActive,
        txWindow: Int = currentAmpduTxWindow,
        rxActive: Boolean = currentAmpduRxActive,
    ) {
        currentAmpduTxActive = txActive
        currentAmpduTxWindow = txWindow.coerceAtLeast(0)
        currentAmpduRxActive = rxActive
        _telemetry.update {
            if (it.ampduTxActive == txActive &&
                it.ampduTxWindow == currentAmpduTxWindow &&
                it.ampduRxActive == rxActive
            ) {
                it
            } else {
                it.copy(
                    ampduTxActive = txActive,
                    ampduTxWindow = currentAmpduTxWindow,
                    ampduRxActive = rxActive,
                )
            }
        }
    }

    fun recordRxPacketInspectionCounters(
        dnsPackets: Long = 0L,
        quicUdp443: Long = 0L,
        mssClamped: Long = 0L,
        ipv4Fragments: Long = 0L,
        checksumErrors: Long = 0L,
        amsduDecoded: Long = 0L,
        amsduSubframes: Long = 0L,
        fragReassembled: Long = 0L,
        fragDrops: Long = 0L,
        dupDrops: Long = 0L,
    ) {
        if (dnsPackets > 0L) rxDnsPacketCount.addAndGet(dnsPackets)
        if (quicUdp443 > 0L) rxQuicUdp443Count.addAndGet(quicUdp443)
        if (mssClamped > 0L) rxMssClampedCount.addAndGet(mssClamped)
        if (ipv4Fragments > 0L) rxIpv4FragmentCount.addAndGet(ipv4Fragments)
        if (checksumErrors > 0L) rxChecksumErrorCount.addAndGet(checksumErrors)
        if (amsduDecoded > 0L) rxAmsduDecodedCount.addAndGet(amsduDecoded)
        if (amsduSubframes > 0L) rxAmsduSubframeCount.addAndGet(amsduSubframes)
        if (fragReassembled > 0L) rxFragReassembledCount.addAndGet(fragReassembled)
        if (fragDrops > 0L) {
            rxFragDropCount.addAndGet(fragDrops)
            dropCount.addAndGet(fragDrops)
        }
        if (dupDrops > 0L) {
            rxDupDropCount.addAndGet(dupDrops)
            dropCount.addAndGet(dupDrops)
        }
    }

    fun recordRxChecksumEvaluation(
        hwFlagged: Long = 0L,
        hwFalsePositives: Long = 0L,
        swCorruptDrops: Long = 0L,
        samples: List<String> = emptyList(),
    ) {
        if (hwFlagged > 0L) rxChecksumHwFlaggedCount.addAndGet(hwFlagged)
        if (hwFalsePositives > 0L) rxChecksumHwFalsePositiveCount.addAndGet(hwFalsePositives)
        if (swCorruptDrops > 0L) {
            rxChecksumSwCorruptDropCount.addAndGet(swCorruptDrops)
            rxChecksumErrorCount.addAndGet(swCorruptDrops)
            dropCount.addAndGet(swCorruptDrops)
        }
        if (samples.isNotEmpty()) {
            synchronized(rxChecksumSampleList) {
                for (sample in samples) {
                    if (rxChecksumSampleList.size < MAX_RX_CSUM_SAMPLES) {
                        rxChecksumSampleList.addLast(sample)
                    } else if (sample.startsWith("[SW_CORRUPT]") && rxChecksumSampleList.none { it.startsWith("[SW_CORRUPT]") }) {
                        rxChecksumSampleList.removeFirst()
                        rxChecksumSampleList.addLast(sample)
                    }
                }
            }
        }
    }

    fun recordQueueDepth(depth: Int) {
        queueDepthStats.record(depth)
    }

    fun recordUsbReadLatencyNs(durationNs: Long) {
        usbReadLatency.recordNs(durationNs)
    }

    fun recordUsbReadIdleWaitNs(durationNs: Long) {
        usbReadIdleWaitLatency.recordNs(durationNs)
    }

    fun recordUsbWriteLatencyNs(durationNs: Long) {
        recordTxTransferMetrics(durationNs, packetCount = 1)
    }

    fun recordTxTransferMetrics(durationNs: Long, packetCount: Int) {
        val pkts = packetCount.coerceAtLeast(1).toLong()
        cumulativeTxPackets.addAndGet(pkts)
        windowTxPacketCount.addAndGet(pkts)
        windowTxTransferCount.incrementAndGet()
        usbWriteLatency.recordNs(durationNs)
        txTransferStats.record(durationNs, packetCount)
    }

    fun recordPacketProcessingLatencyNs(durationNs: Long) {
        packetProcLatency.recordNs(durationNs)
    }

    fun recordVpnTunLatencyNs(durationNs: Long) {
        vpnTunLatency.recordNs(durationNs)
    }

    fun reportDeauthOrHandshakeFailure(detail: String?) {
        deauthOrHandshakeFailedFlag = true
        lastAuthFailureDetailText = detail
        _telemetry.update {
            it.copy(
                deauthOrHandshakeFailed = true,
                lastAuthFailureDetail = detail,
            )
        }
    }

    fun clearDeauthOrHandshakeFailure() {
        deauthOrHandshakeFailedFlag = false
        lastAuthFailureDetailText = null
        _telemetry.update {
            it.copy(
                deauthOrHandshakeFailed = false,
                lastAuthFailureDetail = null,
            )
        }
    }

    fun updatePhyAndRate(
        phyLabel: String,
        rateMbps: Int,
        rateCtlHex: String? = null,
        fallbackReason: String? = null,
        perRateTxStats: String? = null,
    ) {
        currentPhyLabel = phyLabel
        currentRateMbps = rateMbps
        if (rateCtlHex != null) currentRateCtlHex = rateCtlHex
        if (fallbackReason != null) currentFallbackReason = fallbackReason
        if (perRateTxStats != null) currentPerRateTxStats = perRateTxStats
        _telemetry.update {
            if (it.activePhyLabel == phyLabel &&
                it.activeRateMbps == rateMbps &&
                it.activeRateCtlHex == currentRateCtlHex &&
                it.rateFallbackReason == currentFallbackReason &&
                it.perRateTxStats == currentPerRateTxStats
            ) {
                it
            } else {
                it.copy(
                    activePhyLabel = phyLabel,
                    activeRateMbps = rateMbps,
                    activeRateCtlHex = currentRateCtlHex,
                    rateFallbackReason = currentFallbackReason,
                    perRateTxStats = currentPerRateTxStats,
                )
            }
        }
    }

    fun updateHtNegotiationInfo(
        tag45Sent: Boolean?,
        apHtSummary: String?,
        assocStatusText: String?,
    ) {
        currentHtTag45Sent = tag45Sent
        currentApHtSummary = apHtSummary
        currentAssocStatusText = assocStatusText
        _telemetry.update {
            it.copy(
                htTag45Sent = tag45Sent,
                apHtSummary = apHtSummary,
                assocStatusText = assocStatusText,
            )
        }
    }

    fun tickMbpsWindow(nowMs: Long = System.currentTimeMillis(), summaryNote: String? = null): SpeedDebugTelemetry {
        val prevMs = lastWindowAtMs.getAndSet(nowMs)
        val deltaMs = if (prevMs <= 0L) 1000L else (nowMs - prevMs).coerceAtLeast(1L)
        val deltaSec = deltaMs / 1000.0
        val txWindow = windowTxBytes.getAndSet(0L)
        val rxWindow = windowRxBytes.getAndSet(0L)
        val txMbps = (txWindow * 8.0) / (deltaMs * 1000.0)
        val rxMbps = (rxWindow * 8.0) / (deltaMs * 1000.0)

        val winUsbRxFail = windowUsbRxFailureCount.getAndSet(0L)
        val winUsbTxFail = windowUsbTxFailureCount.getAndSet(0L)
        val winUsbShort = windowUsbShortReadCount.getAndSet(0L)
        val winTxPkts = windowTxPacketCount.getAndSet(0L)
        val winTxXfers = windowTxTransferCount.getAndSet(0L)
        val winQDrops = windowTxQueueDropCount.getAndSet(0L)
        val winCritDrops = windowTxCriticalDropCount.getAndSet(0L)

        val usbRxFailPerSec = winUsbRxFail / deltaSec
        val usbTxFailPerSec = winUsbTxFail / deltaSec
        val usbShortPerSec = winUsbShort / deltaSec
        val totalFailPerSec = usbRxFailPerSec + usbTxFailPerSec + usbShortPerSec
        if (totalFailPerSec > peakUsbFailPerSec) {
            peakUsbFailPerSec = totalFailPerSec
        }

        val (usbReadAvg, usbReadMax) = usbReadLatency.snapshotAndReset()
        val (usbReadIdleAvg, usbReadIdleMax) = usbReadIdleWaitLatency.snapshotAndReset()
        val (usbWriteAvg, usbWriteMax) = usbWriteLatency.snapshotAndReset()
        val (usbXferAvg, usbXferMax, pktsPerXferAvg) = txTransferStats.snapshotAndReset()
        val (pktProcAvg, pktProcMax) = packetProcLatency.snapshotAndReset()
        val (vpnTunAvg, vpnTunMax) = vpnTunLatency.snapshotAndReset()
        val (qDepthAvg, qDepthMax, curQDepth) = queueDepthStats.snapshotAndResetWindow()

        var sustWindowSec = 0
        var sustQAvg = 0.0
        var sustQMax = 0
        var sustQDrops = 0L
        var sustCritDrops = 0L
        var sustPktsPerXfer = 0.0
        var sustUsbFail = 0L
        synchronized(sustainedBuckets) {
            sustainedBuckets.addLast(
                SustainedSecondBucket(
                    atMs = nowMs,
                    queueDepthAvg = qDepthAvg,
                    queueDepthMax = qDepthMax,
                    txQueueDrops = winQDrops,
                    txCriticalDrops = winCritDrops,
                    txPackets = winTxPkts,
                    txTransfers = winTxXfers,
                    usbFailures = winUsbRxFail + winUsbTxFail + winUsbShort,
                ),
            )
            while (sustainedBuckets.size > SUSTAINED_MAX_BUCKETS) {
                sustainedBuckets.removeFirst()
            }
            while (sustainedBuckets.size > 1 && nowMs - sustainedBuckets.first().atMs > SUSTAINED_WINDOW_MAX_MS) {
                sustainedBuckets.removeFirst()
            }
            sustWindowSec = sustainedBuckets.size
            if (sustWindowSec > 0) {
                var sumQAvg = 0.0
                var sumPkts = 0L
                var sumXfers = 0L
                for (b in sustainedBuckets) {
                    sumQAvg += b.queueDepthAvg
                    if (b.queueDepthMax > sustQMax) sustQMax = b.queueDepthMax
                    sustQDrops += b.txQueueDrops
                    sustCritDrops += b.txCriticalDrops
                    sumPkts += b.txPackets
                    sumXfers += b.txTransfers
                    sustUsbFail += b.usbFailures
                }
                sustQAvg = sumQAvg / sustWindowSec.toDouble()
                sustPktsPerXfer = if (sumXfers > 0L) sumPkts.toDouble() / sumXfers.toDouble() else 0.0
            }
        }

        val csumSamples = synchronized(rxChecksumSampleList) { rxChecksumSampleList.toList() }

        var updatedSnapshot = _telemetry.value
        _telemetry.update { current ->
            val effectivePktsPerXfer = if (pktsPerXferAvg > 0.0) {
                pktsPerXferAvg
            } else if (cumulativeTxPackets.get() > 0L) {
                current.txPacketsPerTransferAvg
            } else {
                0.0
            }
            val next = current.copy(
                txMbps = txMbps,
                rxMbps = rxMbps,
                peakTxMbps = maxOf(current.peakTxMbps, txMbps),
                peakRxMbps = maxOf(current.peakRxMbps, rxMbps),
                totalTxBytes = cumulativeTxBytes.get(),
                totalRxBytes = cumulativeRxBytes.get(),
                totalTxPackets = cumulativeTxPackets.get(),
                txRetries = txRetryCount.get(),
                rxErrors = rxErrorCount.get(),
                drops = dropCount.get(),
                txQueueFullDrops = txQueueFullDropCount.get(),
                rxDropBroadcastOther = rxDropBroadcastOtherCount.get(),
                rxDropIpv6 = rxDropIpv6Count.get(),
                rxDropDecrypt = rxDropDecryptCount.get(),
                rxDropQueue = rxDropQueueCount.get(),
                rxDropMalformed = rxDropMalformedCount.get(),
                queueDepthAvg = qDepthAvg,
                queueDepthMax = qDepthMax,
                currentQueueDepth = curQDepth,
                usbReadAvgMs = usbReadAvg,
                usbReadMaxMs = usbReadMax,
                usbReadIdleWaitAvgMs = usbReadIdleAvg,
                usbReadIdleWaitMaxMs = usbReadIdleMax,
                usbWriteAvgMs = usbWriteAvg,
                usbWriteMaxMs = usbWriteMax,
                usbWritePerTransferAvgMs = usbXferAvg,
                usbWritePerTransferMaxMs = usbXferMax,
                txPacketsPerTransferAvg = effectivePktsPerXfer,
                packetProcAvgMs = pktProcAvg,
                packetProcMaxMs = pktProcMax,
                vpnTunAvgMs = vpnTunAvg,
                vpnTunMaxMs = vpnTunMax,
                deauthOrHandshakeFailed = deauthOrHandshakeFailedFlag,
                lastAuthFailureDetail = lastAuthFailureDetailText,
                activePhyLabel = currentPhyLabel,
                activeRateMbps = currentRateMbps,
                activeRateCtlHex = currentRateCtlHex,
                rateFallbackReason = currentFallbackReason,
                htTag45Sent = currentHtTag45Sent,
                apHtSummary = currentApHtSummary,
                assocStatusText = currentAssocStatusText,
                perRateTxStats = currentPerRateTxStats,
                lastOneSecSummary = summaryNote ?: current.lastOneSecSummary,
                txAckOrDnsDrops = txAckOrDnsDropCount.get(),
                txDnsPackets = txDnsPacketCount.get(),
                rxDnsPackets = rxDnsPacketCount.get(),
                txQuicUdp443 = txQuicUdp443Count.get(),
                rxQuicUdp443 = rxQuicUdp443Count.get(),
                txMssClamped = txMssClampedCount.get(),
                rxMssClamped = rxMssClampedCount.get(),
                txIpv4Fragmented = txIpv4FragmentedCount.get(),
                rxIpv4Fragments = rxIpv4FragmentCount.get(),
                txIcmpFragNeededSent = txIcmpFragNeededCount.get(),
                txDropIpv6 = txDropIpv6Count.get(),
                rxChecksumErrors = rxChecksumErrorCount.get(),
                rxChecksumHwFlagged = rxChecksumHwFlaggedCount.get(),
                rxChecksumHwFalsePositives = rxChecksumHwFalsePositiveCount.get(),
                rxChecksumSwCorruptDrops = rxChecksumSwCorruptDropCount.get(),
                rxChecksumSamples = csumSamples,
                rxAmsduDecoded = rxAmsduDecodedCount.get(),
                rxAmsduSubframes = rxAmsduSubframeCount.get(),
                rxFragReassembled = rxFragReassembledCount.get(),
                rxFragDrops = rxFragDropCount.get(),
                rxDupDrops = rxDupDropCount.get(),
                usbRxMaxPacketSize = currentUsbRxMaxPacketSize,
                usbTxMaxPacketSize = currentUsbTxMaxPacketSize,
                usbSpeedModeLabel = currentUsbSpeedModeLabel,
                usbRxFailuresTotal = usbRxFailureCount.get(),
                usbTxFailuresTotal = usbTxFailureCount.get(),
                usbShortReadsTotal = usbShortReadCount.get(),
                usbUnexpectedResets = usbUnexpectedResetCount.get(),
                usbRxFailuresPerSec = usbRxFailPerSec,
                usbTxFailuresPerSec = usbTxFailPerSec,
                usbShortReadsPerSec = usbShortPerSec,
                usbPeakFailuresPerSec = peakUsbFailPerSec,
                sustainedWindowSec = sustWindowSec,
                sustainedQueueDepthAvg = sustQAvg,
                sustainedQueueDepthMax = sustQMax,
                sustainedTxQueueDrops = sustQDrops,
                sustainedTxCriticalDrops = sustCritDrops,
                sustainedTxPacketsPerTransferAvg = sustPktsPerXfer,
                sustainedUsbFailures = sustUsbFail,
                dnsFailCount = dnsFailTotalCount.get(),
                tcpResetOrTimeoutCount = tcpResetOrTimeoutTotalCount.get(),
                ipv6RejectedCount = ipv6RejectedTotalCount.get(),
                dnsAaaaBlockedCount = dnsAaaaBlockedTotalCount.get(),
                dnsAaaaStrippedCount = dnsAaaaStrippedTotalCount.get(),
                txQuicDropped = txQuicDroppedTotalCount.get(),
                tcpTxRstCount = tcpTxRstTotalCount.get(),
                tcpRxRstCount = tcpRxRstTotalCount.get(),
                tcpSynTimeoutCount = tcpSynTimeoutTotalCount.get(),
                tcpDataTimeoutCount = tcpDataTimeoutTotalCount.get(),
                tcpFinTimeoutCount = tcpFinTimeoutTotalCount.get(),
                tcpFailPortsSummary = currentTcpFailPortsSummary,
                tcpFailSizesSummary = currentTcpFailSizesSummary,
                ampduTxActive = currentAmpduTxActive,
                ampduTxWindow = currentAmpduTxWindow,
                ampduRxActive = currentAmpduRxActive,
                speedTestHistory = synchronized(speedTestHistoryList) { speedTestHistoryList.toList() },
            )
            updatedSnapshot = next
            next
        }
        return updatedSnapshot
    }

    fun updateSpeedTestState(
        running: Boolean,
        phase: String,
        downloadMbps: Double? = null,
        uploadMbps: Double? = null,
        summary: String? = null,
    ) {
        _telemetry.update { current ->
            current.copy(
                speedTestRunning = running,
                speedTestPhase = phase,
                speedTestDownloadMbps = downloadMbps ?: current.speedTestDownloadMbps,
                speedTestUploadMbps = uploadMbps ?: current.speedTestUploadMbps,
                speedTestSummary = summary ?: current.speedTestSummary,
                speedTestHistory = synchronized(speedTestHistoryList) { speedTestHistoryList.toList() },
                peakTxMbps = maxOf(current.peakTxMbps, uploadMbps ?: 0.0),
                peakRxMbps = maxOf(current.peakRxMbps, downloadMbps ?: 0.0),
            )
        }
    }

    fun recordSpeedTestResult(entry: SpeedTestHistoryEntry) {
        val snapshot = synchronized(speedTestHistoryList) {
            speedTestHistoryList.addFirst(entry)
            while (speedTestHistoryList.size > MAX_SPEED_TEST_HISTORY) {
                speedTestHistoryList.removeLast()
            }
            speedTestHistoryList.toList()
        }
        _telemetry.update { current ->
            current.copy(speedTestHistory = snapshot)
        }
    }

    fun clearSpeedTestHistory() {
        synchronized(speedTestHistoryList) {
            speedTestHistoryList.clear()
        }
        _telemetry.update { current ->
            current.copy(speedTestHistory = emptyList())
        }
    }

    fun resetCounters() {
        windowTxBytes.set(0L)
        windowRxBytes.set(0L)
        cumulativeTxBytes.set(0L)
        cumulativeRxBytes.set(0L)
        cumulativeTxPackets.set(0L)
        txRetryCount.set(0L)
        rxErrorCount.set(0L)
        dropCount.set(0L)
        txQueueFullDropCount.set(0L)
        rxDropBroadcastOtherCount.set(0L)
        rxDropIpv6Count.set(0L)
        rxDropDecryptCount.set(0L)
        rxDropQueueCount.set(0L)
        rxDropMalformedCount.set(0L)
        lastWindowAtMs.set(0L)
        txAckOrDnsDropCount.set(0L)
        txDnsPacketCount.set(0L)
        rxDnsPacketCount.set(0L)
        txQuicUdp443Count.set(0L)
        rxQuicUdp443Count.set(0L)
        txMssClampedCount.set(0L)
        rxMssClampedCount.set(0L)
        txIpv4FragmentedCount.set(0L)
        rxIpv4FragmentCount.set(0L)
        txIcmpFragNeededCount.set(0L)
        txDropIpv6Count.set(0L)
        rxChecksumErrorCount.set(0L)
        rxChecksumHwFlaggedCount.set(0L)
        rxChecksumHwFalsePositiveCount.set(0L)
        rxChecksumSwCorruptDropCount.set(0L)
        synchronized(rxChecksumSampleList) { rxChecksumSampleList.clear() }
        rxAmsduDecodedCount.set(0L)
        rxAmsduSubframeCount.set(0L)
        rxFragReassembledCount.set(0L)
        rxFragDropCount.set(0L)
        rxDupDropCount.set(0L)
        usbRxFailureCount.set(0L)
        usbTxFailureCount.set(0L)
        usbShortReadCount.set(0L)
        usbUnexpectedResetCount.set(0L)
        windowUsbRxFailureCount.set(0L)
        windowUsbTxFailureCount.set(0L)
        windowUsbShortReadCount.set(0L)
        windowTxPacketCount.set(0L)
        windowTxTransferCount.set(0L)
        windowTxQueueDropCount.set(0L)
        windowTxCriticalDropCount.set(0L)
        currentUsbRxMaxPacketSize = 0
        currentUsbTxMaxPacketSize = 0
        currentUsbSpeedModeLabel = "Unknown"
        peakUsbFailPerSec = 0.0
        synchronized(sustainedBuckets) { sustainedBuckets.clear() }
        usbReadLatency.reset()
        usbReadIdleWaitLatency.reset()
        usbWriteLatency.reset()
        txTransferStats.reset()
        packetProcLatency.reset()
        vpnTunLatency.reset()
        queueDepthStats.reset()
        deauthOrHandshakeFailedFlag = false
        lastAuthFailureDetailText = null
        currentPerRateTxStats = "none"
        dnsFailTotalCount.set(0L)
        tcpResetOrTimeoutTotalCount.set(0L)
        ipv6RejectedTotalCount.set(0L)
        dnsAaaaBlockedTotalCount.set(0L)
        dnsAaaaStrippedTotalCount.set(0L)
        txQuicDroppedTotalCount.set(0L)
        tcpTxRstTotalCount.set(0L)
        tcpRxRstTotalCount.set(0L)
        tcpSynTimeoutTotalCount.set(0L)
        tcpDataTimeoutTotalCount.set(0L)
        tcpFinTimeoutTotalCount.set(0L)
        currentTcpFailPortsSummary = "none"
        currentTcpFailSizesSummary = "none"
        _telemetry.update {
            SpeedDebugTelemetry(
                activePhyLabel = currentPhyLabel,
                activeRateMbps = currentRateMbps,
                activeRateCtlHex = currentRateCtlHex,
                rateFallbackReason = currentFallbackReason,
                htTag45Sent = currentHtTag45Sent,
                apHtSummary = currentApHtSummary,
                assocStatusText = currentAssocStatusText,
                perRateTxStats = currentPerRateTxStats,
                speedTestRunning = it.speedTestRunning,
                speedTestPhase = it.speedTestPhase,
                speedTestDownloadMbps = it.speedTestDownloadMbps,
                speedTestUploadMbps = it.speedTestUploadMbps,
                speedTestSummary = it.speedTestSummary,
                speedTestHistory = it.speedTestHistory,
            )
        }
    }
}
