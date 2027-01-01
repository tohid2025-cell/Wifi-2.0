package com.example.ui

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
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
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Tune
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
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.ui.theme.GlassCard
import com.example.ui.theme.GlassCardFill
import com.example.ui.theme.GlassMeshBackground
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.usb.SpeedDebugController
import com.example.usb.SpeedDebugSettings
import com.example.usb.SpeedDebugTelemetry
import com.example.usb.SpeedTestRunner
import java.util.Locale
import kotlinx.coroutines.delay

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DebugSpeedScreen(
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val settings by SpeedDebugController.settings.collectAsStateWithLifecycle()
    val telemetry by SpeedDebugController.telemetry.collectAsStateWithLifecycle()

    BackHandler(onBack = onClose)

    LaunchedEffect(Unit) {
        while (true) {
            delay(1000L)
            SpeedDebugController.tickMbpsWindow()
        }
    }

    GlassMeshBackground(modifier = modifier) {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            contentWindowInsets = WindowInsets.safeDrawing,
            containerColor = Color.Transparent,
            topBar = {
                TopAppBar(
                    navigationIcon = {
                        IconButton(
                            onClick = onClose,
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .testTag("debug_speed_back_button"),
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
                                text = stringResource(R.string.title_debug_speed),
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = stringResource(R.string.subtitle_debug_speed),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    },
                    actions = {
                        TextButton(
                            onClick = { SpeedDebugController.resetCounters() },
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .testTag("debug_speed_reset_button"),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.RestartAlt,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(stringResource(R.string.action_reset_counters))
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
                    item(key = "telemetry_card") {
                        LiveTelemetryCard(
                            telemetry = telemetry,
                            activeMtu = settings.activeMtu,
                        )
                    }

                    item(key = "toggles_card") {
                        OptimizationTogglesCard(settings = settings)
                    }

                    item(key = "speed_test_card") {
                        BuiltInSpeedTestCard(
                            settings = settings,
                            telemetry = telemetry,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun LiveTelemetryCard(
    telemetry: SpeedDebugTelemetry,
    activeMtu: Int,
) {
    GlassCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("debug_speed_telemetry_card"),
        shape = RoundedCornerShape(16.dp),
        accentBorderColor = MaterialTheme.colorScheme.primary,
        accentBorderAlpha = 0.4f,
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.primaryContainer,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Speed,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier
                                .padding(8.dp)
                                .size(20.dp),
                        )
                    }
                    Column {
                        Text(
                            text = "Live Dongle Throughput & Link Counters",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = "PHY: ${telemetry.activePhyLabel} (${telemetry.activeRateMbps} Mbps) · MTU $activeMtu",
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontFamily = JetBrainsMonoFontFamily,
                            ),
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                MetricTile(
                    label = "TX Mbps",
                    value = formatMbps(telemetry.txMbps),
                    subValue = "Peak ${formatMbps(telemetry.peakTxMbps)}",
                    modifier = Modifier.weight(1f),
                )
                MetricTile(
                    label = "RX Mbps",
                    value = formatMbps(telemetry.rxMbps),
                    subValue = "Peak ${formatMbps(telemetry.peakRxMbps)}",
                    modifier = Modifier.weight(1f),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CounterChipTile(
                    label = "TX Retries",
                    value = telemetry.txRetries.toString(),
                    modifier = Modifier.weight(1f),
                )
                CounterChipTile(
                    label = "RX Errors",
                    value = telemetry.rxErrors.toString(),
                    modifier = Modifier.weight(1f),
                )
                CounterChipTile(
                    label = "Drops",
                    value = telemetry.drops.toString(),
                    modifier = Modifier.weight(1f),
                )
            }

            Text(
                text = "Cumulative: TX=${formatBytes(telemetry.totalTxBytes)} | RX=${formatBytes(telemetry.totalRxBytes)}",
                style = MaterialTheme.typography.labelSmall.copy(
                    fontFamily = JetBrainsMonoFontFamily,
                ),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (telemetry.lastOneSecSummary.isNotBlank()) {
                Text(
                    text = telemetry.lastOneSecSummary,
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontFamily = JetBrainsMonoFontFamily,
                    ),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun MetricTile(
    label: String,
    value: String,
    subValue: String,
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
                text = "$value Mbps",
                style = MaterialTheme.typography.titleMedium.copy(
                    fontFamily = JetBrainsMonoFontFamily,
                    fontWeight = FontWeight.Bold,
                ),
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = subValue,
                style = MaterialTheme.typography.labelSmall.copy(
                    fontFamily = JetBrainsMonoFontFamily,
                ),
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

@Composable
private fun CounterChipTile(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = value,
                style = MaterialTheme.typography.titleSmall.copy(
                    fontFamily = JetBrainsMonoFontFamily,
                    fontWeight = FontWeight.SemiBold,
                ),
            )
        }
    }
}

@Composable
internal fun OptimizationTogglesCard(settings: SpeedDebugSettings) {
    GlassCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("debug_speed_toggles_card"),
        shape = RoundedCornerShape(16.dp),
        accentBorderAlpha = 0.35f,
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Tune,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp),
                    )
                    Text(
                        text = "Speed Optimization Toggles",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                OutlinedButton(
                    onClick = { SpeedDebugController.resetSettingsToDefaults() },
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("debug_speed_reset_toggles_button"),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    Text("Defaults")
                }
            }

            Text(
                text = "TX Aggregation, RX Aggregation, and A-MPDU Block Ack are OFF by default for clean stability and low latency. Reconnect Step 17a / restart Step 17b VPN after changing aggregation, MTU, or HT mode.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))

            ToggleOptionRow(
                label = stringResource(R.string.toggle_tx_aggregation),
                checked = settings.txAggregationEnabled,
                onCheckedChange = SpeedDebugController::setTxAggregationEnabled,
                testTag = "toggle_tx_aggregation",
            )
            ToggleOptionRow(
                label = stringResource(R.string.toggle_rx_aggregation),
                checked = settings.rxAggregationEnabled,
                onCheckedChange = SpeedDebugController::setRxAggregationEnabled,
                testTag = "toggle_rx_aggregation",
            )
            ToggleOptionRow(
                label = stringResource(R.string.toggle_ampdu_aggregation),
                checked = settings.ampduAggregationEnabled,
                onCheckedChange = SpeedDebugController::setAmpduAggregationEnabled,
                testTag = "toggle_ampdu_aggregation",
            )
            ToggleOptionRow(
                label = stringResource(R.string.toggle_parallel_rx_urbs),
                checked = settings.parallelRxUrbs,
                onCheckedChange = SpeedDebugController::setParallelRxUrbs,
                testTag = "toggle_parallel_rx_urbs",
            )
            ToggleOptionRow(
                label = stringResource(R.string.toggle_tx_batch_queue),
                checked = settings.txBatchQueue,
                onCheckedChange = SpeedDebugController::setTxBatchQueue,
                testTag = "toggle_tx_batch_queue",
            )
            ToggleOptionRow(
                label = stringResource(R.string.toggle_vpn_fast_loop),
                checked = settings.vpnFastLoop,
                onCheckedChange = SpeedDebugController::setVpnFastLoop,
                testTag = "toggle_vpn_fast_loop",
            )
            ToggleOptionRow(
                label = stringResource(R.string.toggle_mtu_1500),
                checked = settings.mtu1500,
                onCheckedChange = SpeedDebugController::setMtu1500,
                testTag = "toggle_mtu_1500",
            )
            ToggleOptionRow(
                label = stringResource(R.string.toggle_ht_rates),
                checked = settings.htRatesEnabled,
                onCheckedChange = SpeedDebugController::setHtRatesEnabled,
                testTag = "toggle_ht_rates",
            )
            ToggleOptionRow(
                label = stringResource(R.string.toggle_block_dns_aaaa),
                checked = settings.blockDnsAaaaEnabled,
                onCheckedChange = SpeedDebugController::setBlockDnsAaaaEnabled,
                testTag = "toggle_block_dns_aaaa",
            )
            ToggleOptionRow(
                label = stringResource(R.string.toggle_drop_quic_udp443),
                checked = settings.dropQuicUdp443,
                onCheckedChange = SpeedDebugController::setDropQuicUdp443,
                testTag = "toggle_drop_quic_udp443",
            )
        }
    }
}

@Composable
private fun ToggleOptionRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    testTag: String,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .minimumInteractiveComponentSize()
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier
                .weight(1f)
                .padding(end = 12.dp),
        )
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier
                .minimumInteractiveComponentSize()
                .testTag(testTag),
        )
    }
}

@Composable
private fun BuiltInSpeedTestCard(
    settings: SpeedDebugSettings,
    telemetry: SpeedDebugTelemetry,
) {
    val context = LocalContext.current
    GlassCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("debug_speed_test_card"),
        shape = RoundedCornerShape(16.dp),
        accentBorderAlpha = 0.35f,
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = "Dongle Speed Test (Download / Upload via VPN)",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )

            OutlinedTextField(
                value = settings.speedTestTargetUrl,
                onValueChange = SpeedDebugController::setSpeedTestTargetUrl,
                label = { Text(stringResource(R.string.label_speed_test_url)) },
                singleLine = true,
                enabled = !telemetry.speedTestRunning,
                textStyle = MaterialTheme.typography.bodySmall.copy(
                    fontFamily = JetBrainsMonoFontFamily,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("speed_test_url_input"),
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                MetricTile(
                    label = "Download",
                    value = formatMbps(telemetry.speedTestDownloadMbps),
                    subValue = telemetry.speedTestPhase,
                    modifier = Modifier.weight(1f),
                )
                MetricTile(
                    label = "Upload",
                    value = formatMbps(telemetry.speedTestUploadMbps),
                    subValue = if (telemetry.speedTestRunning) "Active" else "Idle",
                    modifier = Modifier.weight(1f),
                )
            }

            Button(
                onClick = {
                    if (telemetry.speedTestRunning) {
                        SpeedTestRunner.stop()
                    } else {
                        SpeedTestRunner.start(settings.speedTestTargetUrl)
                    }
                },
                colors = if (telemetry.speedTestRunning) {
                    ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                } else {
                    ButtonDefaults.buttonColors()
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .minimumInteractiveComponentSize()
                    .testTag("speed_test_action_button"),
            ) {
                Icon(
                    imageVector = if (telemetry.speedTestRunning) {
                        Icons.Rounded.Stop
                    } else {
                        Icons.Rounded.PlayArrow
                    },
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    stringResource(
                        if (telemetry.speedTestRunning) {
                            R.string.action_stop_speed_test
                        } else {
                            R.string.action_start_speed_test
                        },
                    ),
                )
            }

            OutlinedButton(
                onClick = {
                    runCatching {
                        context.startActivity(
                            Intent(Intent.ACTION_VIEW, Uri.parse(SpeedTestRunner.FAST_COM_URL)),
                        )
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .minimumInteractiveComponentSize()
                    .testTag("debug_open_fast_com_button"),
                shape = RoundedCornerShape(10.dp),
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.action_open_fast_com))
            }

            Surface(
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = telemetry.speedTestSummary,
                    style = MaterialTheme.typography.bodySmall.copy(
                        fontFamily = JetBrainsMonoFontFamily,
                    ),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(10.dp),
                )
            }
        }
    }
}

private fun formatMbps(mbps: Double): String = "%.2f".format(Locale.US, mbps)

private fun formatBytes(bytes: Long): String {
    return when {
        bytes < 1024L -> "${bytes} B"
        bytes < 1024L * 1024L -> "%.1f KB".format(Locale.US, bytes / 1024.0)
        else -> "%.2f MB".format(Locale.US, bytes / (1024.0 * 1024.0))
    }
}
