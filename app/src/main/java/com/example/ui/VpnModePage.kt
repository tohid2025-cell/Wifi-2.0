package com.example.ui

import android.app.Activity
import android.net.VpnService
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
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
import com.example.ui.theme.GlassMeshBackground
import com.example.ui.theme.GlassSurface
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.usb.BlocklistManager
import com.example.usb.DnsUpstreamChoice
import com.example.usb.DnsUpstreamPrefs
import com.example.usb.DomainFilter
import com.example.usb.FloatingBubblePolicy
import com.example.usb.StandaloneVpnController
import com.example.usb.StandaloneVpnMode
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun VpnModePage(
    dongleVpnActive: Boolean,
    onBack: () -> Unit,
    onShowMessage: (String) -> Unit,
) {
    BackHandler { onBack() }

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val vpnSnap by StandaloneVpnController.snapshot.collectAsStateWithLifecycle()
    val filterSnap by DomainFilter.snapshot.collectAsStateWithLifecycle()
    val listState by BlocklistManager.state.collectAsStateWithLifecycle()

    var standaloneDnsChoice by remember { mutableStateOf(DnsUpstreamPrefs.getStandaloneChoice(context)) }
    var standaloneCustomDns by remember { mutableStateOf(DnsUpstreamPrefs.getStandaloneCustomIp(context)) }
    var dongleDnsChoice by remember { mutableStateOf(DnsUpstreamPrefs.getDongleChoice(context)) }
    var dongleCustomDns by remember { mutableStateOf(DnsUpstreamPrefs.getDongleCustomIp(context)) }
    var allowInput by remember { mutableStateOf("") }
    var blockInput by remember { mutableStateOf("") }

    LaunchedEffect(Unit) {
        StandaloneVpnController.loadPrefs(context)
    }

    val vpnPrepareLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val started = StandaloneVpnController.start(context, vpnSnap.experimentalFullTrafficEnabled)
            if (!started) {
                onShowMessage(StandaloneVpnController.NO_INTERNET_MESSAGE)
            }
        } else {
            onShowMessage("VPN permission was denied. Tap Start to allow it.")
        }
    }

    val startStandaloneVpn: () -> Unit = {
        if (!StandaloneVpnController.hasActiveUnderlyingNetwork(context)) {
            StandaloneVpnController.setPlainNotice(StandaloneVpnController.NO_INTERNET_MESSAGE)
            onShowMessage(StandaloneVpnController.NO_INTERNET_MESSAGE)
        } else {
            val prep = runCatching { VpnService.prepare(context) }.getOrNull()
            if (prep != null) {
                vpnPrepareLauncher.launch(prep)
            } else {
                val started = StandaloneVpnController.start(context, vpnSnap.experimentalFullTrafficEnabled)
                if (!started) {
                    onShowMessage(StandaloneVpnController.NO_INTERNET_MESSAGE)
                }
            }
        }
    }

    GlassMeshBackground {
        Scaffold(
            modifier = Modifier
                .fillMaxSize()
                .testTag("vpn_mode_page"),
            containerColor = Color.Transparent,
            contentWindowInsets = WindowInsets.safeDrawing,
            topBar = {
                TopAppBar(
                    title = {
                        Column {
                            Text(
                                text = stringResource(R.string.title_vpn_mode),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = stringResource(R.string.subtitle_vpn_mode),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    },
                    navigationIcon = {
                        IconButton(
                            onClick = onBack,
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .testTag("vpn_mode_back_button"),
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                                contentDescription = stringResource(R.string.action_back),
                            )
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = Color.Transparent,
                    ),
                )
            },
        ) { innerPadding ->
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .widthIn(max = 700.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        // 1. Standalone VPN Mode Card (Phase A DNS Guard + Experimental Phase B)
                        GlassCard(
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("vpn_mode_control_card"),
                            shape = RoundedCornerShape(16.dp),
                            accentBorderColor = if (vpnSnap.running) {
                                MaterialTheme.colorScheme.tertiary
                            } else {
                                MaterialTheme.colorScheme.primary
                            },
                            accentBorderAlpha = if (vpnSnap.running) 0.65f else 0.36f,
                        ) {
                            Column(
                                modifier = Modifier.padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Shield,
                                        contentDescription = null,
                                        tint = if (vpnSnap.running) {
                                            MaterialTheme.colorScheme.tertiary
                                        } else {
                                            MaterialTheme.colorScheme.primary
                                        },
                                        modifier = Modifier.size(24.dp),
                                    )
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = if (vpnSnap.running) {
                                                vpnSnap.mode.label
                                            } else {
                                                "Standalone VPN (No dongle needed)"
                                            },
                                            style = MaterialTheme.typography.titleMedium,
                                            color = MaterialTheme.colorScheme.onSurface,
                                        )
                                        Text(
                                            text = vpnSnap.statusText,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = if (vpnSnap.running) {
                                                MaterialTheme.colorScheme.tertiary
                                            } else {
                                                MaterialTheme.colorScheme.onSurfaceVariant
                                            },
                                        )
                                    }
                                    Surface(
                                        shape = RoundedCornerShape(99.dp),
                                        color = if (vpnSnap.running) {
                                            MaterialTheme.colorScheme.tertiaryContainer
                                        } else {
                                            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f)
                                        },
                                    ) {
                                        Text(
                                            text = if (vpnSnap.running) "ACTIVE" else "OFF",
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.Bold,
                                            color = if (vpnSnap.running) {
                                                MaterialTheme.colorScheme.onTertiaryContainer
                                            } else {
                                                MaterialTheme.colorScheme.onSurfaceVariant
                                            },
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                        )
                                    }
                                }

                                if (!vpnSnap.running) {
                                    GlassSurface(
                                        shape = RoundedCornerShape(10.dp),
                                        borderColor = MaterialTheme.colorScheme.secondary.copy(alpha = 0.6f),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .testTag("vpn_mode_start_notice"),
                                    ) {
                                        Text(
                                            text = StandaloneVpnController.START_NOTICE,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            modifier = Modifier.padding(10.dp),
                                        )
                                    }
                                }

                                vpnSnap.lastPlainNotice?.let { notice ->
                                    GlassSurface(
                                        shape = RoundedCornerShape(10.dp),
                                        borderColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.5f),
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Text(
                                                text = notice,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurface,
                                                modifier = Modifier.weight(1f),
                                            )
                                            IconButton(
                                                onClick = { StandaloneVpnController.clearNotice() },
                                                modifier = Modifier.minimumInteractiveComponentSize(),
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Rounded.Close,
                                                    contentDescription = "Dismiss notice",
                                                    modifier = Modifier.size(16.dp),
                                                )
                                            }
                                        }
                                    }
                                }

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    if (!vpnSnap.running) {
                                        Button(
                                            onClick = startStandaloneVpn,
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .minimumInteractiveComponentSize()
                                                .testTag("vpn_mode_start_button"),
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.PlayArrow,
                                                contentDescription = null,
                                                modifier = Modifier.size(18.dp),
                                            )
                                            Text(
                                                text = if (vpnSnap.experimentalFullTrafficEnabled) {
                                                    "Start Full Traffic (Exp)"
                                                } else {
                                                    "Start DNS Guard"
                                                },
                                                modifier = Modifier.padding(start = 6.dp),
                                            )
                                        }
                                    } else {
                                        Button(
                                            onClick = { StandaloneVpnController.stop(context, "VPN Mode stopped.") },
                                            colors = ButtonDefaults.buttonColors(
                                                containerColor = MaterialTheme.colorScheme.error,
                                                contentColor = MaterialTheme.colorScheme.onError,
                                            ),
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .minimumInteractiveComponentSize()
                                                .testTag("vpn_mode_stop_button"),
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.Stop,
                                                contentDescription = null,
                                                modifier = Modifier.size(18.dp),
                                            )
                                            Text("Stop VPN Mode", modifier = Modifier.padding(start = 6.dp))
                                        }
                                    }
                                }

                                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))

                                // Phase A vs Phase B Experimental Toggle
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            Text(
                                                text = "Experimental: Full traffic",
                                                style = MaterialTheme.typography.bodyMedium,
                                                fontWeight = FontWeight.Medium,
                                                color = MaterialTheme.colorScheme.onSurface,
                                            )
                                            Surface(
                                                shape = RoundedCornerShape(6.dp),
                                                color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.72f),
                                            ) {
                                                Text(
                                                    text = "Not stable yet",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                                )
                                            }
                                        }
                                        Text(
                                            text = "OFF by default (uses stable DNS Guard). Experimental mode relays UDP with per-app UID counts; TCP relay is not complete yet.",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    Switch(
                                        checked = vpnSnap.experimentalFullTrafficEnabled,
                                        onCheckedChange = { exp ->
                                            StandaloneVpnController.setExperimentalFullTraffic(context, exp)
                                            if (vpnSnap.running) {
                                                onShowMessage("Restart VPN Mode to apply the new mode.")
                                            }
                                        },
                                        modifier = Modifier
                                            .minimumInteractiveComponentSize()
                                            .testTag("vpn_mode_experimental_switch"),
                                    )
                                }
                            }
                        }

                        // 2. Traffic & Live DNS View Card
                        GlassCard(
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("vpn_mode_traffic_card"),
                            shape = RoundedCornerShape(16.dp),
                        ) {
                            Column(
                                modifier = Modifier.padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = "Traffic & Live DNS View",
                                        style = MaterialTheme.typography.titleMedium,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    TextButton(
                                        onClick = { StandaloneVpnController.clearLogs() },
                                        modifier = Modifier.minimumInteractiveComponentSize(),
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.DeleteSweep,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp),
                                        )
                                        Text("Clear", modifier = Modifier.padding(start = 4.dp))
                                    }
                                }

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    MetricPill(
                                        label = "Download",
                                        value = FloatingBubblePolicy.formatAutoSpeedRate(vpnSnap.rxMbps),
                                        modifier = Modifier.weight(1f),
                                    )
                                    MetricPill(
                                        label = "Upload",
                                        value = FloatingBubblePolicy.formatAutoSpeedRate(vpnSnap.txMbps),
                                        modifier = Modifier.weight(1f),
                                    )
                                    MetricPill(
                                        label = "Blocked",
                                        value = "${vpnSnap.blockedCount}",
                                        modifier = Modifier.weight(1f),
                                    )
                                }

                                Text(
                                    text = "Privacy note: HTTPS contents cannot be seen, only domain names and data volumes. ${vpnSnap.perAppKnownNote}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )

                                if (vpnSnap.topApps.isNotEmpty()) {
                                    Text(
                                        text = "Top Apps",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    vpnSnap.topApps.take(5).forEach { app ->
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                        ) {
                                            Text(
                                                text = app.label,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurface,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f),
                                            )
                                            Text(
                                                text = formatBytesShort(app.bytes),
                                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFontFamily),
                                                color = MaterialTheme.colorScheme.primary,
                                            )
                                        }
                                    }
                                }

                                if (vpnSnap.topDomains.isNotEmpty()) {
                                    Text(
                                        text = "Top Domains (${vpnSnap.totalQueries} DNS queries)",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    vpnSnap.topDomains.take(8).forEach { entry ->
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Text(
                                                text = entry.domain,
                                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = JetBrainsMonoFontFamily),
                                                color = if (entry.blocked) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f),
                                            )
                                            Text(
                                                text = "${entry.queryCount}q · ${formatBytesShort(entry.bytes)}",
                                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFontFamily),
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                }

                                if (vpnSnap.recentDnsLog.isNotEmpty()) {
                                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))
                                    Text(
                                        text = "Recent DNS Queries",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    vpnSnap.recentDnsLog.take(15).forEach { item ->
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            Text(
                                                text = formatTimeShort(item.timestampMs),
                                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFontFamily),
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                            Text(
                                                text = item.domain,
                                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = JetBrainsMonoFontFamily),
                                                color = MaterialTheme.colorScheme.onSurface,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f),
                                            )
                                            Text(
                                                text = if (item.blocked) "BLOCKED" else "ALLOWED",
                                                style = MaterialTheme.typography.labelSmall,
                                                fontWeight = FontWeight.Bold,
                                                color = if (item.blocked) {
                                                    MaterialTheme.colorScheme.error
                                                } else {
                                                    MaterialTheme.colorScheme.tertiary
                                                },
                                            )
                                        }
                                    }
                                } else {
                                    Text(
                                        text = "No DNS queries recorded yet. Start DNS Guard and open a website.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }

                        // 3. Unsafe-Site Blocking (DomainFilter) Card
                        GlassCard(
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("vpn_mode_filter_card"),
                            shape = RoundedCornerShape(16.dp),
                        ) {
                            Column(
                                modifier = Modifier.padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.WarningAmber,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(22.dp),
                                    )
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = "Unsafe-Site Blocking",
                                            style = MaterialTheme.typography.titleMedium,
                                            color = MaterialTheme.colorScheme.onSurface,
                                        )
                                        Text(
                                            text = "Works in both VPN Mode and Dongle VPN",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    Switch(
                                        checked = filterSnap.enabled,
                                        onCheckedChange = { enabled ->
                                            DomainFilter.setEnabled(enabled, context)
                                            if (enabled && filterSnap.blocklistDomainCount == 0) {
                                                scope.launch { BlocklistManager.updateAllLists(context, manual = false) }
                                            }
                                        },
                                        modifier = Modifier
                                            .minimumInteractiveComponentSize()
                                            .testTag("domain_filter_master_switch"),
                                    )
                                }

                                GlassSurface(
                                    shape = RoundedCornerShape(10.dp),
                                    borderColor = MaterialTheme.colorScheme.secondary.copy(alpha = 0.45f),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Row(
                                        modifier = Modifier.padding(10.dp),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalAlignment = Alignment.Top,
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.Info,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.secondary,
                                            modifier = Modifier.size(16.dp),
                                        )
                                        Text(
                                            text = DomainFilter.HONEST_LIMITATION_NOTICE,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    MetricPill(label = "Today", value = "${filterSnap.blockedToday}", modifier = Modifier.weight(1f))
                                    MetricPill(label = "Total", value = "${filterSnap.blockedTotal}", modifier = Modifier.weight(1f))
                                    MetricPill(label = "Domains", value = "${filterSnap.blocklistDomainCount}", modifier = Modifier.weight(1f))
                                }

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = listState.lastStatusMessage,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurface,
                                        )
                                        Text(
                                            text = "Last update: ${formatDateShort(listState.lastGlobalUpdateMs)}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    Button(
                                        onClick = {
                                            scope.launch {
                                                val ok = BlocklistManager.updateAllLists(context, manual = true)
                                                if (!ok) onShowMessage(BlocklistManager.state.value.lastStatusMessage)
                                            }
                                        },
                                        enabled = !listState.isUpdating,
                                        modifier = Modifier
                                            .minimumInteractiveComponentSize()
                                            .testTag("blocklist_update_button"),
                                    ) {
                                        if (listState.isUpdating) {
                                            CircularProgressIndicator(
                                                modifier = Modifier.size(16.dp),
                                                strokeWidth = 2.dp,
                                                color = MaterialTheme.colorScheme.onPrimary,
                                            )
                                        } else {
                                            Icon(
                                                imageVector = Icons.Rounded.Refresh,
                                                contentDescription = null,
                                                modifier = Modifier.size(16.dp),
                                            )
                                            Text("Update lists", modifier = Modifier.padding(start = 6.dp))
                                        }
                                    }
                                }

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = "Download lists on Wi-Fi / Ethernet only",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Switch(
                                        checked = listState.wifiOnlyUpdates,
                                        onCheckedChange = { BlocklistManager.setWifiOnlyUpdates(context, it) },
                                        modifier = Modifier.minimumInteractiveComponentSize(),
                                    )
                                }

                                // Verified blocklist sources
                                listState.sources.forEach { srcStatus ->
                                    GlassSurface(
                                        shape = RoundedCornerShape(10.dp),
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(10.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    text = srcStatus.source.name,
                                                    style = MaterialTheme.typography.bodySmall,
                                                    fontWeight = FontWeight.SemiBold,
                                                    color = MaterialTheme.colorScheme.onSurface,
                                                )
                                                Text(
                                                    text = "${srcStatus.cachedDomainCount} domains · ${formatDateShort(srcStatus.lastUpdatedMs)}",
                                                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFontFamily),
                                                    color = MaterialTheme.colorScheme.primary,
                                                )
                                                Text(
                                                    text = srcStatus.source.termsSummary,
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                )
                                                srcStatus.lastError?.let { err ->
                                                    Text(
                                                        text = err,
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = MaterialTheme.colorScheme.error,
                                                    )
                                                }
                                            }
                                            Switch(
                                                checked = srcStatus.enabled,
                                                onCheckedChange = { en ->
                                                    BlocklistManager.setSourceEnabled(context, srcStatus.source.id, en)
                                                },
                                                modifier = Modifier.minimumInteractiveComponentSize(),
                                            )
                                        }
                                    }
                                }

                                // Recent blocked domains with one-tap "Allow this"
                                if (filterSnap.recentBlocked.isNotEmpty()) {
                                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))
                                    Text(
                                        text = "Recent Blocked Domains",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    filterSnap.recentBlocked.take(10).forEach { blocked ->
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    text = blocked.domain,
                                                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = JetBrainsMonoFontFamily),
                                                    color = MaterialTheme.colorScheme.error,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                                Text(
                                                    text = "${formatTimeShort(blocked.timestampMs)} · ${blocked.source}",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                )
                                            }
                                            OutlinedButton(
                                                onClick = {
                                                    DomainFilter.addAllowDomain(blocked.domain, context)
                                                    onShowMessage("Allowed ${blocked.domain}")
                                                },
                                                modifier = Modifier.minimumInteractiveComponentSize(),
                                            ) {
                                                Text("Allow this")
                                            }
                                        }
                                    }
                                }

                                // User Allow list (always wins)
                                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))
                                Text(
                                    text = "Allow List (always wins)",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    OutlinedTextField(
                                        value = allowInput,
                                        onValueChange = { allowInput = it },
                                        placeholder = { Text("example.com") },
                                        singleLine = true,
                                        modifier = Modifier.weight(1f),
                                    )
                                    OutlinedButton(
                                        onClick = {
                                            if (DomainFilter.addAllowDomain(allowInput, context)) {
                                                allowInput = ""
                                            } else {
                                                onShowMessage("Enter a valid domain name like example.com")
                                            }
                                        },
                                        modifier = Modifier.minimumInteractiveComponentSize(),
                                    ) {
                                        Icon(Icons.Rounded.Add, contentDescription = "Add allow domain", modifier = Modifier.size(16.dp))
                                        Text("Add")
                                    }
                                }
                                if (filterSnap.userAllowList.isNotEmpty()) {
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        filterSnap.userAllowList.forEach { domain ->
                                            DomainChip(
                                                domain = domain,
                                                isBlocked = false,
                                                onRemove = { DomainFilter.removeAllowDomain(domain, context) },
                                            )
                                        }
                                    }
                                }

                                // User Block list
                                Text(
                                    text = "Custom Block List",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    OutlinedTextField(
                                        value = blockInput,
                                        onValueChange = { blockInput = it },
                                        placeholder = { Text("bad-site.example") },
                                        singleLine = true,
                                        modifier = Modifier.weight(1f),
                                    )
                                    OutlinedButton(
                                        onClick = {
                                            if (DomainFilter.addBlockDomain(blockInput, context)) {
                                                blockInput = ""
                                            } else {
                                                onShowMessage("Enter a valid domain name like bad-site.example")
                                            }
                                        },
                                        modifier = Modifier.minimumInteractiveComponentSize(),
                                    ) {
                                        Icon(Icons.Rounded.Add, contentDescription = "Add block domain", modifier = Modifier.size(16.dp))
                                        Text("Add")
                                    }
                                }
                                if (filterSnap.userBlockList.isNotEmpty()) {
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        filterSnap.userBlockList.forEach { domain ->
                                            DomainChip(
                                                domain = domain,
                                                isBlocked = true,
                                                onRemove = { DomainFilter.removeBlockDomain(domain, context) },
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        // 4. Upstream DNS Resolver Card
                        GlassCard(
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("vpn_mode_dns_card"),
                            shape = RoundedCornerShape(16.dp),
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
                                        imageVector = Icons.Rounded.Dns,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(22.dp),
                                    )
                                    Text(
                                        text = "Upstream DNS Resolver",
                                        style = MaterialTheme.typography.titleMedium,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                }

                                Text(
                                    text = "Standalone VPN Mode (default: Cloudflare 1.1.1.2)",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                DnsUpstreamChoice.ALL_CHOICES.forEach { choice ->
                                    DnsChoiceRow(
                                        choice = choice,
                                        selected = choice == standaloneDnsChoice,
                                        onSelect = {
                                            standaloneDnsChoice = choice
                                            DnsUpstreamPrefs.setStandaloneChoice(context, choice)
                                        },
                                    )
                                }
                                if (standaloneDnsChoice == DnsUpstreamChoice.CUSTOM) {
                                    OutlinedTextField(
                                        value = standaloneCustomDns,
                                        onValueChange = {
                                            standaloneCustomDns = it
                                            if (DnsUpstreamPrefs.isValidIpv4(it)) {
                                                DnsUpstreamPrefs.setStandaloneCustomIp(context, it)
                                            }
                                        },
                                        label = { Text("Custom IPv4 DNS (e.g. 9.9.9.9)") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }

                                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))

                                Text(
                                    text = "Dongle VPN (default: System / DHCP)",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                DnsUpstreamChoice.ALL_CHOICES.forEach { choice ->
                                    DnsChoiceRow(
                                        choice = choice,
                                        selected = choice == dongleDnsChoice,
                                        onSelect = {
                                            dongleDnsChoice = choice
                                            DnsUpstreamPrefs.setDongleChoice(context, choice)
                                        },
                                    )
                                }
                                if (dongleDnsChoice == DnsUpstreamChoice.CUSTOM) {
                                    OutlinedTextField(
                                        value = dongleCustomDns,
                                        onValueChange = {
                                            dongleCustomDns = it
                                            if (DnsUpstreamPrefs.isValidIpv4(it)) {
                                                DnsUpstreamPrefs.setDongleCustomIp(context, it)
                                            }
                                        },
                                        label = { Text("Custom dongle IPv4 DNS") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                            }
                        }

                        Spacer(modifier = Modifier.padding(bottom = 12.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun MetricPill(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    GlassSurface(
        shape = RoundedCornerShape(12.dp),
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = value,
                style = MaterialTheme.typography.titleSmall.copy(fontFamily = JetBrainsMonoFontFamily),
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun DnsChoiceRow(
    choice: DnsUpstreamChoice,
    selected: Boolean,
    onSelect: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = if (selected) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.42f)
        } else {
            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.25f)
        },
        border = BorderStroke(
            width = if (selected) 1.dp else 0.5.dp,
            color = if (selected) {
                MaterialTheme.colorScheme.primary.copy(alpha = 0.65f)
            } else {
                MaterialTheme.colorScheme.outline.copy(alpha = 0.2f)
            },
        ),
        modifier = Modifier
            .fillMaxWidth()
            .minimumInteractiveComponentSize()
            .clickable { onSelect() },
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(selected = selected, onClick = onSelect)
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = choice.label,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = choice.description,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun DomainChip(
    domain: String,
    isBlocked: Boolean,
    onRemove: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(99.dp),
        color = if (isBlocked) {
            MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f)
        } else {
            MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.55f)
        },
        modifier = Modifier
            .minimumInteractiveComponentSize()
            .clickable { onRemove() },
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(
                imageVector = if (isBlocked) Icons.Rounded.Close else Icons.Rounded.CheckCircle,
                contentDescription = "Remove $domain",
                tint = if (isBlocked) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.tertiary,
                modifier = Modifier.size(14.dp),
            )
            Text(
                text = domain,
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFontFamily),
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

private fun formatTimeShort(ms: Long): String =
    SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(ms))

private fun formatDateShort(ms: Long?): String {
    if (ms == null || ms <= 0L) return "Never"
    return SimpleDateFormat("MMM d, HH:mm", Locale.US).format(Date(ms))
}

private fun formatBytesShort(bytes: Long): String = when {
    bytes >= 1_048_576L -> String.format(Locale.US, "%.1f MB", bytes / 1_048_576.0)
    bytes >= 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
    else -> "$bytes B"
}
