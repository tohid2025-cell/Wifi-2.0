package com.example.usb

import com.example.usb.SpeedTestRunner.measureHttpDownload
import com.example.usb.SpeedTestRunner.measureHttpUpload
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

enum class PingTargetStatus {
    PENDING,
    RUNNING,
    PASS,
    FAIL,
}

data class DiagnosticsPingLine(
    val label: String,
    val host: String,
    val sent: Int = 0,
    val received: Int = 0,
    val lossPercent: Double = 0.0,
    val minMs: Double? = null,
    val avgMs: Double? = null,
    val maxMs: Double? = null,
    val status: PingTargetStatus = PingTargetStatus.PENDING,
    val detail: String = "Waiting...",
) {
    val ran: Boolean
        get() = status == PingTargetStatus.PASS || status == PingTargetStatus.FAIL

    val passed: Boolean
        get() = status == PingTargetStatus.PASS
}

data class DiagnosticsDnsResult(
    val status: PingTargetStatus = PingTargetStatus.PENDING,
    val detail: String = "Waiting...",
) {
    val ran: Boolean
        get() = status == PingTargetStatus.PASS || status == PingTargetStatus.FAIL

    val passed: Boolean
        get() = status == PingTargetStatus.PASS
}

enum class DiagnosisSeverity {
    CRITICAL,
    WARNING,
    OK,
}

data class DiagnosisItem(
    val id: String,
    val headline: String,
    val explanation: String,
    val severity: DiagnosisSeverity,
    val isBiggestBottleneck: Boolean = false,
)

data class WebHealthSiteResult(
    val label: String,
    val url: String,
    val status: PingTargetStatus = PingTargetStatus.PENDING,
    val httpCode: Int? = null,
    val latencyMs: Double? = null,
    val detail: String = "Waiting...",
)

data class DiagnosticsUiState(
    val running: Boolean = false,
    val phase: String = "Ready",
    val routerHost: String = "192.168.1.1",
    val downloadMbps: Double = 0.0,
    val uploadMbps: Double = 0.0,
    val downloadNote: String = "Not tested yet",
    val uploadNote: String = "Not tested yet",
    val routerPing: DiagnosticsPingLine = DiagnosticsPingLine("Router", "192.168.1.1"),
    val cloudflarePing: DiagnosticsPingLine = DiagnosticsPingLine("Cloudflare DNS", "1.1.1.1"),
    val googlePing: DiagnosticsPingLine = DiagnosticsPingLine("Google DNS", "8.8.8.8"),
    val dnsResult: DiagnosticsDnsResult = DiagnosticsDnsResult(),
    val webHealthResults: List<WebHealthSiteResult> = emptyList(),
    val issues: List<DiagnosisItem> = emptyList(),
    val reportUpdatedAtMs: Long = 0L,
)

/**
 * Pure rule evaluator + plain-text report formatter for the Speed & Diagnosis screen.
 */
object DiagnosticsAnalyzer {

    private data class CandidateIssue(
        val priority: Int,
        val id: String,
        val headline: String,
        val explanation: String,
        val severity: DiagnosisSeverity,
    )

    fun analyze(
        diag: DiagnosticsUiState,
        session: Mt7601uSessionSnapshot,
        vpn: Mt7601uVpnSnapshot,
        telemetry: SpeedDebugTelemetry,
    ): List<DiagnosisItem> {
        val detected = mutableListOf<CandidateIssue>()

        if (telemetry.deauthOrHandshakeFailed) {
            val extra = telemetry.lastAuthFailureDetail?.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
            detected += CandidateIssue(
                priority = 1,
                id = "auth_or_deauth",
                headline = "Wrong password or router rejected the connection.",
                explanation = "Authentication or the Wi-Fi handshake failed$extra. Double-check the network password and try again.",
                severity = DiagnosisSeverity.CRITICAL,
            )
        }

        val totalRxErrors = maxOf(telemetry.rxErrors, vpn.rxErrors, session.rxErrorCount.toLong())
        val usbFailTotal = telemetry.usbRxFailuresTotal +
            telemetry.usbTxFailuresTotal +
            telemetry.usbShortReadsTotal +
            telemetry.usbUnexpectedResets
        val usbFailPerSec = telemetry.usbRxFailuresPerSec +
            telemetry.usbTxFailuresPerSec +
            telemetry.usbShortReadsPerSec
        val usbFailSpike = usbFailPerSec >= 2.0
        val usbDowngradedFs = (telemetry.usbRxMaxPacketSize in 1 until 512) ||
            (telemetry.usbTxMaxPacketSize in 1 until 512)
        if (usbFailTotal > 0L || usbFailSpike || usbDowngradedFs || vpn.txErrors > 0L || totalRxErrors > 0L) {
            val detail = if (usbFailTotal > 0L || usbFailSpike || usbDowngradedFs || vpn.txErrors > 0L) {
                "USB failures RX=${telemetry.usbRxFailuresTotal} (${"%.1f".format(Locale.US, telemetry.usbRxFailuresPerSec)}/s), TX=${telemetry.usbTxFailuresTotal} (${"%.1f".format(Locale.US, telemetry.usbTxFailuresPerSec)}/s), short=${telemetry.usbShortReadsTotal}, resets=${telemetry.usbUnexpectedResets}, mode=${telemetry.usbSpeedModeLabel}, vpnTxErr=${vpn.txErrors}. Try another OTG adapter, shorter cable, or better power."
            } else {
                "USB failures=0 (${telemetry.usbSpeedModeLabel}); dongle reported RF frame errors (CRC/ICV/MIC)=$totalRxErrors. Check signal noise or USB power."
            }
            detected += CandidateIssue(
                priority = 2,
                id = "usb_errors",
                headline = "Possible USB cable or power issue.",
                explanation = detail,
                severity = DiagnosisSeverity.CRITICAL,
            )
        }

        if (diag.routerPing.status == PingTargetStatus.PASS &&
            diag.googlePing.status == PingTargetStatus.FAIL
        ) {
            detected += CandidateIssue(
                priority = 3,
                id = "router_no_internet",
                headline = "Router has no internet.",
                explanation = "Your router answered pings, but 8.8.8.8 failed. Check the router's internet cable or ISP connection.",
                severity = DiagnosisSeverity.CRITICAL,
            )
        }

        val queueDrops = maxOf(telemetry.txQueueFullDrops, vpn.txDropQueueFull)
        if (queueDrops > 0L) {
            val sentPackets = maxOf(vpn.txPackets, telemetry.totalTxPackets)
            val dropRatioPct = if (sentPackets > 0L) {
                (queueDrops * 100.0) / sentPackets.toDouble()
            } else {
                100.0
            }
            if (telemetry.usbWritePerTransferAvgMs > 2.0 || dropRatioPct > 1.0) {
                detected += CandidateIssue(
                    priority = 4,
                    id = "tx_queue_full",
                    headline = "Sending to the dongle is too slow, packets are being dropped.",
                    explanation = "The send queue filled up and dropped $queueDrops older packets (${"%.1f".format(Locale.US, dropRatioPct)}% of sent packets; USB write/transfer=${"%.2f".format(Locale.US, telemetry.usbWritePerTransferAvgMs)} ms avg).",
                    severity = DiagnosisSeverity.CRITICAL,
                )
            } else {
                detected += CandidateIssue(
                    priority = 9,
                    id = "tx_queue_burst_start",
                    headline = "Short burst overflow at test start.",
                    explanation = "The send queue dropped $queueDrops packets (${"%.2f".format(Locale.US, dropRatioPct)}% of $sentPackets sent), while USB writes remain fast (${"%.2f".format(Locale.US, telemetry.usbWritePerTransferAvgMs)} ms avg per transfer).",
                    severity = DiagnosisSeverity.WARNING,
                )
            }
        }

        val anyInternetPingOk = diag.googlePing.status == PingTargetStatus.PASS ||
            diag.cloudflarePing.status == PingTargetStatus.PASS
        if (diag.dnsResult.status == PingTargetStatus.FAIL && anyInternetPingOk) {
            detected += CandidateIssue(
                priority = 5,
                id = "dns_problem",
                headline = "DNS problem.",
                explanation = "Direct internet pings work, but website name lookup failed (${diag.dnsResult.detail}).",
                severity = DiagnosisSeverity.WARNING,
            )
        }

        val routerAvg = diag.routerPing.avgMs ?: 0.0
        val queueDepthHigh = telemetry.queueDepthAvg >= 4.0
        val rssiWeak = session.apRssiDbm != null && session.apRssiDbm < -75

        if (diag.routerPing.ran && routerAvg > 10.0 && queueDepthHigh && !rssiWeak) {
            val rttText = "${"%.1f".format(Locale.US, routerAvg)} ms avg"
            val qText = "queue avg=${"%.1f".format(Locale.US, telemetry.queueDepthAvg)}, max=${telemetry.queueDepthMax}"
            detected += CandidateIssue(
                priority = 6,
                id = "bufferbloat",
                headline = "Router ping is high because the send queue is full (bufferbloat), not weak signal.",
                explanation = "Router ping averaged $rttText while the send queue was backed up ($qText).",
                severity = DiagnosisSeverity.WARNING,
            )
        }

        if (rssiWeak) {
            val sigText = "${session.apRssiDbm} dBm"
            val rttNote = if (diag.routerPing.ran && (routerAvg > 10.0 || diag.routerPing.lossPercent > 0.0)) {
                val rttText = diag.routerPing.avgMs?.let { "${"%.1f".format(Locale.US, it)} ms avg" } ?: "no reply"
                val lossText = "${"%.0f".format(Locale.US, diag.routerPing.lossPercent)}% loss"
                " Router ping showed $lossText ($rttText)."
            } else {
                ""
            }
            detected += CandidateIssue(
                priority = 6,
                id = "weak_wifi",
                headline = "Weak or noisy Wi-Fi link.",
                explanation = "Signal strength is weak ($sigText, below -75 dBm).$rttNote Move closer to the router or reduce 2.4 GHz interference.",
                severity = if (!diag.routerPing.passed || diag.routerPing.lossPercent >= 40.0 || (session.apRssiDbm ?: 0) < -82) {
                    DiagnosisSeverity.CRITICAL
                } else {
                    DiagnosisSeverity.WARNING
                },
            )
        }

        if (telemetry.packetProcAvgMs > 5.0 ||
            telemetry.packetProcMaxMs > 20.0 ||
            telemetry.vpnTunAvgMs > 5.0 ||
            telemetry.vpnTunMaxMs > 20.0
        ) {
            detected += CandidateIssue(
                priority = 7,
                id = "phone_processing_slow",
                headline = "Phone-side processing is slow.",
                explanation = "Packet processing (${"%.2f".format(Locale.US, telemetry.packetProcAvgMs)} ms avg) or VPN TUN (${"%.2f".format(Locale.US, telemetry.vpnTunAvgMs)} ms avg) is taking high CPU time.",
                severity = DiagnosisSeverity.WARNING,
            )
        }

        val effectiveRate = session.currentTxRateMbps ?: telemetry.activeRateMbps
        val effectiveMode = session.currentPhyMode ?: telemetry.activePhyLabel
        val linkActive = session.state == SessionConnectionState.CONNECTED || vpn.state == VpnBridgeState.ACTIVE
        if (linkActive && effectiveRate == 54 && !effectiveMode.startsWith("HT", ignoreCase = true)) {
            detected += CandidateIssue(
                priority = 8,
                id = "legacy_54m",
                headline = "Link runs at old 54 Mbps speed, HT rates not active.",
                explanation = "The Wi-Fi link is using legacy 802.11g (54 Mbps OFDM) rather than faster 802.11n HT rates.",
                severity = DiagnosisSeverity.WARNING,
            )
        }

        val failedWebSites = diag.webHealthResults.filter { it.status == PingTargetStatus.FAIL && it.detail != "VPN inactive" }
        if (failedWebSites.isNotEmpty() && anyInternetPingOk && diag.dnsResult.status == PingTargetStatus.PASS) {
            val failedNames = failedWebSites.joinToString(", ") { "${it.label} (${it.detail})" }
            detected += CandidateIssue(
                priority = 8,
                id = "web_health_partial",
                headline = "Some HTTPS websites failed over the dongle VPN.",
                explanation = "Ping and DNS succeeded, but HTTPS probes failed on: $failedNames.",
                severity = DiagnosisSeverity.WARNING,
            )
        }

        if (detected.isEmpty()) {
            return listOf(
                DiagnosisItem(
                    id = "healthy",
                    headline = "No major bottlenecks found.",
                    explanation = "Ping checks, DNS lookup, queue counters, and USB timings look healthy.",
                    severity = DiagnosisSeverity.OK,
                    isBiggestBottleneck = false,
                ),
            )
        }

        val sorted = detected.sortedBy { it.priority }
        return sorted.mapIndexed { idx, item ->
            DiagnosisItem(
                id = item.id,
                headline = item.headline,
                explanation = item.explanation,
                severity = item.severity,
                isBiggestBottleneck = idx == 0,
            )
        }
    }

    fun formatCopyReport(
        diag: DiagnosticsUiState,
        session: Mt7601uSessionSnapshot,
        vpn: Mt7601uVpnSnapshot,
        telemetry: SpeedDebugTelemetry,
        issues: List<DiagnosisItem>,
        settings: SpeedDebugSettings = SpeedDebugController.currentSettings(),
    ): String {
        val sb = StringBuilder()
        sb.appendLine("=== Speed & Diagnosis Report ===")
        sb.appendLine("Status: ${diag.phase}")
        sb.appendLine()
        sb.appendLine("1. Speed Test")
        sb.appendLine("Download: ${formatMbps(diag.downloadMbps)} Mbps (${diag.downloadNote})")
        sb.appendLine("Upload: ${formatMbps(diag.uploadMbps)} Mbps (${diag.uploadNote})")
        sb.appendLine()
        sb.appendLine("2. Ping Tests")
        sb.appendLine(formatPingReportLine(diag.routerPing))
        sb.appendLine(formatPingReportLine(diag.cloudflarePing))
        sb.appendLine(formatPingReportLine(diag.googlePing))
        sb.appendLine()
        sb.appendLine("3. DNS Lookup")
        sb.appendLine("${statusWord(diag.dnsResult.status)}: ${diag.dnsResult.detail}")
        if (diag.webHealthResults.isNotEmpty()) {
            sb.appendLine()
            sb.appendLine("3b. Web Health (VPN HTTPS)")
            diag.webHealthResults.forEach { site ->
                sb.appendLine("${site.label}: ${statusWord(site.status)} | ${site.detail}")
            }
        }
        sb.appendLine()
        sb.appendLine("4. Link Info")
        val ssid = session.ssid?.takeIf { it.isNotBlank() } ?: "Not connected"
        val rssi = session.apRssiDbm?.let { "$it dBm" } ?: "N/A"
        val effectiveMode = session.currentPhyMode ?: telemetry.activePhyLabel
        val txRate = "${session.currentTxRateMbps ?: telemetry.activeRateMbps} Mbps ($effectiveMode)"
        val uptimeSec = maxOf(session.uptimeSec, vpn.uptimeSec)
        val tag45Text = when (session.htTag45Sent ?: telemetry.htTag45Sent) {
            true -> "yes"
            false -> "no"
            null -> "N/A"
        }
        val apHtText = session.apHtSummary ?: telemetry.apHtSummary ?: "N/A"
        val assocText = session.assocStatusText ?: telemetry.assocStatusText ?: "N/A"
        val rateCtlText = session.activeRateCtlHex ?: telemetry.activeRateCtlHex
        val fallbackText = session.rateFallbackReason ?: telemetry.rateFallbackReason
        val htEnabledText = (session.htRatesEnabledRuntime ?: settings.htRatesEnabled).toString()
        val perRateText = session.perRateTxStats?.takeIf { it.isNotBlank() && it != "none" } ?: telemetry.perRateTxStats
        val ampduText = "tx=${if (telemetry.ampduTxActive) "active(win=${telemetry.ampduTxWindow})" else "off"} | rx=${if (telemetry.ampduRxActive) "active" else "off"} | enabled=${settings.ampduAggregationEnabled}"
        sb.appendLine("Network: $ssid | Signal: $rssi | TX Rate: $txRate | Uptime: ${uptimeSec}s")
        sb.appendLine(
            "Tag 45 sent: $tag45Text | apHtSummary: $apHtText | assoc status: $assocText | rate_ctl: $rateCtlText | fallback reason: $fallbackText | htRatesEnabled: $htEnabledText",
        )
        sb.appendLine("A-MPDU / Block Ack: $ampduText")
        sb.appendLine("Per-rate TX stats: $perRateText")
        sb.appendLine()
        sb.appendLine("5. Counters")
        val queueDrops = maxOf(telemetry.txQueueFullDrops, vpn.txDropQueueFull)
        val rxBcastOther = maxOf(telemetry.rxDropBroadcastOther, vpn.rxDropOther + vpn.rxDropAmsdu)
        val rxIpv6 = maxOf(telemetry.rxDropIpv6, vpn.rxDropIpv6)
        val rxDecrypt = telemetry.rxDropDecrypt
        val rxQueue = telemetry.rxDropQueue
        val rxMalformed = telemetry.rxDropMalformed
        val totalDrops = maxOf(
            telemetry.drops,
            vpn.txDropQueueFull + vpn.txDropOther + vpn.txDropArpTimeout + vpn.rxDropOther + vpn.rxDropIpv6 + vpn.rxDropAmsdu,
        )
        val rxErr = maxOf(telemetry.rxErrors, vpn.rxErrors, session.rxErrorCount.toLong())
        sb.appendLine(
            "TX queueFull drops=$queueDrops | TX retries=${telemetry.txRetries} | RX errors=$rxErr | Drops=$totalDrops | Queue depth avg=${formatDecimal(telemetry.queueDepthAvg)} / max=${telemetry.queueDepthMax} | Packets per transfer (avg)=${formatDecimal(telemetry.txPacketsPerTransferAvg)} (1.0 means aggregation is off)",
        )
        sb.appendLine(
            "RX drops breakdown: broadcast/other-network=$rxBcastOther | IPv6=$rxIpv6 | decrypt=$rxDecrypt | queue=$rxQueue (TX queue=$queueDrops) | malformed=$rxMalformed",
        )
        sb.appendLine(
            "USB Health: mode=${telemetry.usbSpeedModeLabel} | RX fail=${telemetry.usbRxFailuresTotal} (${formatDecimal(telemetry.usbRxFailuresPerSec)}/s) | TX fail=${telemetry.usbTxFailuresTotal} (${formatDecimal(telemetry.usbTxFailuresPerSec)}/s) | short=${telemetry.usbShortReadsTotal} | resets=${telemetry.usbUnexpectedResets} | peakFail/s=${formatDecimal(telemetry.usbPeakFailuresPerSec)}",
        )
        sb.appendLine(
            "Sustained ${telemetry.sustainedWindowSec}s window: qDepthAvg=${formatDecimal(telemetry.sustainedQueueDepthAvg)} max=${telemetry.sustainedQueueDepthMax} | qDrops=${telemetry.sustainedTxQueueDrops} | ack/dnsDrops=${telemetry.sustainedTxCriticalDrops} | pkts/xfer=${formatDecimal(telemetry.sustainedTxPacketsPerTransferAvg)} | usbFail=${telemetry.sustainedUsbFailures}",
        )
        val txIpv6Drop = maxOf(telemetry.txDropIpv6, vpn.txDropIpv6)
        sb.appendLine(
            "Connection failures: DNS fail=${telemetry.dnsFailCount} | TCP reset/timeout=${telemetry.tcpResetOrTimeoutCount} | IPv6 rejected=${telemetry.ipv6RejectedCount}",
        )
        sb.appendLine(
            "TCP breakdown: txRst=${telemetry.tcpTxRstCount} | rxRst=${telemetry.tcpRxRstCount} | synTO=${telemetry.tcpSynTimeoutCount} | dataTO=${telemetry.tcpDataTimeoutCount} | finTO=${telemetry.tcpFinTimeoutCount} | ports=${telemetry.tcpFailPortsSummary} | sizes=${telemetry.tcpFailSizesSummary}",
        )
        sb.appendLine(
            "Web/MTU & RX details: txAckOrDnsDrops=${telemetry.txAckOrDnsDrops} | DNS tx/rx=${telemetry.txDnsPackets}/${telemetry.rxDnsPackets} | DNS AAAA blk/strip=${telemetry.dnsAaaaBlockedCount}/${telemetry.dnsAaaaStrippedCount} | QUIC(443) tx/rx=${telemetry.txQuicUdp443}/${telemetry.rxQuicUdp443} drop=${telemetry.txQuicDropped} (blkAAAA=${settings.blockDnsAaaaEnabled}, drop443=${settings.dropQuicUdp443}) | MSS clamped tx/rx=${telemetry.txMssClamped}/${telemetry.rxMssClamped} (mss=${Mt7601uVpnPackets.effectiveTcpMssForMtu(settings.activeMtu)}) | IPv4 frags tx/rx=${telemetry.txIpv4Fragmented}/${telemetry.rxIpv4Fragments} | ICMP FragNeeded=${telemetry.txIcmpFragNeededSent} | TX IPv6 drops=$txIpv6Drop | RX csumErr=${telemetry.rxChecksumErrors} | RX csum (hwFlag/falsePos/swDrop)=${telemetry.rxChecksumHwFlagged}/${telemetry.rxChecksumHwFalsePositives}/${telemetry.rxChecksumSwCorruptDrops} | RX A-MSDU=${telemetry.rxAmsduDecoded}(${telemetry.rxAmsduSubframes} sub) | RX fragReasm=${telemetry.rxFragReassembled} fragDrops=${telemetry.rxFragDrops} dupDrops=${telemetry.rxDupDrops}",
        )
        if (telemetry.rxChecksumSamples.isNotEmpty()) {
            sb.appendLine("RX checksum samples:")
            telemetry.rxChecksumSamples.forEach { sample ->
                sb.appendLine("  $sample")
            }
        }
        sb.appendLine()
        sb.appendLine("6. Latency Breakdown (avg / max ms per sec)")
        sb.appendLine("USB read (data processing): ${formatMsPair(telemetry.usbReadAvgMs, telemetry.usbReadMaxMs)}")
        sb.appendLine("USB read idle wait: ${formatMsPair(telemetry.usbReadIdleWaitAvgMs, telemetry.usbReadIdleWaitMaxMs)}")
        sb.appendLine("USB write: ${formatMsPair(telemetry.usbWriteAvgMs, telemetry.usbWriteMaxMs)}")
        sb.appendLine("USB write time per transfer: ${formatMsPair(telemetry.usbWritePerTransferAvgMs, telemetry.usbWritePerTransferMaxMs)}")
        sb.appendLine("Packet processing: ${formatMsPair(telemetry.packetProcAvgMs, telemetry.packetProcMaxMs)}")
        sb.appendLine("VPN TUN read/write: ${formatMsPair(telemetry.vpnTunAvgMs, telemetry.vpnTunMaxMs)}")
        sb.appendLine()
        sb.appendLine("Diagnosis:")
        for (item in issues) {
            val tag = when {
                item.isBiggestBottleneck -> "[BIGGEST BOTTLENECK]"
                item.severity == DiagnosisSeverity.OK -> "[OK]"
                else -> "[NOTE]"
            }
            sb.appendLine("$tag ${item.headline} ${item.explanation}")
        }
        return sb.toString().trim()
    }

    private fun formatPingReportLine(line: DiagnosticsPingLine): String {
        val status = statusWord(line.status)
        val loss = "%.0f%%".format(Locale.US, line.lossPercent)
        val rtt = if (line.minMs != null && line.avgMs != null && line.maxMs != null) {
            "min=${formatMs(line.minMs)} avg=${formatMs(line.avgMs)} max=${formatMs(line.maxMs)} ms"
        } else {
            "no reply"
        }
        return "${line.label} (${line.host}): $status | ${line.received}/${line.sent} ok | loss=$loss | $rtt"
    }

    private fun statusWord(status: PingTargetStatus): String = when (status) {
        PingTargetStatus.PENDING -> "PENDING"
        PingTargetStatus.RUNNING -> "RUNNING"
        PingTargetStatus.PASS -> "PASS"
        PingTargetStatus.FAIL -> "FAIL"
    }

    private fun formatMbps(v: Double): String = "%.2f".format(Locale.US, v)
    private fun formatDecimal(v: Double): String = "%.1f".format(Locale.US, v)
    private fun formatMs(v: Double): String = "%.1f".format(Locale.US, v)
    private fun formatMsPair(avg: Double, max: Double): String =
        "${"%.2f".format(Locale.US, avg)} ms avg / ${"%.2f".format(Locale.US, max)} ms max"
}

/**
 * Runs live Speed & Diagnosis checks automatically on screen open or when the user taps Start Test.
 */
object DiagnosticsRunner {

    private const val PING_COUNT = 5
    private const val DEFAULT_DNS_DOMAIN = "example.com"

    internal val WEB_HEALTH_TARGETS: List<Pair<String, String>> = listOf(
        "Google" to "https://www.google.com/generate_204",
        "YouTube" to "https://www.youtube.com/generate_204",
        "YouTube Search" to "https://www.youtube.com/results?search_query=test",
        "Cloudflare Trace" to "https://1.1.1.1/cdn-cgi/trace",
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(DiagnosticsUiState())
    val state: StateFlow<DiagnosticsUiState> = _state.asStateFlow()

    @Volatile
    private var activeJob: Job? = null

    fun start() {
        stop()
        val routerIp = Mt7601uSessionController.snapshot.value.routerIp
            ?.takeIf { Mt7601uWpa2CompleteFrames.parseIpv4Address(it) != null }
            ?: "192.168.1.1"

        _state.value = DiagnosticsUiState(
            running = true,
            phase = "Starting checks...",
            routerHost = routerIp,
            downloadMbps = 0.0,
            uploadMbps = 0.0,
            downloadNote = "Waiting...",
            uploadNote = "Waiting...",
            routerPing = DiagnosticsPingLine("Router", routerIp, status = PingTargetStatus.RUNNING, detail = "Queued..."),
            cloudflarePing = DiagnosticsPingLine("Cloudflare DNS", "1.1.1.1"),
            googlePing = DiagnosticsPingLine("Google DNS", "8.8.8.8"),
            dnsResult = DiagnosticsDnsResult(),
            webHealthResults = WEB_HEALTH_TARGETS.map { (label, url) ->
                WebHealthSiteResult(label = label, url = url)
            },
            reportUpdatedAtMs = System.currentTimeMillis(),
        )
        recomputeIssues()

        val job = scope.launch {
            try {
                // 1. Ping router, 1.1.1.1, and 8.8.8.8
                _state.update { it.copy(phase = "Pinging router ($routerIp)...") }
                val routerRes = runPingCheck("Router", routerIp) { partial ->
                    _state.update { it.copy(routerPing = partial) }
                    recomputeIssues()
                }
                _state.update { it.copy(routerPing = routerRes) }
                recomputeIssues()
                if (!isActive) return@launch

                _state.update { it.copy(phase = "Pinging 1.1.1.1...") }
                val cfRes = runPingCheck("Cloudflare DNS", "1.1.1.1") { partial ->
                    _state.update { it.copy(cloudflarePing = partial) }
                    recomputeIssues()
                }
                _state.update { it.copy(cloudflarePing = cfRes) }
                recomputeIssues()
                if (!isActive) return@launch

                _state.update { it.copy(phase = "Pinging 8.8.8.8...") }
                val googleRes = runPingCheck("Google DNS", "8.8.8.8") { partial ->
                    _state.update { it.copy(googlePing = partial) }
                    recomputeIssues()
                }
                _state.update { it.copy(googlePing = googleRes) }
                recomputeIssues()
                if (!isActive) return@launch

                // 2. DNS lookup test
                _state.update {
                    it.copy(
                        phase = "Testing DNS lookup...",
                        dnsResult = DiagnosticsDnsResult(PingTargetStatus.RUNNING, "Looking up $DEFAULT_DNS_DOMAIN..."),
                    )
                }
                val dnsRes = runDnsCheck(DEFAULT_DNS_DOMAIN)
                _state.update { it.copy(dnsResult = dnsRes) }
                recomputeIssues()
                if (!isActive) return@launch

                // 2b. Live Web Health HTTPS check via dongle VPN Network
                _state.update { cur ->
                    cur.copy(
                        phase = "Checking Web Health (Google, YouTube, Cloudflare)...",
                        webHealthResults = cur.webHealthResults.map {
                            it.copy(status = PingTargetStatus.RUNNING, detail = "Probing...")
                        },
                    )
                }
                val webResults = probeWebHealthSites()
                _state.update { it.copy(webHealthResults = webResults) }
                recomputeIssues()
                if (!isActive) return@launch

                // 3. Built-in HTTPS Download & Upload test (strictly bound to dongle VPN when active)
                val blockedReason = SpeedTestRunner.disconnectedReasonOrNull()
                if (blockedReason != null) {
                    SpeedDebugController.tickMbpsWindow()
                    _state.update {
                        it.copy(
                            running = false,
                            phase = "Completed (VPN inactive)",
                            downloadMbps = 0.0,
                            uploadMbps = 0.0,
                            downloadNote = blockedReason,
                            uploadNote = blockedReason,
                            reportUpdatedAtMs = System.currentTimeMillis(),
                        )
                    }
                    recomputeIssues()
                    return@launch
                }

                val (downloadUrl, uploadUrl) = SpeedTestRunner.resolveHttpsSpeedTestUrls(
                    SpeedDebugController.currentSettings().speedTestTargetUrl,
                )

                _state.update {
                    it.copy(
                        phase = "Testing download speed (${SpeedTestRunner.PARALLEL_CONNECTIONS}x HTTPS)...",
                        downloadNote = "Running ${SpeedTestRunner.PARALLEL_CONNECTIONS} streams against $downloadUrl...",
                    )
                }
                val (dlMbps, dlNote) = measureHttpDownload(downloadUrl) { liveDl ->
                    if (isActive) {
                        _state.update {
                            it.copy(
                                downloadMbps = liveDl,
                                downloadNote = "${"%.2f".format(Locale.US, liveDl)} Mbps (live)",
                            )
                        }
                    }
                }
                _state.update { it.copy(downloadMbps = dlMbps, downloadNote = dlNote) }
                if (!isActive) return@launch

                _state.update {
                    it.copy(
                        phase = "Testing upload speed (${SpeedTestRunner.PARALLEL_CONNECTIONS}x HTTPS)...",
                        uploadNote = "Running ${SpeedTestRunner.PARALLEL_CONNECTIONS} streams against $uploadUrl...",
                    )
                }
                val (ulMbps, ulNote) = measureHttpUpload(uploadUrl) { liveUl ->
                    if (isActive) {
                        _state.update {
                            it.copy(
                                uploadMbps = liveUl,
                                uploadNote = "${"%.2f".format(Locale.US, liveUl)} Mbps (live)",
                            )
                        }
                    }
                }
                SpeedDebugController.tickMbpsWindow()
                _state.update {
                    it.copy(
                        running = false,
                        phase = "Completed",
                        uploadMbps = ulMbps,
                        uploadNote = ulNote,
                        reportUpdatedAtMs = System.currentTimeMillis(),
                    )
                }
                recomputeIssues()
            } catch (_: CancellationException) {
                _state.update {
                    it.copy(
                        running = false,
                        phase = "Stopped",
                        reportUpdatedAtMs = System.currentTimeMillis(),
                    )
                }
                recomputeIssues()
            } catch (e: Exception) {
                _state.update {
                    it.copy(
                        running = false,
                        phase = "Error: ${e.message ?: e::class.java.simpleName}",
                        reportUpdatedAtMs = System.currentTimeMillis(),
                    )
                }
                recomputeIssues()
            }
        }
        activeJob = job
    }

    fun stop() {
        activeJob?.cancel()
        activeJob = null
        _state.update {
            if (it.running) it.copy(running = false, phase = "Stopped") else it
        }
        recomputeIssues()
    }

    fun refreshLiveTelemetry() {
        recomputeIssues()
    }

    private fun recomputeIssues() {
        val currentDiag = _state.value
        val session = Mt7601uSessionController.snapshot.value
        val vpn = Mt7601uVpnController.snapshot.value
        val telemetry = SpeedDebugController.telemetry.value
        val updatedIssues = DiagnosticsAnalyzer.analyze(
            diag = currentDiag,
            session = session,
            vpn = vpn,
            telemetry = telemetry,
        )
        _state.update { it.copy(issues = updatedIssues) }
    }

    private suspend fun CoroutineScope.runPingCheck(
        label: String,
        host: String,
        onPartial: (DiagnosticsPingLine) -> Unit,
    ): DiagnosticsPingLine {
        val targetBytes = Mt7601uWpa2CompleteFrames.parseIpv4Address(host)
        val rtts = mutableListOf<Double>()
        var sent = 0
        var received = 0

        for (i in 1..PING_COUNT) {
            if (!isActive) break
            onPartial(
                buildPingLine(
                    label = label,
                    host = host,
                    sent = sent,
                    received = received,
                    rtts = rtts,
                    status = PingTargetStatus.RUNNING,
                    detail = "Sending ping $i/$PING_COUNT...",
                ),
            )
            val rtt = if (targetBytes != null && Mt7601uSessionController.isDataPathReady()) {
                val res = Mt7601uSessionController.runDiagnosticsPing(targetBytes, count = 1)
                sent += (res?.sent ?: 1)
                if (res != null && res.received > 0) {
                    received += res.received
                    res.rttsMs.firstOrNull()
                } else {
                    null
                }
            } else {
                sent++
                val osRtt = probeOsPingOnce(host)
                if (osRtt != null) {
                    received++
                }
                osRtt
            }
            if (rtt != null) {
                rtts += rtt
            }
        }

        val finalStatus = if (received > 0) PingTargetStatus.PASS else PingTargetStatus.FAIL
        return buildPingLine(
            label = label,
            host = host,
            sent = sent,
            received = received,
            rtts = rtts,
            status = finalStatus,
            detail = if (received > 0) {
                "$received/$sent ok (${"%.1f".format(Locale.US, rtts.average())} ms avg)"
            } else {
                "0/$sent replies (100% loss)"
            },
        )
    }

    private fun buildPingLine(
        label: String,
        host: String,
        sent: Int,
        received: Int,
        rtts: List<Double>,
        status: PingTargetStatus,
        detail: String,
    ): DiagnosticsPingLine {
        val loss = if (sent > 0) ((sent - received) * 100.0) / sent.toDouble() else 0.0
        return DiagnosticsPingLine(
            label = label,
            host = host,
            sent = sent,
            received = received,
            lossPercent = loss,
            minMs = rtts.minOrNull(),
            avgMs = if (rtts.isNotEmpty()) rtts.average() else null,
            maxMs = rtts.maxOrNull(),
            status = status,
            detail = detail,
        )
    }

    private fun probeOsPingOnce(host: String): Double? {
        val t0 = System.nanoTime()
        val procOk = runCatching {
            val proc = ProcessBuilder("/system/bin/ping", "-c", "1", "-W", "1", host)
                .redirectErrorStream(true)
                .start()
            val finished = proc.waitFor(1400L, TimeUnit.MILLISECONDS)
            if (!finished) {
                proc.destroyForcibly()
                false
            } else {
                proc.exitValue() == 0
            }
        }.getOrDefault(false)
        if (procOk) {
            return (System.nanoTime() - t0) / 1_000_000.0
        }

        val t1 = System.nanoTime()
        val reachable = runCatching { InetAddress.getByName(host).isReachable(1000) }.getOrDefault(false)
        return if (reachable) (System.nanoTime() - t1) / 1_000_000.0 else null
    }

    private suspend fun runDnsCheck(domain: String): DiagnosticsDnsResult {
        if (Mt7601uSessionController.isDataPathReady()) {
            val res = Mt7601uSessionController.runDiagnosticsDnsLookup(domain)
            if (res != null) {
                if (!res.first) SpeedDebugController.recordDnsFailure(1)
                return DiagnosticsDnsResult(
                    status = if (res.first) PingTargetStatus.PASS else PingTargetStatus.FAIL,
                    detail = res.second,
                )
            }
        }
        return runCatching {
            val addrs = InetAddress.getAllByName(domain)
            if (addrs.isNotEmpty()) {
                DiagnosticsDnsResult(
                    status = PingTargetStatus.PASS,
                    detail = "$domain resolved (${addrs.size} address${if (addrs.size == 1) "" else "es"})",
                )
            } else {
                SpeedDebugController.recordDnsFailure(1)
                DiagnosticsDnsResult(
                    status = PingTargetStatus.FAIL,
                    detail = "No DNS records returned for $domain",
                )
            }
        }.getOrElse { e ->
            SpeedDebugController.recordDnsFailure(1)
            DiagnosticsDnsResult(
                status = PingTargetStatus.FAIL,
                detail = e.message ?: e::class.java.simpleName,
            )
        }
    }

    internal suspend fun probeWebHealthSites(
        connectionFactory: ((URL) -> HttpURLConnection)? = null,
    ): List<WebHealthSiteResult> = coroutineScope {
        val vpnNetwork = if (connectionFactory == null) {
            if (!SpeedTestRunner.isDongleVpnReady()) null else Mt7601uVpnController.currentVpnNetwork()
        } else {
            null
        }
        if (connectionFactory == null && vpnNetwork == null) {
            return@coroutineScope WEB_HEALTH_TARGETS.map { (label, url) ->
                WebHealthSiteResult(
                    label = label,
                    url = url,
                    status = PingTargetStatus.FAIL,
                    detail = "VPN inactive",
                )
            }
        }
        WEB_HEALTH_TARGETS.map { (label, urlStr) ->
            async(Dispatchers.IO) {
                val t0 = System.nanoTime()
                var conn: HttpURLConnection? = null
                try {
                    val url = URL(urlStr)
                    conn = (connectionFactory?.invoke(url) ?: (vpnNetwork!!.openConnection(url) as HttpURLConnection)).apply {
                        requestMethod = "GET"
                        connectTimeout = 5000
                        readTimeout = 5000
                        useCaches = false
                        instanceFollowRedirects = true
                        setRequestProperty("Accept-Encoding", "identity")
                    }
                    val code = conn.responseCode
                    runCatching {
                        val stream = if (code in 200..399) conn.inputStream else conn.errorStream
                        stream?.use { s ->
                            val buf = ByteArray(1024)
                            s.read(buf)
                        }
                    }
                    val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
                    val ok = code in 200..399
                    WebHealthSiteResult(
                        label = label,
                        url = urlStr,
                        status = if (ok) PingTargetStatus.PASS else PingTargetStatus.FAIL,
                        httpCode = code,
                        latencyMs = elapsedMs,
                        detail = "HTTP $code (${"%.0f".format(Locale.US, elapsedMs)} ms)",
                    )
                } catch (e: Exception) {
                    val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
                    WebHealthSiteResult(
                        label = label,
                        url = urlStr,
                        status = PingTargetStatus.FAIL,
                        latencyMs = elapsedMs,
                        detail = e.message?.take(64) ?: e::class.java.simpleName,
                    )
                } finally {
                    runCatching { conn?.disconnect() }
                }
            }
        }.awaitAll()
    }
}
