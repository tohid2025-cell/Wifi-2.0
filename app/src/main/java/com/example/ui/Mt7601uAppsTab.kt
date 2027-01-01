package com.example.ui

import android.content.pm.PackageManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Android
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Block
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.VpnLock
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import com.example.R
import com.example.ui.theme.GlassCard
import com.example.ui.theme.GlassCardFill
import com.example.ui.theme.GlassSurface
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.usb.AppTrafficEntry
import com.example.usb.AppsTrafficSnapshot
import com.example.usb.InstalledAppItem
import com.example.usb.VpnAppRoutingMode
import com.example.usb.VpnAppRoutingUiState
import java.util.Locale

object AppsTrafficFormatters {
    fun formatBytes(bytes: Long): String {
        val safe = bytes.coerceAtLeast(0L)
        return when {
            safe < 1024L -> "$safe B"
            safe < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", safe / 1024.0)
            safe < 1024L * 1024L * 1024L -> String.format(Locale.US, "%.2f MB", safe / (1024.0 * 1024.0))
            else -> String.format(Locale.US, "%.2f GB", safe / (1024.0 * 1024.0 * 1024.0))
        }
    }

    fun formatSpeed(bytesPerSec: Long): String {
        val safe = bytesPerSec.coerceAtLeast(0L)
        return when {
            safe < 1024L -> "$safe B/s"
            safe < 1024L * 1024L -> String.format(Locale.US, "%.1f KB/s", safe / 1024.0)
            else -> String.format(Locale.US, "%.2f MB/s", safe / (1024.0 * 1024.0))
        }
    }
}

private enum class AppsSubTab {
    VPN_ROUTING,
    LIVE_TRAFFIC,
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun Mt7601uAppsTab(
    snapshot: AppsTrafficSnapshot,
    onToggleBlockApp: (packageName: String, uid: Int, blocked: Boolean) -> Unit,
    onUnblockAll: () -> Unit,
    routingState: VpnAppRoutingUiState = VpnAppRoutingUiState(),
    onSetRoutingMode: (VpnAppRoutingMode) -> Unit = {},
    onToggleAppVpnRouting: (packageName: String, routeThroughDongle: Boolean) -> Unit = { _, _ -> },
    onResetVpnRouting: () -> Unit = {},
    onReconnectToApplyRouting: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val pm = remember(context) { context.packageManager }
    val blockedCount = snapshot.blockedPackages.size
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var subTab by rememberSaveable { mutableStateOf(AppsSubTab.VPN_ROUTING) }

    val cleanQuery = searchQuery.trim().lowercase(Locale.US)
    val trafficByPkg = remember(snapshot.entries) {
        snapshot.entries.associateBy { it.packageName }
    }

    val filteredInstalledApps = remember(routingState.installedApps, cleanQuery) {
        if (cleanQuery.isEmpty()) {
            routingState.installedApps
        } else {
            routingState.installedApps.filter { app ->
                app.appName.lowercase(Locale.US).contains(cleanQuery) ||
                    app.packageName.lowercase(Locale.US).contains(cleanQuery)
            }
        }
    }

    val filteredTrafficEntries = remember(snapshot.entries, cleanQuery) {
        if (cleanQuery.isEmpty()) {
            snapshot.entries
        } else {
            snapshot.entries.filter { entry ->
                entry.appName.lowercase(Locale.US).contains(cleanQuery) ||
                    entry.packageName.lowercase(Locale.US).contains(cleanQuery)
            }
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .testTag("apps_traffic_screen"),
        contentAlignment = Alignment.TopCenter,
    ) {
        LazyColumn(
            modifier = Modifier
                .widthIn(max = 860.dp)
                .fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "apps_routing_header") {
                VpnAppRoutingHeaderCard(
                    routingState = routingState,
                    snapshot = snapshot,
                    subTab = subTab,
                    searchQuery = searchQuery,
                    onSearchQueryChange = { searchQuery = it },
                    onSelectSubTab = { subTab = it },
                    onSetRoutingMode = onSetRoutingMode,
                    onResetVpnRouting = onResetVpnRouting,
                    onReconnectToApply = onReconnectToApplyRouting,
                )
            }

            if (routingState.needsReconnectToApply) {
                item(key = "apps_reconnect_banner") {
                    GlassCard(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("apps_reconnect_banner"),
                        shape = RoundedCornerShape(16.dp),
                        accentBorderColor = MaterialTheme.colorScheme.secondary,
                        accentBorderAlpha = 0.72f,
                        containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.42f),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.WarningAmber,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.secondary,
                                modifier = Modifier.size(22.dp),
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(R.string.title_vpn_routing_reconnect_needed),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    text = stringResource(R.string.body_vpn_routing_reconnect_needed),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Button(
                                onClick = onReconnectToApplyRouting,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = MaterialTheme.colorScheme.secondary,
                                    contentColor = MaterialTheme.colorScheme.onSecondary,
                                ),
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .testTag("apps_reconnect_apply_button"),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Refresh,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.action_reconnect_vpn_apply))
                            }
                        }
                    }
                }
            }

            when (subTab) {
                AppsSubTab.VPN_ROUTING -> {
                    if (filteredInstalledApps.isEmpty()) {
                        item(key = "apps_routing_empty") {
                            GlassCard(
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(16.dp),
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(24.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Apps,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(28.dp),
                                    )
                                    Text(
                                        text = if (cleanQuery.isNotEmpty()) {
                                            "No installed apps match \"$searchQuery\""
                                        } else {
                                            "No launchable apps found"
                                        },
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                }
                            }
                        }
                    } else {
                        items(
                            items = filteredInstalledApps,
                            key = { item -> "route_${item.packageName}" },
                        ) { app ->
                            InstalledAppRoutingCard(
                                app = app,
                                mode = routingState.mode,
                                liveTraffic = trafficByPkg[app.packageName],
                                pm = pm,
                                onToggleRouteThroughDongle = { routeViaDongle ->
                                    onToggleAppVpnRouting(app.packageName, routeViaDongle)
                                },
                            )
                        }
                    }
                }

                AppsSubTab.LIVE_TRAFFIC -> {
                    item(key = "apps_header") {
                        AppsTrafficHeaderCard(
                            snapshot = snapshot,
                            blockedCount = blockedCount,
                            onUnblockAll = onUnblockAll,
                        )
                    }

                    if (filteredTrafficEntries.isEmpty()) {
                        item(key = "apps_empty") {
                            AppsTrafficEmptyCard()
                        }
                    } else {
                        items(
                            items = filteredTrafficEntries,
                            key = { entry -> "${entry.uid}_${entry.packageName}" },
                        ) { entry ->
                            AppTrafficEntryCard(
                                entry = entry,
                                pm = pm,
                                onToggleBlock = { blocked ->
                                    onToggleBlockApp(entry.packageName, entry.uid, blocked)
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun VpnAppRoutingHeaderCard(
    routingState: VpnAppRoutingUiState,
    snapshot: AppsTrafficSnapshot,
    subTab: AppsSubTab,
    searchQuery: String,
    onSearchQueryChange: (String) -> Unit,
    onSelectSubTab: (AppsSubTab) -> Unit,
    onSetRoutingMode: (VpnAppRoutingMode) -> Unit,
    onResetVpnRouting: () -> Unit,
    onReconnectToApply: () -> Unit,
) {
    val routedCount = routingState.installedApps.count { it.routesThroughDongle }
    val phoneBypassCount = routingState.installedApps.size - routedCount
    val isCustomized = routingState.mode != VpnAppRoutingMode.ALL_APPS ||
        routingState.bypassedPackages.isNotEmpty() ||
        routingState.selectedPackages.isNotEmpty()

    GlassCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("vpn_app_routing_header_card"),
        shape = RoundedCornerShape(18.dp),
        accentBorderColor = MaterialTheme.colorScheme.primary,
        accentBorderAlpha = 0.42f,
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
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    GlassSurface(
                        shape = RoundedCornerShape(12.dp),
                        containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f),
                        borderColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.45f),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.VpnLock,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier
                                .padding(8.dp)
                                .size(22.dp),
                        )
                    }
                    Column {
                        Text(
                            text = stringResource(R.string.title_per_app_vpn_control),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = "$routedCount via Dongle VPN · $phoneBypassCount via Phone network",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                if (isCustomized) {
                    TextButton(
                        onClick = onResetVpnRouting,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("apps_reset_routing_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.RestartAlt,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text("Reset")
                    }
                }
            }

            // Mode selector: All apps vs Selected apps only
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                FilterChip(
                    selected = routingState.mode == VpnAppRoutingMode.ALL_APPS,
                    onClick = { onSetRoutingMode(VpnAppRoutingMode.ALL_APPS) },
                    label = { Text(stringResource(R.string.label_vpn_mode_all_apps)) },
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("vpn_mode_all_apps_chip"),
                )
                FilterChip(
                    selected = routingState.mode == VpnAppRoutingMode.SELECTED_APPS_ONLY,
                    onClick = { onSetRoutingMode(VpnAppRoutingMode.SELECTED_APPS_ONLY) },
                    label = { Text(stringResource(R.string.label_vpn_mode_selected_only)) },
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("vpn_mode_selected_only_chip"),
                )
            }

            Text(
                text = if (routingState.mode == VpnAppRoutingMode.ALL_APPS) {
                    "All apps go through the MT7601U dongle VPN by default. Switch off any app to route it through your phone's mobile data / Wi-Fi instead."
                } else {
                    "Only switched-on apps go through the MT7601U dongle VPN; all other apps use your phone's normal network."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            OutlinedTextField(
                value = searchQuery,
                onValueChange = onSearchQueryChange,
                singleLine = true,
                placeholder = { Text("Search installed apps or packages...") },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Rounded.Search,
                        contentDescription = null,
                    )
                },
                trailingIcon = {
                    if (searchQuery.isNotEmpty()) {
                        IconButton(
                            onClick = { onSearchQueryChange("") },
                            modifier = Modifier.minimumInteractiveComponentSize(),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "Clear search",
                            )
                        }
                    }
                },
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("apps_search_input"),
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FilterChip(
                    selected = subTab == AppsSubTab.VPN_ROUTING,
                    onClick = { onSelectSubTab(AppsSubTab.VPN_ROUTING) },
                    label = { Text("Per-App Routing (${routingState.installedApps.size})") },
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("apps_subtab_routing"),
                )
                FilterChip(
                    selected = subTab == AppsSubTab.LIVE_TRAFFIC,
                    onClick = { onSelectSubTab(AppsSubTab.LIVE_TRAFFIC) },
                    label = { Text("Traffic & Block (${snapshot.entries.size})") },
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("apps_subtab_traffic"),
                )
            }
        }
    }
}

@Composable
private fun InstalledAppRoutingCard(
    app: InstalledAppItem,
    mode: VpnAppRoutingMode,
    liveTraffic: AppTrafficEntry?,
    pm: PackageManager,
    onToggleRouteThroughDongle: (Boolean) -> Unit,
) {
    val iconBitmap: ImageBitmap? = remember(app.packageName) {
        runCatching {
            pm.getApplicationIcon(app.packageName).toBitmap(width = 96, height = 96).asImageBitmap()
        }.getOrNull()
    }

    val accentColor = if (app.routesThroughDongle) {
        MaterialTheme.colorScheme.tertiary
    } else {
        MaterialTheme.colorScheme.secondary
    }

    GlassCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("installed_app_routing_card_${app.packageName}"),
        shape = RoundedCornerShape(16.dp),
        accentBorderColor = accentColor,
        accentBorderAlpha = if (app.routesThroughDongle) 0.42f else 0.28f,
        containerColor = if (app.routesThroughDongle) {
            GlassCardFill.copy(alpha = 0.68f)
        } else {
            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.34f)
        },
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (iconBitmap != null) {
                    Image(
                        bitmap = iconBitmap,
                        contentDescription = app.appName,
                        modifier = Modifier
                            .size(42.dp)
                            .clip(RoundedCornerShape(10.dp)),
                    )
                } else {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        modifier = Modifier.size(42.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Rounded.Android,
                                contentDescription = app.appName,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(24.dp),
                            )
                        }
                    }
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = app.appName,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (app.isSelfApp) {
                            Surface(
                                shape = RoundedCornerShape(999.dp),
                                color = MaterialTheme.colorScheme.primaryContainer,
                            ) {
                                Text(
                                    text = stringResource(R.string.badge_self_app),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                                )
                            }
                        }
                    }

                    Text(
                        text = app.packageName,
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFontFamily),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = if (app.routesThroughDongle) {
                                MaterialTheme.colorScheme.tertiaryContainer
                            } else {
                                MaterialTheme.colorScheme.secondaryContainer
                            },
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    imageVector = if (app.routesThroughDongle) {
                                        Icons.Rounded.VpnLock
                                    } else {
                                        Icons.Rounded.PhoneAndroid
                                    },
                                    contentDescription = null,
                                    tint = if (app.routesThroughDongle) {
                                        MaterialTheme.colorScheme.onTertiaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSecondaryContainer
                                    },
                                    modifier = Modifier.size(12.dp),
                                )
                                Text(
                                    text = if (app.routesThroughDongle) "Dongle VPN" else "Phone network",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Medium,
                                    color = if (app.routesThroughDongle) {
                                        MaterialTheme.colorScheme.onTertiaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSecondaryContainer
                                    },
                                )
                            }
                        }

                        if (liveTraffic != null && (liveTraffic.txBytes > 0L || liveTraffic.rxBytes > 0L)) {
                            Text(
                                text = "↓ ${AppsTrafficFormatters.formatBytes(liveTraffic.rxBytes)} · ↑ ${AppsTrafficFormatters.formatBytes(liveTraffic.txBytes)}",
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFontFamily),
                                color = MaterialTheme.colorScheme.primary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }

                Switch(
                    checked = app.routesThroughDongle,
                    onCheckedChange = { checked ->
                        if (!app.isSelfApp) {
                            onToggleRouteThroughDongle(checked)
                        }
                    },
                    enabled = !app.isSelfApp,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("vpn_route_switch_${app.packageName}"),
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AppsTrafficHeaderCard(
    snapshot: AppsTrafficSnapshot,
    blockedCount: Int,
    onUnblockAll: () -> Unit,
) {
    val totalTx = snapshot.entries.sumOf { it.txBytes }
    val totalRx = snapshot.entries.sumOf { it.rxBytes }

    GlassCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("apps_traffic_header_card"),
        shape = RoundedCornerShape(16.dp),
        accentBorderAlpha = 0.35f,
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
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.primaryContainer,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Security,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier
                                .padding(8.dp)
                                .size(22.dp),
                        )
                    }
                    Column {
                        Text(
                            text = stringResource(R.string.title_apps_traffic),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = if (snapshot.vpnActive) {
                                "${snapshot.entries.size} app(s) · Up ${AppsTrafficFormatters.formatBytes(totalTx)} · Down ${AppsTrafficFormatters.formatBytes(totalRx)}"
                            } else {
                                "VPN idle · $blockedCount blocked app(s) persisted"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                FilledTonalButton(
                    onClick = onUnblockAll,
                    enabled = blockedCount > 0,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("apps_unblock_all_button"),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.LockOpen,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.action_unblock_all))
                }
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = if (snapshot.vpnActive) {
                        MaterialTheme.colorScheme.tertiaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant
                    },
                ) {
                    Text(
                        text = if (snapshot.vpnActive) "VPN Active · 1 Hz live" else "VPN Idle",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (snapshot.vpnActive) {
                            MaterialTheme.colorScheme.onTertiaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                    )
                }

                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = if (blockedCount > 0) {
                        MaterialTheme.colorScheme.errorContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant
                    },
                ) {
                    Text(
                        text = "Blocked: $blockedCount · Drops: ${snapshot.totalBlockedDrops}",
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontFamily = JetBrainsMonoFontFamily,
                        ),
                        color = if (blockedCount > 0) {
                            MaterialTheme.colorScheme.onErrorContainer
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                    )
                }
            }

            if (!snapshot.uidLookupSupported) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer,
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.WarningAmber,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = "Per-app UID attribution requires Android 10 (API 29) or higher.",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AppsTrafficEmptyCard() {
    GlassCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("apps_traffic_empty_card"),
        shape = RoundedCornerShape(16.dp),
        accentBorderAlpha = 0.28f,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceVariant,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Security,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .padding(14.dp)
                        .size(28.dp),
                )
            }
            Text(
                text = stringResource(R.string.empty_apps_traffic_title),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = stringResource(R.string.empty_apps_traffic_body),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AppTrafficEntryCard(
    entry: AppTrafficEntry,
    pm: PackageManager,
    onToggleBlock: (Boolean) -> Unit,
) {
    val iconBitmap: ImageBitmap? = remember(entry.packageName, entry.uid) {
        if (entry.packageName.startsWith("uid:") || entry.packageName == "unattributed") {
            null
        } else {
            runCatching {
                pm.getApplicationIcon(entry.packageName).toBitmap(width = 96, height = 96).asImageBitmap()
            }.getOrNull()
        }
    }

    GlassCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("app_traffic_card_${entry.packageName}"),
        shape = RoundedCornerShape(16.dp),
        accentBorderColor = if (entry.isBlocked) {
            MaterialTheme.colorScheme.error
        } else {
            MaterialTheme.colorScheme.outline
        },
        accentBorderAlpha = if (entry.isBlocked) 0.55f else 0.28f,
        containerColor = if (entry.isBlocked) {
            MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.26f)
        } else {
            GlassCardFill.copy(alpha = 0.66f)
        },
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (iconBitmap != null) {
                    Image(
                        bitmap = iconBitmap,
                        contentDescription = entry.appName,
                        modifier = Modifier
                            .size(42.dp)
                            .clip(RoundedCornerShape(10.dp)),
                    )
                } else {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        modifier = Modifier.size(42.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Rounded.Android,
                                contentDescription = entry.appName,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(24.dp),
                            )
                        }
                    }
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = entry.appName,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (entry.isBlocked) {
                            Surface(
                                shape = RoundedCornerShape(999.dp),
                                color = MaterialTheme.colorScheme.errorContainer,
                                modifier = Modifier.testTag("app_blocked_badge_${entry.packageName}"),
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Block,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onErrorContainer,
                                        modifier = Modifier.size(12.dp),
                                    )
                                    Text(
                                        text = stringResource(R.string.badge_blocked),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onErrorContainer,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                }
                            }
                        } else if (entry.isSelfApp) {
                            Surface(
                                shape = RoundedCornerShape(999.dp),
                                color = MaterialTheme.colorScheme.primaryContainer,
                            ) {
                                Text(
                                    text = stringResource(R.string.badge_self_app),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                )
                            }
                        }
                    }
                    Text(
                        text = entry.packageName,
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontFamily = JetBrainsMonoFontFamily,
                        ),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = stringResource(R.string.label_block_app),
                        style = MaterialTheme.typography.labelSmall,
                        color = if (entry.isBlocked) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                    Switch(
                        checked = entry.isBlocked,
                        onCheckedChange = { checked ->
                            if (entry.canBlock && !entry.isSelfApp) {
                                onToggleBlock(checked)
                            }
                        },
                        enabled = entry.canBlock && !entry.isSelfApp,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("app_block_switch_${entry.packageName}"),
                    )
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                    modifier = Modifier.weight(1f),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.ArrowUpward,
                            contentDescription = "Upload",
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(16.dp),
                        )
                        Column {
                            Text(
                                text = "Up ${AppsTrafficFormatters.formatBytes(entry.txBytes)}",
                                style = MaterialTheme.typography.labelMedium.copy(
                                    fontFamily = JetBrainsMonoFontFamily,
                                ),
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = AppsTrafficFormatters.formatSpeed(entry.txBytesPerSec),
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontFamily = JetBrainsMonoFontFamily,
                                ),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                    modifier = Modifier.weight(1f),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.ArrowDownward,
                            contentDescription = "Download",
                            tint = MaterialTheme.colorScheme.tertiary,
                            modifier = Modifier.size(16.dp),
                        )
                        Column {
                            Text(
                                text = "Down ${AppsTrafficFormatters.formatBytes(entry.rxBytes)}",
                                style = MaterialTheme.typography.labelMedium.copy(
                                    fontFamily = JetBrainsMonoFontFamily,
                                ),
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = AppsTrafficFormatters.formatSpeed(entry.rxBytesPerSec),
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontFamily = JetBrainsMonoFontFamily,
                                ),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            if (entry.topDomains.isNotEmpty() || entry.blockedDrops > 0L) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    entry.topDomains.forEach { domain ->
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Public,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                    modifier = Modifier.size(12.dp),
                                )
                                Text(
                                    text = domain,
                                    style = MaterialTheme.typography.labelSmall.copy(
                                        fontFamily = JetBrainsMonoFontFamily,
                                    ),
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                    if (entry.blockedDrops > 0L) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.6f),
                        ) {
                            Text(
                                text = "${entry.blockedDrops} dropped",
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontFamily = JetBrainsMonoFontFamily,
                                ),
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}
