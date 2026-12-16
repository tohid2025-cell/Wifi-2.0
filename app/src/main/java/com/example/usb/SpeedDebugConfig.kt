package com.example.usb

import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class SpeedDebugSettings(
    val parallelRxUrbs: Boolean = false,
    val txBatchQueue: Boolean = false,
    val vpnFastLoop: Boolean = false,
    val mtu1500: Boolean = false,
    val htRatesEnabled: Boolean = true,
    val txAggregationEnabled: Boolean = true,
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
    val speedTestSummary: String = "Tap Start Speed Test to measure throughput.",
    val lastOneSecSummary: String = "",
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
        dropCount.addAndGet(count)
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
        cumulativeTxPackets.addAndGet(packetCount.coerceAtLeast(1).toLong())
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
        val txWindow = windowTxBytes.getAndSet(0L)
        val rxWindow = windowRxBytes.getAndSet(0L)
        val txMbps = (txWindow * 8.0) / (deltaMs * 1000.0)
        val rxMbps = (rxWindow * 8.0) / (deltaMs * 1000.0)

        val (usbReadAvg, usbReadMax) = usbReadLatency.snapshotAndReset()
        val (usbReadIdleAvg, usbReadIdleMax) = usbReadIdleWaitLatency.snapshotAndReset()
        val (usbWriteAvg, usbWriteMax) = usbWriteLatency.snapshotAndReset()
        val (usbXferAvg, usbXferMax, pktsPerXferAvg) = txTransferStats.snapshotAndReset()
        val (pktProcAvg, pktProcMax) = packetProcLatency.snapshotAndReset()
        val (vpnTunAvg, vpnTunMax) = vpnTunLatency.snapshotAndReset()
        val (qDepthAvg, qDepthMax, curQDepth) = queueDepthStats.snapshotAndResetWindow()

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
                peakTxMbps = maxOf(current.peakTxMbps, uploadMbps ?: 0.0),
                peakRxMbps = maxOf(current.peakRxMbps, downloadMbps ?: 0.0),
            )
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
            )
        }
    }
}
