package com.example.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.ui.theme.GlassCard
import com.example.ui.theme.GlassCardFill
import com.example.ui.theme.GlassMeshBackground
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.usb.DiagnosisItem
import com.example.usb.DiagnosisSeverity
import com.example.usb.DiagnosticsAnalyzer
import com.example.usb.DiagnosticsDnsResult
import com.example.usb.DiagnosticsPingLine
import com.example.usb.DiagnosticsRunner
import com.example.usb.DiagnosticsUiState
import com.example.usb.Mt7601uSessionSnapshot
import com.example.usb.Mt7601uVpnSnapshot
import com.example.usb.PingTargetStatus
import com.example.usb.SessionConnectionState
import com.example.usb.SpeedDebugController
import com.example.usb.SpeedDebugTelemetry
import com.example.usb.WebHealthSiteResult
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DiagnosticsScreen(
    sessionSnapshot: Mt7601uSessionSnapshot,
    vpnSnapshot: Mt7601uVpnSnapshot,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val diag by DiagnosticsRunner.state.collectAsStateWithLifecycle()
    val settings by SpeedDebugController.settings.collectAsStateWithLifecycle()
    val telemetry by SpeedDebugController.telemetry.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    val latestSession by rememberUpdatedState(sessionSnapshot)

    BackHandler(onBack = onClose)

    DisposableEffect(Unit) {
        onDispose {
            DiagnosticsRunner.stop()
        }
    }

    LaunchedEffect(Unit) {
        DiagnosticsRunner.start()
        while (true) {
            delay(1000L)
            if (latestSession.state != SessionConnectionState.CONNECTED) {
                SpeedDebugController.tickMbpsWindow()
            }
            DiagnosticsRunner.refreshLiveTelemetry()
        }
    }

    val issues = remember(diag, sessionSnapshot, vpnSnapshot, telemetry) {
        DiagnosticsAnalyzer.analyze(
            diag = diag,
            session = sessionSnapshot,
            vpn = vpnSnapshot,
            telemetry = telemetry,
        )
    }

    val copyReportAction = {
        val report = DiagnosticsAnalyzer.formatCopyReport(
            diag = diag,
            session = sessionSnapshot,
            vpn = vpnSnapshot,
            telemetry = telemetry,
            issues = issues,
            settings = settings,
        )
        clipboard.setText(AnnotatedString(report))
        scope.launch {
            snackbarHostState.showSnackbar("Copied Speed & Diagnosis report")
        }
    }

    GlassMeshBackground(modifier = modifier) {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            contentWindowInsets = WindowInsets.safeDrawing,
            containerColor = Color.Transparent,
            snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
            topBar = {
                TopAppBar(
                    navigationIcon = {
                        IconButton(
                            onClick = onClose,
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .testTag("diagnostics_back_button"),
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                                contentDescription = "Back",
                            )
                        }
                    },
                    title = {
                        Column {
                            Text(
                                text = stringResource(R.string.title_speed_diagnosis),
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = diag.phase,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    },
                    actions = {
                        IconButton(
                            onClick = { copyReportAction() },
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .testTag("diagnostics_copy_top_button"),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.ContentCopy,
                                contentDescription = stringResource(R.string.action_copy_report),
                            )
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = GlassCardFill.copy(alpha = 0.56f),
                        titleContentColor = MaterialTheme.colorScheme.onBackground,
                    ),
                )
            },
        ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentAlignment = Alignment.TopCenter,
        ) {
            LazyColumn(
                modifier = Modifier
                    .widthIn(max = 860.dp)
                    .fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item(key = "actions_bar") {
                    DiagnosticsActionHeader(
                        running = diag.running,
                        phase = diag.phase,
                        onStartStop = {
                            if (diag.running) {
                                DiagnosticsRunner.stop()
                            } else {
                                DiagnosticsRunner.start()
                            }
                        },
                        onCopyReport = { copyReportAction() },
                    )
                }

                item(key = "diagnosis_box") {
                    DiagnosisSummaryCard(issues = issues)
                }

                item(key = "speed_box") {
                    DiagnosticsSpeedCard(diag = diag)
                }

                item(key = "ping_dns_box") {
                    DiagnosticsPingAndDnsCard(diag = diag)
                }

                if (diag.webHealthResults.isNotEmpty()) {
                    item(key = "web_health_box") {
                        DiagnosticsWebHealthCard(sites = diag.webHealthResults)
                    }
                }

                item(key = "link_info_box") {
                    DiagnosticsLinkInfoCard(
                        session = sessionSnapshot,
                        vpn = vpnSnapshot,
                        telemetry = telemetry,
                        htRatesEnabledSetting = settings.htRatesEnabled,
                    )
                }

                item(key = "counters_box") {
                    DiagnosticsCountersCard(
                        session = sessionSnapshot,
                        vpn = vpnSnapshot,
                        telemetry = telemetry,
                    )
                }

                item(key = "latency_box") {
                    DiagnosticsLatencyCard(telemetry = telemetry)
                }

                item(key = "tx_aggr_toggle_box") {
                    GlassCard(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("diagnostics_tx_aggr_card"),
                        shape = RoundedCornerShape(16.dp),
                        accentBorderAlpha = 0.35f,
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(
                                    modifier = Modifier
                                        .weight(1f)
                                        .padding(end = 12.dp),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    Text(
                                        text = stringResource(R.string.toggle_tx_aggregation),
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Medium,
                                    )
                                    Text(
                                        text = "Packs multiple TX frames into one USB bulk-out transfer (turn off if link stalls).",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Switch(
                                    checked = settings.txAggregationEnabled,
                                    onCheckedChange = SpeedDebugController::setTxAggregationEnabled,
                                    modifier = Modifier
                                        .minimumInteractiveComponentSize()
                                        .testTag("diagnostics_tx_aggregation_switch"),
                                )
                            }
                            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(
                                    modifier = Modifier
                                        .weight(1f)
                                        .padding(end = 12.dp),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    Text(
                                        text = stringResource(R.string.toggle_rx_aggregation),
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Medium,
                                    )
                                    Text(
                                        text = "Enables MT7601U USB DMA RX bulk aggregation (OFF by default for lower latency).",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Switch(
                                    checked = settings.rxAggregationEnabled,
                                    onCheckedChange = SpeedDebugController::setRxAggregationEnabled,
                                    modifier = Modifier
                                        .minimumInteractiveComponentSize()
                                        .testTag("diagnostics_rx_aggregation_switch"),
                                )
                            }
                            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(
                                    modifier = Modifier
                                        .weight(1f)
                                        .padding(end = 12.dp),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    Text(
                                        text = stringResource(R.string.toggle_ampdu_aggregation),
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Medium,
                                    )
                                    Text(
                                        text = "Uses 802.11n Block Ack (A-MPDU) aggregation for higher HT throughput (OFF by default; reconnect to apply).",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Switch(
                                    checked = settings.ampduAggregationEnabled,
                                    onCheckedChange = SpeedDebugController::setAmpduAggregationEnabled,
                                    modifier = Modifier
                                        .minimumInteractiveComponentSize()
                                        .testTag("diagnostics_ampdu_aggregation_switch"),
                                )
                            }
                            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(
                                    modifier = Modifier
                                        .weight(1f)
                                        .padding(end = 12.dp),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    Text(
                                        text = stringResource(R.string.toggle_block_dns_aaaa),
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Medium,
                                    )
                                    Text(
                                        text = "Replies with empty NOERROR to IPv6 AAAA DNS queries and strips AAAA answers (ON by default).",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Switch(
                                    checked = settings.blockDnsAaaaEnabled,
                                    onCheckedChange = SpeedDebugController::setBlockDnsAaaaEnabled,
                                    modifier = Modifier
                                        .minimumInteractiveComponentSize()
                                        .testTag("diagnostics_block_dns_aaaa_switch"),
                                )
                            }
                            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(
                                    modifier = Modifier
                                        .weight(1f)
                                        .padding(end = 12.dp),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    Text(
                                        text = stringResource(R.string.toggle_drop_quic_udp443),
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Medium,
                                    )
                                    Text(
                                        text = "Injects ICMP Port Unreachable on UDP 443 to force TCP HTTPS fallback if QUIC stalls (OFF by default).",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Switch(
                                    checked = settings.dropQuicUdp443,
                                    onCheckedChange = SpeedDebugController::setDropQuicUdp443,
                                    modifier = Modifier
                                        .minimumInteractiveComponentSize()
                                        .testTag("diagnostics_drop_quic_udp443_switch"),
                                )
                            }
                        }
                    }
                }
            }
        }
        }
    }
}

@Composable
private fun DiagnosticsActionHeader(
    running: Boolean,
    phase: String,
    onStartStop: () -> Unit,
    onCopyReport: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Button(
            onClick = onStartStop,
            colors = if (running) {
                ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
            } else {
                ButtonDefaults.buttonColors()
            },
            modifier = Modifier
                .weight(1f)
                .minimumInteractiveComponentSize()
                .testTag("diagnostics_start_stop_button"),
        ) {
            Icon(
                imageVector = if (running) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = stringResource(if (running) R.string.action_stop_test else R.string.action_start_test),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        OutlinedButton(
            onClick = onCopyReport,
            modifier = Modifier
                .minimumInteractiveComponentSize()
                .testTag("diagnostics_copy_report_button"),
        ) {
            Icon(
                imageVector = Icons.Rounded.ContentCopy,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = stringResource(R.string.action_copy_report),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun DiagnosisSummaryCard(issues: List<DiagnosisItem>) {
    val hasBottleneck = issues.any { it.isBiggestBottleneck }
    val borderColor = if (hasBottleneck) {
        MaterialTheme.colorScheme.error.copy(alpha = 0.65f)
    } else {
        MaterialTheme.colorScheme.tertiary.copy(alpha = 0.5f)
    }

    GlassCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("diagnostics_diagnosis_card"),
        shape = RoundedCornerShape(16.dp),
        accentBorderColor = borderColor,
        accentBorderAlpha = 0.65f,
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = if (hasBottleneck) Icons.Rounded.ErrorOutline else Icons.Rounded.CheckCircle,
                    contentDescription = null,
                    tint = if (hasBottleneck) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.tertiary,
                    modifier = Modifier.size(20.dp),
                )
                Text(
                    text = "Diagnosis",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                )
            }

            issues.forEach { item ->
                val containerColor = when {
                    item.isBiggestBottleneck -> MaterialTheme.colorScheme.errorContainer
                    item.severity == DiagnosisSeverity.CRITICAL -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.65f)
                    item.severity == DiagnosisSeverity.WARNING -> MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f)
                    else -> MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.7f)
                }
                val contentColor = when {
                    item.isBiggestBottleneck || item.severity == DiagnosisSeverity.CRITICAL ->
                        MaterialTheme.colorScheme.onErrorContainer
                    item.severity == DiagnosisSeverity.WARNING -> MaterialTheme.colorScheme.onSecondaryContainer
                    else -> MaterialTheme.colorScheme.onTertiaryContainer
                }
                val itemBorder = if (item.isBiggestBottleneck) {
                    BorderStroke(1.5.dp, MaterialTheme.colorScheme.error)
                } else {
                    null
                }

                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = containerColor,
                    border = itemBorder,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag(if (item.isBiggestBottleneck) "diagnostics_biggest_bottleneck" else "diagnostics_issue_${item.id}"),
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(
                                imageVector = when (item.severity) {
                                    DiagnosisSeverity.CRITICAL -> Icons.Rounded.ErrorOutline
                                    DiagnosisSeverity.WARNING -> Icons.Rounded.Warning
                                    DiagnosisSeverity.OK -> Icons.Rounded.CheckCircle
                                },
                                contentDescription = null,
                                tint = if (item.isBiggestBottleneck) MaterialTheme.colorScheme.error else contentColor,
                                modifier = Modifier.size(16.dp),
                            )
                            if (item.isBiggestBottleneck) {
                                Surface(
                                    shape = RoundedCornerShape(6.dp),
                                    color = MaterialTheme.colorScheme.error,
                                ) {
                                    Text(
                                        text = "BIGGEST BOTTLENECK",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.onError,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                    )
                                }
                            }
                        }
                        Text(
                            text = item.headline,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = contentColor,
                        )
                        Text(
                            text = item.explanation,
                            style = MaterialTheme.typography.bodySmall,
                            color = contentColor,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DiagnosticsSpeedCard(diag: DiagnosticsUiState) {
    GlassCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("diagnostics_speed_card"),
        shape = RoundedCornerShape(16.dp),
        accentBorderAlpha = 0.35f,
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Speed,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp),
                )
                Text(
                    text = "1. Speed Test",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                SpeedStatTile(
                    label = "Download",
                    value = "${formatMbps(diag.downloadMbps)} Mbps",
                    note = diag.downloadNote,
                    modifier = Modifier.weight(1f),
                )
                SpeedStatTile(
                    label = "Upload",
                    value = "${formatMbps(diag.uploadMbps)} Mbps",
                    note = diag.uploadNote,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun SpeedStatTile(
    label: String,
    value: String,
    note: String,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = value,
                style = MaterialTheme.typography.titleMedium.copy(
                    fontFamily = JetBrainsMonoFontFamily,
                    fontWeight = FontWeight.Bold,
                ),
            )
            Text(
                text = note,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun DiagnosticsPingAndDnsCard(diag: DiagnosticsUiState) {
    GlassCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("diagnostics_ping_dns_card"),
        shape = RoundedCornerShape(16.dp),
        accentBorderAlpha = 0.35f,
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = "2. Ping & 3. DNS Lookup",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )

            PingRow(line = diag.routerPing)
            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))
            PingRow(line = diag.cloudflarePing)
            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))
            PingRow(line = diag.googlePing)
            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))
            DnsRow(dns = diag.dnsResult)
        }
    }
}

@Composable
private fun DiagnosticsWebHealthCard(sites: List<WebHealthSiteResult>) {
    GlassCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("diagnostics_web_health_card"),
        shape = RoundedCornerShape(16.dp),
        accentBorderAlpha = 0.35f,
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(R.string.title_web_health),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            sites.forEachIndexed { idx, site ->
                if (idx > 0) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = site.label,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = site.detail,
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFontFamily),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    PassFailBadge(status = site.status)
                }
            }
        }
    }
}

@Composable
private fun PingRow(line: DiagnosticsPingLine) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = "${line.label} (${line.host})",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
            )
            val statsLine = if (line.sent > 0) {
                val rtt = if (line.minMs != null && line.avgMs != null && line.maxMs != null) {
                    "min/avg/max ${formatMs(line.minMs)}/${formatMs(line.avgMs)}/${formatMs(line.maxMs)} ms"
                } else {
                    "no reply"
                }
                "ok ${line.received}/${line.sent} · loss ${"%.0f".format(Locale.US, line.lossPercent)}% · $rtt"
            } else {
                line.detail
            }
            Text(
                text = statsLine,
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFontFamily),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        PassFailBadge(status = line.status)
    }
}

@Composable
private fun DnsRow(dns: DiagnosticsDnsResult) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = "DNS Lookup",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
            )
            Text(
                text = dns.detail,
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFontFamily),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        PassFailBadge(status = dns.status)
    }
}

@Composable
private fun PassFailBadge(status: PingTargetStatus) {
    val (bgColor, fgColor, label, icon) = when (status) {
        PingTargetStatus.PASS -> QuadBadgeStyle(
            MaterialTheme.colorScheme.tertiaryContainer,
            MaterialTheme.colorScheme.onTertiaryContainer,
            "PASS",
            Icons.Rounded.CheckCircle,
        )
        PingTargetStatus.FAIL -> QuadBadgeStyle(
            MaterialTheme.colorScheme.errorContainer,
            MaterialTheme.colorScheme.onErrorContainer,
            "FAIL",
            Icons.Rounded.ErrorOutline,
        )
        PingTargetStatus.RUNNING -> QuadBadgeStyle(
            MaterialTheme.colorScheme.primaryContainer,
            MaterialTheme.colorScheme.onPrimaryContainer,
            "RUN",
            null,
        )
        PingTargetStatus.PENDING -> QuadBadgeStyle(
            MaterialTheme.colorScheme.surfaceVariant,
            MaterialTheme.colorScheme.onSurfaceVariant,
            "WAIT",
            null,
        )
    }
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = bgColor,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (icon != null) {
                Icon(
                    imageVector = icon,
                    contentDescription = label,
                    tint = fgColor,
                    modifier = Modifier.size(14.dp),
                )
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Bold,
                color = fgColor,
            )
        }
    }
}

private data class QuadBadgeStyle(
    val bg: androidx.compose.ui.graphics.Color,
    val fg: androidx.compose.ui.graphics.Color,
    val label: String,
    val icon: androidx.compose.ui.graphics.vector.ImageVector?,
)

@Composable
private fun DiagnosticsLinkInfoCard(
    session: Mt7601uSessionSnapshot,
    vpn: Mt7601uVpnSnapshot,
    telemetry: SpeedDebugTelemetry,
    htRatesEnabledSetting: Boolean,
) {
    val ssidText = session.ssid?.takeIf { it.isNotBlank() } ?: "Not connected"
    val rssiText = session.apRssiDbm?.let { "$it dBm" } ?: "N/A"
    val modeText = session.currentPhyMode ?: telemetry.activePhyLabel
    val rateText = "${session.currentTxRateMbps ?: telemetry.activeRateMbps} Mbps ($modeText)"
    val uptimeText = "${maxOf(session.uptimeSec, vpn.uptimeSec)}s"
    val tag45Text = when (session.htTag45Sent ?: telemetry.htTag45Sent) {
        true -> "yes"
        false -> "no"
        null -> "N/A"
    }
    val apHtText = session.apHtSummary ?: telemetry.apHtSummary ?: "N/A"
    val assocStatusText = session.assocStatusText ?: telemetry.assocStatusText ?: "N/A"
    val rateCtlText = session.activeRateCtlHex ?: telemetry.activeRateCtlHex
    val fallbackReasonText = session.rateFallbackReason ?: telemetry.rateFallbackReason
    val htEnabledRuntimeText = (session.htRatesEnabledRuntime ?: htRatesEnabledSetting).toString()
    val perRateText = session.perRateTxStats?.takeIf { it.isNotBlank() && it != "none" } ?: telemetry.perRateTxStats

    GlassCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("diagnostics_link_card"),
        shape = RoundedCornerShape(16.dp),
        accentBorderAlpha = 0.35f,
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "4. Link Info",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            KeyValueLine("Connected network", ssidText)
            KeyValueLine("Signal", rssiText)
            KeyValueLine("TX rate", rateText)
            KeyValueLine("Uptime", uptimeText)
            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))
            KeyValueLine("Tag 45 sent", tag45Text)
            KeyValueLine("apHtSummary", apHtText)
            KeyValueLine("Assoc status", assocStatusText)
            KeyValueLine("rate_ctl", rateCtlText)
            KeyValueLine("Fallback reason", fallbackReasonText)
            KeyValueLine("htRatesEnabled", htEnabledRuntimeText)
            KeyValueLine(
                "A-MPDU / Block Ack",
                "TX=${if (telemetry.ampduTxActive) "active(win=${telemetry.ampduTxWindow})" else "off"} / RX=${if (telemetry.ampduRxActive) "active" else "off"}",
            )
            KeyValueLine("Per-rate TX stats", perRateText)
        }
    }
}

@Composable
private fun DiagnosticsCountersCard(
    session: Mt7601uSessionSnapshot,
    vpn: Mt7601uVpnSnapshot,
    telemetry: SpeedDebugTelemetry,
) {
    val queueFullDrops = maxOf(telemetry.txQueueFullDrops, vpn.txDropQueueFull)
    val rxBcastOther = maxOf(telemetry.rxDropBroadcastOther, vpn.rxDropOther + vpn.rxDropAmsdu)
    val rxIpv6 = maxOf(telemetry.rxDropIpv6, vpn.rxDropIpv6)
    val rxDecrypt = telemetry.rxDropDecrypt
    val rxQueue = telemetry.rxDropQueue
    val rxMalformed = telemetry.rxDropMalformed
    val rxErrors = maxOf(telemetry.rxErrors, vpn.rxErrors, session.rxErrorCount.toLong())
    val totalDrops = maxOf(
        telemetry.drops,
        vpn.txDropQueueFull + vpn.txDropOther + vpn.txDropArpTimeout + vpn.rxDropOther + vpn.rxDropIpv6 + vpn.rxDropAmsdu,
    )
    val queueDepthText = "${"%.1f".format(Locale.US, telemetry.queueDepthAvg)} / ${telemetry.queueDepthMax}"

    GlassCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("diagnostics_counters_card"),
        shape = RoundedCornerShape(16.dp),
        accentBorderAlpha = 0.35f,
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "5. Counters",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            KeyValueLine("TX queueFull drops", queueFullDrops.toString())
            KeyValueLine("TX retries", telemetry.txRetries.toString())
            KeyValueLine("RX errors", rxErrors.toString())
            KeyValueLine("Drops (total)", totalDrops.toString())
            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))
            Text(
                text = "RX drops breakdown",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            KeyValueLine("  Broadcast / other-network", rxBcastOther.toString())
            KeyValueLine("  IPv6", rxIpv6.toString())
            KeyValueLine("  Decrypt", rxDecrypt.toString())
            KeyValueLine("  Queue (RX / TX)", "$rxQueue / $queueFullDrops")
            if (rxMalformed > 0L) {
                KeyValueLine("  Malformed", rxMalformed.toString())
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))
            KeyValueLine("Queue depth (avg / max)", queueDepthText)
            KeyValueLine("Packets per transfer (avg)", "%.1f".format(Locale.US, telemetry.txPacketsPerTransferAvg))
            Text(
                text = "1.0 means aggregation is off",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))
            Text(
                text = "Web, MTU & RX handling",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val txIpv6Drops = maxOf(telemetry.txDropIpv6, vpn.txDropIpv6)
            KeyValueLine("  TX ACK/DNS drops", telemetry.txAckOrDnsDrops.toString())
            KeyValueLine("  DNS fail", telemetry.dnsFailCount.toString())
            KeyValueLine("  TCP reset / timeout", telemetry.tcpResetOrTimeoutCount.toString())
            KeyValueLine("    TX / RX RST", "${telemetry.tcpTxRstCount} / ${telemetry.tcpRxRstCount}")
            KeyValueLine(
                "    Timeouts (SYN / Data / FIN)",
                "${telemetry.tcpSynTimeoutCount} / ${telemetry.tcpDataTimeoutCount} / ${telemetry.tcpFinTimeoutCount}",
            )
            KeyValueLine("    Fail ports / sizes", "${telemetry.tcpFailPortsSummary} | ${telemetry.tcpFailSizesSummary}")
            KeyValueLine("  IPv6 rejected (fail-fast)", telemetry.ipv6RejectedCount.toString())
            KeyValueLine("  DNS pkts (TX / RX)", "${telemetry.txDnsPackets} / ${telemetry.rxDnsPackets}")
            KeyValueLine("  DNS AAAA (blocked / stripped)", "${telemetry.dnsAaaaBlockedCount} / ${telemetry.dnsAaaaStrippedCount}")
            KeyValueLine("  QUIC UDP 443 (TX / RX / drop)", "${telemetry.txQuicUdp443} / ${telemetry.rxQuicUdp443} / ${telemetry.txQuicDropped}")
            KeyValueLine("  TCP MSS clamped (TX / RX)", "${telemetry.txMssClamped} / ${telemetry.rxMssClamped}")
            KeyValueLine("  IPv4 frags (TX / RX)", "${telemetry.txIpv4Fragmented} / ${telemetry.rxIpv4Fragments}")
            KeyValueLine("  ICMP Frag Needed / TX IPv6 drop", "${telemetry.txIcmpFragNeededSent} / $txIpv6Drops")
            KeyValueLine("  RX csum err / dup drops", "${telemetry.rxChecksumErrors} / ${telemetry.rxDupDrops}")
            KeyValueLine(
                "  RX csum (hwFlag / falsePos / swDrop)",
                "${telemetry.rxChecksumHwFlagged} / ${telemetry.rxChecksumHwFalsePositives} / ${telemetry.rxChecksumSwCorruptDrops}",
            )
            KeyValueLine("  RX A-MSDU (frames / subframes)", "${telemetry.rxAmsduDecoded} / ${telemetry.rxAmsduSubframes}")
            KeyValueLine("  RX 802.11 frag (ok / drops)", "${telemetry.rxFragReassembled} / ${telemetry.rxFragDrops}")
            if (telemetry.rxChecksumSamples.isNotEmpty()) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("diagnostics_rx_csum_samples"),
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = "RX checksum samples (IPs masked)",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        telemetry.rxChecksumSamples.forEach { sample ->
                            Text(
                                text = sample,
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFontFamily),
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))
            Text(
                text = "USB Health Check",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            KeyValueLine("  Bulk endpoint mode", telemetry.usbSpeedModeLabel)
            KeyValueLine(
                "  RX failures (total / sec)",
                "${telemetry.usbRxFailuresTotal} (${"%.1f".format(Locale.US, telemetry.usbRxFailuresPerSec)}/s)",
            )
            KeyValueLine(
                "  TX failures (total / sec)",
                "${telemetry.usbTxFailuresTotal} (${"%.1f".format(Locale.US, telemetry.usbTxFailuresPerSec)}/s)",
            )
            KeyValueLine(
                "  Short reads (total / sec)",
                "${telemetry.usbShortReadsTotal} (${"%.1f".format(Locale.US, telemetry.usbShortReadsPerSec)}/s)",
            )
            KeyValueLine(
                "  Unexpected resets / peak fail/s",
                "${telemetry.usbUnexpectedResets} / ${"%.1f".format(Locale.US, telemetry.usbPeakFailuresPerSec)}",
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))
            Text(
                text = "Sustained Load (${telemetry.sustainedWindowSec}s window)",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            KeyValueLine(
                "  Queue depth (avg / max)",
                "${"%.1f".format(Locale.US, telemetry.sustainedQueueDepthAvg)} / ${telemetry.sustainedQueueDepthMax}",
            )
            KeyValueLine(
                "  TX drops (queue / ACK-DNS)",
                "${telemetry.sustainedTxQueueDrops} / ${telemetry.sustainedTxCriticalDrops}",
            )
            KeyValueLine(
                "  Packets/xfer (avg) / USB fail",
                "${"%.1f".format(Locale.US, telemetry.sustainedTxPacketsPerTransferAvg)} / ${telemetry.sustainedUsbFailures}",
            )
        }
    }
}

@Composable
private fun DiagnosticsLatencyCard(telemetry: SpeedDebugTelemetry) {
    GlassCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("diagnostics_latency_card"),
        shape = RoundedCornerShape(16.dp),
        accentBorderAlpha = 0.35f,
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "6. Latency Breakdown (avg / max ms per sec)",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            KeyValueLine("USB read (processing)", formatAvgMaxMs(telemetry.usbReadAvgMs, telemetry.usbReadMaxMs))
            KeyValueLine("USB read idle wait", formatAvgMaxMs(telemetry.usbReadIdleWaitAvgMs, telemetry.usbReadIdleWaitMaxMs))
            KeyValueLine("USB write", formatAvgMaxMs(telemetry.usbWriteAvgMs, telemetry.usbWriteMaxMs))
            KeyValueLine(
                "USB write per transfer",
                formatAvgMaxMs(telemetry.usbWritePerTransferAvgMs, telemetry.usbWritePerTransferMaxMs),
            )
            KeyValueLine("Packet processing", formatAvgMaxMs(telemetry.packetProcAvgMs, telemetry.packetProcMaxMs))
            KeyValueLine("VPN TUN read/write", formatAvgMaxMs(telemetry.vpnTunAvgMs, telemetry.vpnTunMaxMs))
        }
    }
}

@Composable
private fun KeyValueLine(
    label: String,
    value: String,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(end = 12.dp),
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall.copy(
                fontFamily = JetBrainsMonoFontFamily,
                fontWeight = FontWeight.SemiBold,
            ),
            textAlign = androidx.compose.ui.text.style.TextAlign.End,
            modifier = Modifier.weight(1f, fill = false),
        )
    }
}

private fun formatMbps(mbps: Double): String = "%.2f".format(Locale.US, mbps)
private fun formatMs(ms: Double): String = "%.1f".format(Locale.US, ms)
private fun formatAvgMaxMs(avg: Double, max: Double): String =
    "${"%.2f".format(Locale.US, avg)} / ${"%.2f".format(Locale.US, max)} ms"
