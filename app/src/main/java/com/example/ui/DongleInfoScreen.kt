package com.example.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Block
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.CloudDone
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.HelpOutline
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Usb
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.ui.theme.FailureDiagnosticsCard
import com.example.ui.theme.GlassCard
import com.example.ui.theme.GlassSurface
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.usb.ChipDriverSupportLevel
import com.example.usb.ChipStage1Result
import com.example.usb.DeviceDriverAssessment
import com.example.usb.DongleChipCatalog
import com.example.usb.DongleHistoryEntry
import com.example.usb.KnownWifiChipEntry
import com.example.usb.OnlineLookupState
import com.example.usb.UsbDeviceSummary
import com.example.usb.UsbSwitcherUiState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun DongleInfoScreen(
    state: UsbSwitcherUiState,
    onRefreshDevices: () -> Unit,
    onRetryOnlineLookup: (String) -> Unit,
    onCopyVidPid: (String) -> Unit,
    onCopyReport: (String, String) -> Unit = { label, _ -> onCopyVidPid(label) },
    onDeleteHistoryItem: (String) -> Unit = {},
    onClearHistory: () -> Unit = {},
    onRequestStage1Probe: (String) -> Unit = {},
    onCopySummaryLogs: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    var showCatalogTable by rememberSaveable { mutableStateOf(false) }

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter,
    ) {
        LazyColumn(
            modifier = Modifier
                .widthIn(max = 860.dp)
                .fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "dongle_info_header") {
                DongleInfoHeaderCard(
                    deviceCount = state.connectedDevices.size,
                    isUsbHostSupported = state.isUsbHostSupported,
                    onRefreshDevices = onRefreshDevices,
                )
            }

            if (state.connectedDevices.isEmpty()) {
                item(key = "dongle_info_empty") {
                    EmptyUsbDeviceCard(onRefreshDevices = onRefreshDevices)
                }
            } else {
                items(
                    items = state.connectedDevices,
                    key = { dev -> "${dev.deviceName}_${dev.vidPidHex()}" },
                ) { device ->
                    val vidPid = device.vidPidHex().uppercase(Locale.US)
                    val builtInChip = DongleChipCatalog.lookupBuiltInChip(device.vendorId, device.productId)
                    val onlineState = if (builtInChip == null) state.onlineUsbLookupById[vidPid] else null
                    val assessment = state.driverAssessmentsByVidPid[vidPid]

                    UsbDongleDetailCard(
                        device = device,
                        builtInChip = builtInChip,
                        onlineState = onlineState,
                        driverAssessment = assessment,
                        onRetryOnlineLookup = { onRetryOnlineLookup(vidPid) },
                        onRequestStage1Probe = { onRequestStage1Probe(vidPid) },
                        onCopySummaryLogs = onCopySummaryLogs,
                        onCopyVidPid = { onCopyVidPid(vidPid) },
                        onCopyReport = { report -> onCopyReport("$vidPid report", report) },
                    )
                }
            }

            item(key = "dongle_history_header") {
                DongleHistoryHeaderCard(
                    historyCount = state.dongleHistory.size,
                    onClearHistory = onClearHistory,
                )
            }

            if (state.dongleHistory.isEmpty()) {
                item(key = "dongle_history_empty") {
                    EmptyDongleHistoryCard()
                }
            } else {
                items(
                    items = state.dongleHistory,
                    key = { entry -> "history_${entry.vidPid}" },
                ) { entry ->
                    val builtInChip = DongleChipCatalog.lookupBuiltInChip(entry.vendorId, entry.productId)
                    val onlineState = if (builtInChip == null) state.onlineUsbLookupById[entry.vidPid.uppercase(Locale.US)] else null
                    val isCurrentlyConnected = state.connectedDevices.any {
                        it.vidPidHex().uppercase(Locale.US) == entry.vidPid.uppercase(Locale.US)
                    }
                    DongleHistoryEntryCard(
                        entry = entry,
                        builtInChip = builtInChip,
                        onlineState = onlineState,
                        isCurrentlyConnected = isCurrentlyConnected,
                        onRetryOnlineLookup = { onRetryOnlineLookup(entry.vidPid) },
                        onCopyReport = { report -> onCopyReport("${entry.vidPid} report", report) },
                        onDeleteEntry = { onDeleteHistoryItem(entry.vidPid) },
                    )
                }
            }

            item(key = "built_in_catalog") {
                BuiltInCatalogReferenceCard(
                    expanded = showCatalogTable,
                    onToggleExpanded = { showCatalogTable = !showCatalogTable },
                )
            }
        }
    }
}

@Composable
private fun DongleInfoHeaderCard(
    deviceCount: Int,
    isUsbHostSupported: Boolean,
    onRefreshDevices: () -> Unit,
) {
    GlassCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("dongle_info_header_card"),
        shape = RoundedCornerShape(16.dp),
        accentBorderAlpha = 0.35f,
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
                            imageVector = Icons.Rounded.Memory,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier
                                .padding(8.dp)
                                .size(22.dp),
                        )
                    }
                    Column {
                        Text(
                            text = stringResource(R.string.title_dongle_info),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = if (deviceCount == 0) {
                                "No USB OTG device detected"
                            } else {
                                "$deviceCount USB device(s) read via UsbManager"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                FilledTonalButton(
                    onClick = onRefreshDevices,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("dongle_info_refresh_button"),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.action_refresh_short))
                }
            }

            if (!isUsbHostSupported) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                ) {
                    Text(
                        text = stringResource(R.string.usb_host_unsupported),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(10.dp),
                    )
                }
            } else {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Info,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = "Read-only inspection. Unsupported chips are identified without opening the device or loading any driver.",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyUsbDeviceCard(
    onRefreshDevices: () -> Unit,
) {
    GlassCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("dongle_info_empty_card"),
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
                    imageVector = Icons.Rounded.Usb,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .padding(14.dp)
                        .size(28.dp),
                )
            }
            Text(
                text = "Plug in any USB Wi-Fi dongle",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = "Connect a dongle via OTG to inspect its VID:PID, descriptors, endpoints, speed, built-in chip match, or linux-usb.org usb.ids entry.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedButton(
                onClick = onRefreshDevices,
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .testTag("dongle_info_scan_empty_button"),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Refresh,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.action_refresh))
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun UsbDongleDetailCard(
    device: UsbDeviceSummary,
    builtInChip: KnownWifiChipEntry?,
    onlineState: OnlineLookupState?,
    driverAssessment: DeviceDriverAssessment?,
    onRetryOnlineLookup: () -> Unit,
    onRequestStage1Probe: () -> Unit,
    onCopySummaryLogs: () -> Unit,
    onCopyVidPid: () -> Unit,
    onCopyReport: (String) -> Unit,
) {
    val vidPid = device.vidPidHex().uppercase(Locale.US)
    var showInterfaceDetails by rememberSaveable(device.deviceName, vidPid) {
        mutableStateOf(false)
    }

    val borderColor = when {
        driverAssessment?.supportLevel == ChipDriverSupportLevel.FULL ||
            builtInChip?.isSupportedByApp == true -> MaterialTheme.colorScheme.tertiary
        driverAssessment?.supportLevel == ChipDriverSupportLevel.STAGE1_STUB ||
            builtInChip != null -> MaterialTheme.colorScheme.secondary
        onlineState is OnlineLookupState.Found -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.outline
    }

    GlassCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("dongle_device_card_$vidPid"),
        shape = RoundedCornerShape(16.dp),
        accentBorderColor = borderColor,
        accentBorderAlpha = 0.6f,
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Top identification header
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top,
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = vidPid,
                        style = MaterialTheme.typography.titleLarge.copy(
                            fontFamily = JetBrainsMonoFontFamily,
                            fontWeight = FontWeight.Bold,
                        ),
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = device.productName?.takeIf { it.isNotBlank() }
                            ?: device.manufacturerName?.takeIf { it.isNotBlank() }
                            ?: "USB Device (${device.deviceName})",
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    driverAssessment?.let { assessment ->
                        val (chipBg, chipFg) = when (assessment.supportLevel) {
                            ChipDriverSupportLevel.FULL -> MaterialTheme.colorScheme.tertiary.copy(alpha = 0.2f) to MaterialTheme.colorScheme.tertiary
                            ChipDriverSupportLevel.STAGE1_STUB -> MaterialTheme.colorScheme.primary.copy(alpha = 0.22f) to MaterialTheme.colorScheme.primary
                            ChipDriverSupportLevel.UNSUPPORTED -> MaterialTheme.colorScheme.secondary.copy(alpha = 0.2f) to MaterialTheme.colorScheme.secondary
                        }
                        StatusPillChip(
                            label = assessment.supportLabel,
                            containerColor = chipBg,
                            contentColor = chipFg,
                        )
                    }
                }

                IconButton(
                    onClick = onCopyVidPid,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("copy_vidpid_icon_$vidPid"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.ContentCopy,
                        contentDescription = stringResource(R.string.action_copy_usb_id),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // Identification outcome section (1: Built-in table -> 2: Online usb.ids -> 3: Unknown chip)
            when {
                builtInChip != null -> {
                    BuiltInChipMatchSection(entry = builtInChip)
                }

                onlineState is OnlineLookupState.Loading -> {
                    OnlineLookupLoadingSection(vidPid = vidPid)
                }

                onlineState is OnlineLookupState.Found -> {
                    OnlineLookupFoundSection(
                        vidPid = vidPid,
                        vendorName = onlineState.match.vendorName,
                        productName = onlineState.match.productName,
                        fromCache = onlineState.match.fromCache,
                        onRetryLookup = onRetryOnlineLookup,
                        onCopyVidPid = onCopyVidPid,
                    )
                }

                else -> {
                    val reason = (onlineState as? OnlineLookupState.NotFoundOrOffline)?.reason
                        ?: "Not present in built-in Wi-Fi chip table"
                    UnknownChipSection(
                        vidPid = vidPid,
                        reason = reason,
                        onCopyVidPid = onCopyVidPid,
                        onRetryOnlineLookup = onRetryOnlineLookup,
                    )
                }
            }

            driverAssessment?.stage1Result?.let { stage1 ->
                Stage1DriverProbeSection(
                    vidPid = vidPid,
                    stage1Result = stage1,
                    onRequestStage1Probe = onRequestStage1Probe,
                    onCopySummaryLogs = onCopySummaryLogs,
                )
            }

            if (builtInChip?.isSupportedByApp != true) {
                val guidance = DongleChipCatalog.buildUnsupportedGuidance(
                    vidPid = vidPid,
                    builtInChip = builtInChip,
                    onlineState = onlineState,
                    productName = device.productName,
                    manufacturerName = device.manufacturerName,
                )
                val endpointsDesc = "${device.totalEndpointCount} endpoint(s) across ${device.interfaces.size} interface(s)"
                WhatYouNeedCard(
                    vidPid = vidPid,
                    guidance = guidance,
                    frameworkSteps = driverAssessment?.unsupportedSteps.orEmpty(),
                    remoteManifestSummary = driverAssessment?.remoteManifestHookSummary,
                    onCopyReport = {
                        val baseReport = DongleChipCatalog.formatGuidanceCopyReport(
                            vidPid = vidPid,
                            manufacturerName = device.manufacturerName,
                            productName = device.productName,
                            deviceClass = device.usbClassDescription(),
                            endpointsSummary = endpointsDesc,
                            usbSpeed = device.usbSpeedDescription(),
                            builtInChip = builtInChip,
                            onlineState = onlineState,
                        )
                        val stage1Extra = when (val s1 = driverAssessment?.stage1Result) {
                            is ChipStage1Result.Success -> buildString {
                                appendLine()
                                appendLine("Stage-1 Driver Probe (${s1.info.driverId}):")
                                appendLine("  Endpoints: ${s1.info.endpointsNote}")
                                appendLine("  Registers: ${s1.info.registerSummary}")
                                s1.info.macAddress?.let { appendLine("  MAC: $it") }
                                appendLine("  Firmware: ${s1.info.firmwareNote}")
                            }
                            is ChipStage1Result.PermissionRequired -> "\nStage-1 Driver Probe: ${s1.note}"
                            is ChipStage1Result.Failure -> "\n${s1.failureReport.formatForCopyReport()}"
                            null -> ""
                        }
                        val hookExtra = driverAssessment?.remoteManifestHookSummary?.let { "\nManifest hook: $it" }.orEmpty()
                        onCopyReport(baseReport + stage1Extra + hookExtra)
                    },
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))

            // Raw UsbManager Descriptor Fields
            Text(
                text = "UsbManager Descriptors",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                DescriptorRow(
                    label = "VID:PID (hex)",
                    value = vidPid,
                    monospaced = true,
                )
                DescriptorRow(
                    label = "Manufacturer",
                    value = device.manufacturerName?.takeIf { it.isNotBlank() } ?: "Not reported",
                )
                DescriptorRow(
                    label = "Product name",
                    value = device.productName?.takeIf { it.isNotBlank() } ?: "Not reported",
                )
                DescriptorRow(
                    label = "Device class",
                    value = device.usbClassDescription(),
                )
                DescriptorRow(
                    label = "Endpoints",
                    value = "${device.totalEndpointCount} endpoint(s) across ${device.interfaces.size} interface(s)",
                )
                DescriptorRow(
                    label = "USB speed",
                    value = device.usbSpeedDescription(),
                )
                DescriptorRow(
                    label = "Device path",
                    value = device.deviceName,
                    monospaced = true,
                )
            }

            if (device.interfaces.isNotEmpty()) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { showInterfaceDetails = !showInterfaceDetails }
                        .testTag("toggle_interfaces_$vidPid"),
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "Interfaces & Endpoints (${device.interfaces.size})",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Medium,
                            )
                            Icon(
                                imageVector = if (showInterfaceDetails) {
                                    Icons.Rounded.ExpandLess
                                } else {
                                    Icons.Rounded.ExpandMore
                                },
                                contentDescription = "Toggle interface details",
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        AnimatedVisibility(visible = showInterfaceDetails) {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                device.interfaces.forEach { intf ->
                                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Text(
                                            text = "Interface #${intf.id} · ${DongleChipCatalog.usbClassName(intf.interfaceClass)} (${intf.tripleHex()})",
                                            style = MaterialTheme.typography.labelSmall.copy(
                                                fontFamily = JetBrainsMonoFontFamily,
                                            ),
                                            color = MaterialTheme.colorScheme.onSurface,
                                        )
                                        if (intf.endpoints.isEmpty()) {
                                            Text(
                                                text = "No endpoints on interface",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        } else {
                                            FlowRow(
                                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                                verticalArrangement = Arrangement.spacedBy(6.dp),
                                            ) {
                                                intf.endpoints.forEach { ep ->
                                                    StatusPillChip(
                                                        label = "${ep.typeLabel()} ${ep.directionLabel()} ${ep.addressHex()} (${ep.maxPacketSize}B)",
                                                        containerColor = MaterialTheme.colorScheme.surface,
                                                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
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
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BuiltInChipMatchSection(entry: KnownWifiChipEntry) {
    val containerColor = if (entry.isSupportedByApp) {
        MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.55f)
    } else {
        MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f)
    }
    val accentColor = if (entry.isSupportedByApp) {
        MaterialTheme.colorScheme.tertiary
    } else {
        MaterialTheme.colorScheme.secondary
    }
    val onContainerColor = if (entry.isSupportedByApp) {
        MaterialTheme.colorScheme.onTertiaryContainer
    } else {
        MaterialTheme.colorScheme.onSecondaryContainer
    }

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = containerColor,
        border = BorderStroke(1.dp, accentColor.copy(alpha = 0.4f)),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("builtin_chip_match_${entry.vidPid}"),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                StatusPillChip(
                    label = if (entry.isSupportedByApp) "Supported" else "Not yet supported",
                    containerColor = accentColor.copy(alpha = 0.2f),
                    contentColor = accentColor,
                    icon = if (entry.isSupportedByApp) Icons.Rounded.CheckCircle else Icons.Rounded.WarningAmber,
                )
                StatusPillChip(
                    label = "Built-in catalog match",
                    containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.7f),
                    contentColor = onContainerColor,
                )
            }

            DescriptorRow(
                label = "Chip name",
                value = entry.chipName,
                valueColor = onContainerColor,
                boldValue = true,
            )
            DescriptorRow(
                label = "Driver family",
                value = entry.driverFamily,
                monospaced = true,
                valueColor = onContainerColor,
            )
            DescriptorRow(
                label = "Firmware file",
                value = entry.requiredFirmware,
                monospaced = true,
                valueColor = onContainerColor,
            )
            if (!entry.note.isNullOrBlank()) {
                Text(
                    text = entry.note,
                    style = MaterialTheme.typography.bodySmall,
                    color = onContainerColor,
                )
            }
            if (!entry.isSupportedByApp) {
                DriverDisabledBanner(text = "Driver loading disabled for unsupported chips.")
            }
        }
    }
}

@Composable
private fun OnlineLookupLoadingSection(vidPid: String) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("online_lookup_loading_$vidPid"),
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CircularProgressIndicator(
                modifier = Modifier.size(18.dp),
                strokeWidth = 2.dp,
            )
            Text(
                text = "Looking up $vidPid on linux-usb.org/usb.ids...",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OnlineLookupFoundSection(
    vidPid: String,
    vendorName: String?,
    productName: String?,
    fromCache: Boolean,
    onRetryLookup: () -> Unit,
    onCopyVidPid: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("online_lookup_found_$vidPid"),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                StatusPillChip(
                    label = "Online info (chip not confirmed)",
                    containerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.18f),
                    contentColor = MaterialTheme.colorScheme.primary,
                    icon = Icons.Rounded.CloudDone,
                )
                StatusPillChip(
                    label = "Not yet supported",
                    containerColor = MaterialTheme.colorScheme.secondary.copy(alpha = 0.18f),
                    contentColor = MaterialTheme.colorScheme.secondary,
                )
                if (fromCache) {
                    StatusPillChip(
                        label = "Cached locally",
                        containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.7f),
                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            DescriptorRow(
                label = "USB vendor",
                value = vendorName ?: "Unknown vendor",
                boldValue = true,
            )
            DescriptorRow(
                label = "USB product",
                value = productName ?: "Not listed for this vendor ID in usb.ids",
            )

            DriverDisabledBanner(text = "Driver loading disabled for unsupported chips.")

            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = onCopyVidPid,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("online_copy_id_$vidPid"),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.ContentCopy,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.action_copy_usb_id))
                }
                OutlinedButton(
                    onClick = onRetryLookup,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("online_refresh_id_$vidPid"),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.action_retry_online_lookup))
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun UnknownChipSection(
    vidPid: String,
    reason: String,
    onCopyVidPid: () -> Unit,
    onRetryOnlineLookup: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.35f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.45f)),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("unknown_chip_section_$vidPid"),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                StatusPillChip(
                    label = "Unknown chip",
                    containerColor = MaterialTheme.colorScheme.error.copy(alpha = 0.18f),
                    contentColor = MaterialTheme.colorScheme.error,
                    icon = Icons.Rounded.HelpOutline,
                )
                StatusPillChip(
                    label = "Not yet supported",
                    containerColor = MaterialTheme.colorScheme.secondary.copy(alpha = 0.18f),
                    contentColor = MaterialTheme.colorScheme.secondary,
                )
            }

            DescriptorRow(
                label = "Full USB ID",
                value = vidPid,
                monospaced = true,
                boldValue = true,
            )
            Text(
                text = reason,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            DriverDisabledBanner(text = "Driver loading disabled for unsupported chips.")

            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilledTonalButton(
                    onClick = onCopyVidPid,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("unknown_copy_id_$vidPid"),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = MaterialTheme.colorScheme.surface,
                    ),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.ContentCopy,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.action_copy_usb_id))
                }
                OutlinedButton(
                    onClick = onRetryOnlineLookup,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("unknown_retry_lookup_$vidPid"),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.action_retry_online_lookup))
                }
            }
        }
    }
}

@Composable
private fun DriverDisabledBanner(text: String) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = Icons.Rounded.Block,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(15.dp),
        )
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun BuiltInCatalogReferenceCard(
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
) {
    GlassCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("built_in_catalog_card"),
        shape = RoundedCornerShape(16.dp),
        accentBorderAlpha = 0.28f,
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onToggleExpanded)
                    .minimumInteractiveComponentSize()
                    .testTag("built_in_catalog_toggle"),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.title_known_chips_table),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "${DongleChipCatalog.chipFamilySummaries.size} built-in chip targets (MT7601U/7610U/7612U, RTL8188FTV/FU/EU/CUS/92CU, RT5370/3070)",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Icon(
                    imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                    contentDescription = "Toggle known chips table",
                )
            }

            AnimatedVisibility(visible = expanded) {
                Column(
                    modifier = Modifier.padding(top = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    DongleChipCatalog.chipFamilySummaries.forEach { chip ->
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = "${chip.chipName} (${chip.vidPid})",
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier.weight(1f),
                                    )
                                    StatusPillChip(
                                        label = if (chip.isSupportedByApp) "Supported" else "Not yet supported",
                                        containerColor = if (chip.isSupportedByApp) {
                                            MaterialTheme.colorScheme.tertiary.copy(alpha = 0.2f)
                                        } else {
                                            MaterialTheme.colorScheme.secondary.copy(alpha = 0.18f)
                                        },
                                        contentColor = if (chip.isSupportedByApp) {
                                            MaterialTheme.colorScheme.tertiary
                                        } else {
                                            MaterialTheme.colorScheme.secondary
                                        },
                                    )
                                }
                                Text(
                                    text = "Driver: ${chip.driverFamily} · Firmware: ${chip.requiredFirmware}",
                                    style = MaterialTheme.typography.labelSmall.copy(
                                        fontFamily = JetBrainsMonoFontFamily,
                                    ),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DescriptorRow(
    label: String,
    value: String,
    monospaced: Boolean = false,
    boldValue: Boolean = false,
    valueColor: Color = MaterialTheme.colorScheme.onSurface,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(120.dp),
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = value,
            style = if (monospaced) {
                MaterialTheme.typography.bodySmall.copy(
                    fontFamily = JetBrainsMonoFontFamily,
                    fontWeight = if (boldValue) FontWeight.SemiBold else FontWeight.Normal,
                )
            } else {
                MaterialTheme.typography.bodySmall.copy(
                    fontWeight = if (boldValue) FontWeight.SemiBold else FontWeight.Normal,
                )
            },
            color = valueColor,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun StatusPillChip(
    label: String,
    containerColor: Color,
    contentColor: Color,
    icon: androidx.compose.ui.graphics.vector.ImageVector? = null,
) {
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = containerColor,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (icon != null) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = contentColor,
                    modifier = Modifier.size(14.dp),
                )
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = contentColor,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

@Composable
private fun Stage1DriverProbeSection(
    vidPid: String,
    stage1Result: ChipStage1Result,
    onRequestStage1Probe: () -> Unit,
    onCopySummaryLogs: () -> Unit,
) {
    when (stage1Result) {
        is ChipStage1Result.Success -> {
            val info = stage1Result.info
            GlassSurface(
                shape = RoundedCornerShape(12.dp),
                containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.36f),
                borderColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.42f),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("stage1_probe_success_$vidPid"),
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = "Stage-1 Hardware Probe (${info.driverId})",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    DescriptorRow(
                        label = "Endpoints check",
                        value = info.endpointsNote,
                        monospaced = true,
                    )
                    DescriptorRow(
                        label = "Registers",
                        value = info.registerSummary,
                        monospaced = true,
                    )
                    info.macAddress?.let { mac ->
                        DescriptorRow(
                            label = "MAC (eFuse)",
                            value = mac,
                            monospaced = true,
                            boldValue = true,
                        )
                    }
                    DescriptorRow(
                        label = "Firmware",
                        value = info.firmwareNote,
                    )
                    Text(
                        text = info.stage1LimitationNote,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        is ChipStage1Result.PermissionRequired -> {
            GlassSurface(
                shape = RoundedCornerShape(12.dp),
                containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.4f),
                borderColor = MaterialTheme.colorScheme.secondary.copy(alpha = 0.45f),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("stage1_probe_perm_$vidPid"),
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = stage1Result.note,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                    FilledTonalButton(
                        onClick = onRequestStage1Probe,
                        modifier = Modifier
                            .fillMaxWidth()
                            .minimumInteractiveComponentSize()
                            .testTag("stage1_request_probe_button_$vidPid"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Usb,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.action_run_stage1_probe))
                    }
                }
            }
        }
        is ChipStage1Result.Failure -> {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                FailureDiagnosticsCard(
                    report = stage1Result.failureReport,
                    onCopySummary = onCopySummaryLogs,
                )
                OutlinedButton(
                    onClick = onRequestStage1Probe,
                    modifier = Modifier
                        .fillMaxWidth()
                        .minimumInteractiveComponentSize()
                        .testTag("stage1_retry_probe_button_$vidPid"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text("Retry Stage-1 Probe")
                }
            }
        }
    }
}

@Composable
private fun WhatYouNeedCard(
    vidPid: String,
    guidance: DongleChipCatalog.UnsupportedChipGuidance,
    frameworkSteps: List<String> = emptyList(),
    remoteManifestSummary: String? = null,
    onCopyReport: () -> Unit,
) {
    GlassSurface(
        shape = RoundedCornerShape(12.dp),
        borderColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("what_you_need_card_$vidPid"),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Build,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(17.dp),
                    )
                    Text(
                        text = stringResource(R.string.title_what_you_need),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                }

                FilledTonalButton(
                    onClick = onCopyReport,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("copy_report_button_$vidPid"),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.ContentCopy,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.action_copy_report))
                }
            }

            GuidanceStepRow(
                step = "1",
                title = "Chip & driver family",
                detail = guidance.chipAndDriverFamily,
            )
            GuidanceStepRow(
                step = "2",
                title = "Firmware file & source",
                detail = guidance.firmwareFileAndSource,
            )
            GuidanceStepRow(
                step = "3",
                title = "Reference Linux driver to port",
                detail = guidance.referenceLinuxDriver,
            )
            GuidanceStepRow(
                step = "4",
                title = "Missing in this app",
                detail = guidance.missingInThisApp,
            )
            if (frameworkSteps.isNotEmpty()) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
                frameworkSteps.forEach { stepLine ->
                    Text(
                        text = stepLine,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (!remoteManifestSummary.isNullOrBlank()) {
                Text(
                    text = remoteManifestSummary,
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFontFamily),
                    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.85f),
                )
            }
        }
    }
}

@Composable
private fun GuidanceStepRow(
    step: String,
    title: String,
    detail: String,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Surface(
            shape = RoundedCornerShape(6.dp),
            color = MaterialTheme.colorScheme.primaryContainer,
        ) {
            Text(
                text = step,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
            )
        }
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun DongleHistoryHeaderCard(
    historyCount: Int,
    onClearHistory: () -> Unit,
) {
    GlassCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("dongle_history_header_card"),
        shape = RoundedCornerShape(16.dp),
        accentBorderAlpha = 0.28f,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f),
            ) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.History,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier
                            .padding(8.dp)
                            .size(20.dp),
                    )
                }
                Column {
                    Text(
                        text = stringResource(R.string.title_dongle_history),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "$historyCount saved dongle(s) (persists after unplugging)",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            if (historyCount > 0) {
                TextButton(
                    onClick = onClearHistory,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("dongle_history_delete_all_button"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.DeleteSweep,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.action_delete_all))
                }
            }
        }
    }
}

@Composable
private fun EmptyDongleHistoryCard() {
    GlassCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("dongle_history_empty_card"),
        shape = RoundedCornerShape(16.dp),
        accentBorderAlpha = 0.22f,
    ) {
        Text(
            text = "No USB dongles saved yet. Any plugged-in dongle is recorded automatically.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(16.dp),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DongleHistoryEntryCard(
    entry: DongleHistoryEntry,
    builtInChip: KnownWifiChipEntry?,
    onlineState: OnlineLookupState?,
    isCurrentlyConnected: Boolean,
    onRetryOnlineLookup: () -> Unit,
    onCopyReport: (String) -> Unit,
    onDeleteEntry: () -> Unit,
) {
    val firstSeenText = formatHistoryTimestamp(entry.firstSeenMs)
    val lastSeenText = formatHistoryTimestamp(entry.lastSeenMs)
    val vidPid = entry.vidPid.uppercase(Locale.US)

    GlassCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("dongle_history_card_$vidPid"),
        shape = RoundedCornerShape(16.dp),
        accentBorderAlpha = 0.28f,
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top,
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = vidPid,
                            style = MaterialTheme.typography.titleMedium.copy(
                                fontFamily = JetBrainsMonoFontFamily,
                                fontWeight = FontWeight.Bold,
                            ),
                            color = MaterialTheme.colorScheme.primary,
                        )
                        StatusPillChip(
                            label = if (isCurrentlyConnected) "Plugged in" else "Unplugged",
                            containerColor = if (isCurrentlyConnected) {
                                MaterialTheme.colorScheme.tertiary.copy(alpha = 0.18f)
                            } else {
                                MaterialTheme.colorScheme.surfaceVariant
                            },
                            contentColor = if (isCurrentlyConnected) {
                                MaterialTheme.colorScheme.tertiary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                        StatusPillChip(
                            label = if (builtInChip?.isSupportedByApp == true) "Supported" else "Not yet supported",
                            containerColor = if (builtInChip?.isSupportedByApp == true) {
                                MaterialTheme.colorScheme.tertiary.copy(alpha = 0.16f)
                            } else {
                                MaterialTheme.colorScheme.secondary.copy(alpha = 0.18f)
                            },
                            contentColor = if (builtInChip?.isSupportedByApp == true) {
                                MaterialTheme.colorScheme.tertiary
                            } else {
                                MaterialTheme.colorScheme.secondary
                            },
                        )
                    }
                    Text(
                        text = builtInChip?.chipName
                            ?: (onlineState as? OnlineLookupState.Found)?.match?.productName
                            ?: entry.productName
                            ?: entry.manufacturerName
                            ?: "USB Device",
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                IconButton(
                    onClick = onDeleteEntry,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("dongle_history_delete_$vidPid"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Delete,
                        contentDescription = stringResource(R.string.action_delete),
                        tint = MaterialTheme.colorScheme.error,
                    )
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                DescriptorRow(
                    label = "Manufacturer",
                    value = entry.manufacturerName ?: "Not reported",
                )
                DescriptorRow(
                    label = "Product",
                    value = entry.productName ?: "Not reported",
                )
                DescriptorRow(
                    label = "Device class",
                    value = entry.deviceClassDescription,
                )
                DescriptorRow(
                    label = "Endpoints",
                    value = entry.endpointsSummary,
                )
                DescriptorRow(
                    label = "USB speed",
                    value = entry.usbSpeedDescription,
                )
                DescriptorRow(
                    label = stringResource(R.string.label_first_seen),
                    value = firstSeenText,
                    monospaced = true,
                )
                DescriptorRow(
                    label = stringResource(R.string.label_last_seen),
                    value = lastSeenText,
                    monospaced = true,
                )
            }

            if (builtInChip == null && onlineState !is OnlineLookupState.Found) {
                OutlinedButton(
                    onClick = onRetryOnlineLookup,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("history_retry_lookup_$vidPid"),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.action_retry_online_lookup))
                }
            }

            if (builtInChip?.isSupportedByApp != true) {
                val guidance = DongleChipCatalog.buildUnsupportedGuidance(
                    vidPid = vidPid,
                    builtInChip = builtInChip,
                    onlineState = onlineState,
                    productName = entry.productName,
                    manufacturerName = entry.manufacturerName,
                )
                WhatYouNeedCard(
                    vidPid = "history_$vidPid",
                    guidance = guidance,
                    onCopyReport = {
                        onCopyReport(
                            DongleChipCatalog.formatGuidanceCopyReport(
                                vidPid = vidPid,
                                manufacturerName = entry.manufacturerName,
                                productName = entry.productName,
                                deviceClass = entry.deviceClassDescription,
                                endpointsSummary = entry.endpointsSummary,
                                usbSpeed = entry.usbSpeedDescription,
                                builtInChip = builtInChip,
                                onlineState = onlineState,
                                firstSeenText = firstSeenText,
                                lastSeenText = lastSeenText,
                            ),
                        )
                    },
                )
            }
        }
    }
}

private fun formatHistoryTimestamp(epochMs: Long): String {
    if (epochMs <= 0L) return "Unknown"
    val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
    return fmt.format(Date(epochMs))
}
