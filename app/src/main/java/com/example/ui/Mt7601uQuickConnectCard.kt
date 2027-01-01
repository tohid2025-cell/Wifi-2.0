package com.example.ui

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.SignalWifi4Bar
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.VpnLock
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material.icons.rounded.WifiFind
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.example.R
import com.example.ui.theme.GlassCard
import com.example.ui.theme.GlassCardFill
import com.example.ui.theme.GlassDialog
import com.example.ui.theme.GlassSurface
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.usb.ErrorCategory
import com.example.usb.PlainErrorFormatter
import com.example.usb.QuickConnectStatus
import com.example.usb.ScannedWifiNetwork
import com.example.usb.SessionConnectionState
import com.example.usb.UsbSwitcherUiState
import com.example.usb.VpnBridgeState
import com.example.usb.WifiQrParseResult
import com.example.usb.WifiQrParser
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun Mt7601uQuickConnectCard(
    state: UsbSwitcherUiState,
    isOtherUsbBusy: Boolean,
    onScanWifi: () -> Unit,
    onOneTapReady: () -> Unit = onScanWifi,
    onSelectNetwork: (ScannedWifiNetwork) -> Unit,
    onOpenPasswordPrompt: () -> Unit,
    onDismissPasswordPrompt: () -> Unit,
    onSubmitPasswordPrompt: (ssid: String, passphrase: String, remember: Boolean, autoConnect: Boolean) -> Unit,
    onUpdateTargetSsid: (String) -> Unit,
    onUpdateWpa2Passphrase: (String) -> Unit,
    onSetSavePassphraseEncrypted: (Boolean) -> Unit,
    onConnectAll: () -> Unit,
    onDisconnectAll: () -> Unit,
    onReportFailure: (String) -> Unit,
) {
    val context = LocalContext.current
    var expandedNetworkKey by remember { mutableStateOf<String?>(null) }
    var qrScanNotice by remember { mutableStateOf<String?>(null) }
    var qrPromptDraft by remember { mutableStateOf<Pair<ScannedWifiNetwork, String>?>(null) }

    val openManualFallback: (String) -> Unit = { message ->
        qrScanNotice = message
        onUpdateTargetSsid("")
        onOpenPasswordPrompt()
    }

    val startQrScan: () -> Unit = {
        qrScanNotice = null
        runCatching {
            val options = GmsBarcodeScannerOptions.Builder()
                .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
                .enableAutoZoom()
                .build()
            val scanner = GmsBarcodeScanning.getClient(context, options)
            scanner.startScan()
                .addOnSuccessListener { barcode ->
                    when (val parsed = WifiQrParser.parse(barcode.rawValue)) {
                        is WifiQrParseResult.Valid -> {
                            val net = parsed.network
                            onUpdateTargetSsid(net.ssid)
                            onUpdateWpa2Passphrase(net.password)
                            qrScanNotice = null
                            qrPromptDraft = ScannedWifiNetwork(
                                ssid = net.ssid,
                                bssid = "qr:${net.ssid}",
                                channel = 0,
                                rssiDbm = 0,
                                isSecured = net.isSecured,
                                hasSavedPassword = false,
                            ) to net.password
                        }
                        is WifiQrParseResult.Invalid -> openManualFallback(parsed.reason)
                    }
                }
                .addOnCanceledListener { }
                .addOnFailureListener {
                    openManualFallback(
                        "QR scanner is unavailable on this phone (Google Play Services required). Enter the Wi-Fi details manually.",
                    )
                }
        }.onFailure {
            openManualFallback(
                "QR scanner is unavailable on this phone (Google Play Services required). Enter the Wi-Fi details manually.",
            )
        }
    }

    // Pending action to run right after VPN/notification consent completes
    var pendingDialogSubmission by remember {
        mutableStateOf<Triple<String, String, Boolean>?>(null)
    }

    val vpnConsentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) { res ->
        val pending = pendingDialogSubmission
        pendingDialogSubmission = null
        if (res.resultCode == Activity.RESULT_OK) {
            if (pending != null) {
                onSubmitPasswordPrompt(pending.first, pending.second, pending.third, true)
            } else {
                onConnectAll()
            }
        } else {
            onReportFailure("VPN permission denied by user.")
        }
    }

    val launchWithPermissions = { onReady: () -> Unit ->
        val prepareIntent = VpnService.prepare(context)
        if (prepareIntent != null) {
            vpnConsentLauncher.launch(prepareIntent)
        } else {
            onReady()
        }
    }

    val notifPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) {
        val pending = pendingDialogSubmission
        launchWithPermissions {
            pendingDialogSubmission = null
            if (pending != null) {
                onSubmitPasswordPrompt(pending.first, pending.second, pending.third, true)
            } else {
                onConnectAll()
            }
        }
    }

    val ensurePermissionsAndConnect = { dialogSubmission: Triple<String, String, Boolean>? ->
        pendingDialogSubmission = dialogSubmission
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            launchWithPermissions {
                val pending = pendingDialogSubmission
                pendingDialogSubmission = null
                if (pending != null) {
                    onSubmitPasswordPrompt(pending.first, pending.second, pending.third, true)
                } else {
                    onConnectAll()
                }
            }
        }
    }

    val activeQrDraft = qrPromptDraft
    val promptNet = state.passwordPromptNetwork
    if (activeQrDraft != null) {
        WifiPasswordPromptDialog(
            network = activeQrDraft.first,
            initialPassphrase = activeQrDraft.second,
            initialRemember = state.savePassphraseEncrypted,
            fromQr = true,
            onDismiss = { qrPromptDraft = null },
            onConfirmConnect = { ssid, pass, remember ->
                qrPromptDraft = null
                ensurePermissionsAndConnect(Triple(ssid, pass, remember))
            },
        )
    } else if (promptNet != null) {
        WifiPasswordPromptDialog(
            network = promptNet,
            initialPassphrase = if (state.openAuthAssocTargetSsid.trim() == promptNet.ssid) state.wpa2Passphrase else "",
            initialRemember = state.savePassphraseEncrypted,
            onDismiss = onDismissPasswordPrompt,
            onConfirmConnect = { ssid, pass, remember ->
                ensurePermissionsAndConnect(Triple(ssid, pass, remember))
            },
        )
    }

    val qStatus = state.quickConnectStatus
    val isSessionOrVpnActive = state.sessionSnapshot.state != SessionConnectionState.IDLE ||
        state.vpnSnapshot.state != VpnBridgeState.IDLE
    val isConnectingOrScanning = qStatus is QuickConnectStatus.Scanning ||
        qStatus is QuickConnectStatus.Connecting ||
        state.isQuickScanOrConnectRunning
    val isConnected = qStatus is QuickConnectStatus.Connected

    val borderAccent = when (qStatus) {
        is QuickConnectStatus.Failed -> MaterialTheme.colorScheme.error
        is QuickConnectStatus.Connected -> MaterialTheme.colorScheme.tertiary
        is QuickConnectStatus.Scanning, is QuickConnectStatus.Connecting -> MaterialTheme.colorScheme.primary
        QuickConnectStatus.Idle -> MaterialTheme.colorScheme.primary
    }

    GlassCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("quick_connect_card"),
        accentBorderColor = borderAccent,
        accentBorderAlpha = if (qStatus == QuickConnectStatus.Idle) 0.34f else 0.65f,
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Clean Header: Title on its own line, Hidden network + Scan Wi-Fi buttons on the row below
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Wifi,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp),
                    )
                    Text(
                        text = "Wi-Fi Networks (${state.scannedNetworks.size})",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (state.adapterReadyThisSession) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.8f),
                            modifier = Modifier.testTag("adapter_ready_badge"),
                        ) {
                            Text(
                                text = "Ready",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onTertiaryContainer,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                            )
                        }
                    }
                }

                // Prominent One Tap Ready primary action (Steps 1–11 + automatic Wi-Fi scan)
                Button(
                    onClick = {
                        expandedNetworkKey = null
                        onOneTapReady()
                    },
                    enabled = !isOtherUsbBusy && !isConnectingOrScanning && !isSessionOrVpnActive,
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (state.adapterReadyThisSession) {
                            MaterialTheme.colorScheme.tertiary
                        } else {
                            MaterialTheme.colorScheme.primary
                        },
                        contentColor = if (state.adapterReadyThisSession) {
                            MaterialTheme.colorScheme.onTertiary
                        } else {
                            MaterialTheme.colorScheme.onPrimary
                        },
                    ),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .minimumInteractiveComponentSize()
                        .testTag("one_tap_ready_button"),
                ) {
                    if (isConnectingOrScanning) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onPrimary,
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.Bolt,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    Column(horizontalAlignment = Alignment.Start) {
                        Text(
                            text = stringResource(R.string.action_one_tap_ready),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                        )
                        Text(
                            text = if (state.adapterReadyThisSession) {
                                stringResource(R.string.status_adapter_ready_session)
                            } else {
                                stringResource(R.string.subtitle_one_tap_ready)
                            },
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    TextButton(
                        onClick = {
                            qrScanNotice = null
                            onUpdateTargetSsid("")
                            onOpenPasswordPrompt()
                        },
                        enabled = !isOtherUsbBusy && !isConnectingOrScanning && !isSessionOrVpnActive,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("hidden_network_button"),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Add,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = stringResource(R.string.action_hidden_network),
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                        )
                    }

                    OutlinedButton(
                        onClick = startQrScan,
                        enabled = !isOtherUsbBusy && !isConnectingOrScanning && !isSessionOrVpnActive,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("scan_qr_button"),
                        shape = RoundedCornerShape(10.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.QrCodeScanner,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = stringResource(R.string.action_scan_qr),
                            maxLines = 1,
                        )
                    }

                    OutlinedButton(
                        onClick = {
                            qrScanNotice = null
                            expandedNetworkKey = null
                            onScanWifi()
                        },
                        enabled = !isOtherUsbBusy && !isConnectingOrScanning && !isSessionOrVpnActive,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("quick_scan_button"),
                        shape = RoundedCornerShape(10.dp),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                    ) {
                        if (qStatus is QuickConnectStatus.Scanning) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(15.dp),
                                strokeWidth = 2.dp,
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Rounded.WifiFind,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = stringResource(R.string.action_scan_wifi),
                            maxLines = 1,
                        )
                    }
                }
            }

            if (!qrScanNotice.isNullOrBlank()) {
                GlassSurface(
                    shape = RoundedCornerShape(10.dp),
                    borderColor = Color(0xFFFFC107).copy(alpha = 0.55f),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("qr_scan_notice"),
                ) {
                    Text(
                        text = qrScanNotice!!,
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFFFFC107),
                        modifier = Modifier.padding(10.dp),
                    )
                }
            }

            // Do NOT show duplicate Connected or Connecting banner (connection state is pinned at top of Home)
            if (qStatus !is QuickConnectStatus.Idle &&
                qStatus !is QuickConnectStatus.Connected &&
                qStatus !is QuickConnectStatus.Connecting
            ) {
                QuickConnectStatusBanner(status = qStatus)
            }

            if (state.showRestartScanHint) {
                Text(
                    text = "App restarted, tap Scan Wi-Fi to refresh nearby networks.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.testTag("quick_connect_restart_hint"),
                )
            }

            // Expandable Network List (no always-visible SSID/password boxes)
            if (state.scannedNetworks.isEmpty()) {
                GlassSurface(
                    shape = RoundedCornerShape(12.dp),
                    containerColor = GlassCardFill.copy(alpha = 0.45f),
                    borderColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = if (state.showRestartScanHint) {
                            "App restarted, tap \"Scan Wi-Fi\" to list nearby 2.4 GHz networks."
                        } else {
                            "Tap \"Scan Wi-Fi\" to list nearby 2.4 GHz networks, then tap any network to enter its password and connect."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(14.dp),
                    )
                }
            } else {
                GlassSurface(
                    shape = RoundedCornerShape(14.dp),
                    containerColor = GlassCardFill.copy(alpha = 0.42f),
                    borderColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.30f),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("scanned_networks_list"),
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        state.scannedNetworks.forEachIndexed { idx, net ->
                            val rowKey = net.bssid.ifBlank { net.ssid }
                            val isSelected = (state.selectedNetworkBssid != null && state.selectedNetworkBssid == net.bssid) ||
                                (net.ssid != "<hidden>" && state.openAuthAssocTargetSsid.trim() == net.ssid)
                            val isExpanded = expandedNetworkKey == rowKey
                            val isCurrentlyConnectedRow = isConnected &&
                                (state.sessionSnapshot.ssid == net.ssid || state.openAuthAssocTargetSsid.trim() == net.ssid)

                            ExpandableScannedNetworkRow(
                                network = net,
                                isSelected = isSelected,
                                isExpanded = isExpanded,
                                isConnectedRow = isCurrentlyConnectedRow,
                                enabled = !isOtherUsbBusy && !isConnectingOrScanning && !isSessionOrVpnActive,
                                passphrase = state.wpa2Passphrase,
                                saveCredentials = state.savePassphraseEncrypted,
                                savedCount = state.savedSsids.size,
                                canDisconnect = isCurrentlyConnectedRow &&
                                    state.sessionSnapshot.state != SessionConnectionState.DISCONNECTING &&
                                    state.vpnSnapshot.state != VpnBridgeState.STOPPING,
                                onToggleExpand = {
                                    if (net.ssid == "<hidden>") {
                                        onSelectNetwork(net)
                                        onOpenPasswordPrompt()
                                    } else {
                                        onSelectNetwork(net)
                                        expandedNetworkKey = if (isExpanded) null else rowKey
                                    }
                                },
                                onPassphraseChange = onUpdateWpa2Passphrase,
                                onSaveCredentialsChange = onSetSavePassphraseEncrypted,
                                onConnect = {
                                    if (net.isSecured && state.wpa2Passphrase.length !in 8..63) {
                                        onReportFailure("Password must be 8–63 characters for WPA2 networks.")
                                    } else {
                                        ensurePermissionsAndConnect(null)
                                    }
                                },
                                onDisconnect = onDisconnectAll,
                            )
                            if (idx < state.scannedNetworks.lastIndex) {
                                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.22f))
                            }
                        }
                    }
                }
            }

            if ((isConnected || isSessionOrVpnActive || qStatus is QuickConnectStatus.Connecting) && expandedNetworkKey == null) {
                Button(
                    onClick = onDisconnectAll,
                    enabled = state.sessionSnapshot.state != SessionConnectionState.DISCONNECTING &&
                        state.vpnSnapshot.state != VpnBridgeState.STOPPING,
                    modifier = Modifier
                        .fillMaxWidth()
                        .minimumInteractiveComponentSize()
                        .testTag("quick_disconnect_button"),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(text = stringResource(R.string.action_quick_disconnect))
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ExpandableScannedNetworkRow(
    network: ScannedWifiNetwork,
    isSelected: Boolean,
    isExpanded: Boolean,
    isConnectedRow: Boolean,
    enabled: Boolean,
    passphrase: String,
    saveCredentials: Boolean,
    savedCount: Int,
    canDisconnect: Boolean,
    onToggleExpand: () -> Unit,
    onPassphraseChange: (String) -> Unit,
    onSaveCredentialsChange: (Boolean) -> Unit,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
) {
    var showInlinePassword by remember(network.bssid) { mutableStateOf(false) }

    val signalColor = when {
        network.rssiDbm >= -60 -> MaterialTheme.colorScheme.tertiary
        network.rssiDbm >= -75 -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    val rowBg = when {
        isConnectedRow -> MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.28f)
        isExpanded || isSelected -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.34f)
        else -> Color.Transparent
    }

    Surface(
        color = rowBg,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("network_row_${network.bssid}"),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .minimumInteractiveComponentSize()
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(enabled = enabled || isConnectedRow, onClick = onToggleExpand)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.SignalWifi4Bar,
                    contentDescription = "Signal ${network.rssiDbm} dBm",
                    tint = signalColor,
                    modifier = Modifier.size(20.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = network.ssid,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = if (isSelected || isExpanded) FontWeight.SemiBold else FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        if (isConnectedRow) {
                            Surface(
                                shape = RoundedCornerShape(4.dp),
                                color = MaterialTheme.colorScheme.tertiaryContainer,
                            ) {
                                Text(
                                    text = "Connected",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                                )
                            }
                        } else if (network.hasSavedPassword) {
                            Surface(
                                shape = RoundedCornerShape(4.dp),
                                color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.78f),
                            ) {
                                Text(
                                    text = "Saved",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                                )
                            }
                        }
                    }
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Surface(
                            shape = RoundedCornerShape(4.dp),
                            color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.85f),
                        ) {
                            Text(
                                text = "Ch ${network.channel}",
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFontFamily),
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                            )
                        }
                        Text(
                            text = "${network.rssiDbm} dBm · ${if (network.isSecured) "WPA2 Secured" else "Open"}",
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFontFamily),
                            color = if (network.isSecured) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.tertiary,
                        )
                        Surface(
                            shape = RoundedCornerShape(4.dp),
                            color = if (network.wpsEnabled) {
                                MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.85f)
                            } else {
                                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.72f)
                            },
                            modifier = Modifier.testTag("wps_badge_${network.bssid}"),
                        ) {
                            Text(
                                text = stringResource(
                                    if (network.wpsEnabled) R.string.badge_wps_on else R.string.badge_wps_off,
                                ),
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFontFamily),
                                color = if (network.wpsEnabled) {
                                    MaterialTheme.colorScheme.onTertiaryContainer
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                            )
                        }
                    }
                }

                Icon(
                    imageVector = if (network.isSecured) Icons.Rounded.Lock else Icons.Rounded.LockOpen,
                    contentDescription = if (network.isSecured) "Secured network" else "Open network",
                    tint = if (network.isSecured) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.tertiary
                    },
                    modifier = Modifier.size(17.dp),
                )

                Icon(
                    imageVector = if (isExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                    contentDescription = if (isExpanded) "Collapse network options" else "Expand network options",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp),
                )
            }

            AnimatedVisibility(
                visible = isExpanded,
                enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut(),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, end = 12.dp, bottom = 12.dp)
                        .testTag("expanded_network_panel_${network.bssid}"),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))

                    if (isConnectedRow) {
                        Button(
                            onClick = onDisconnect,
                            enabled = canDisconnect,
                            modifier = Modifier
                                .fillMaxWidth()
                                .minimumInteractiveComponentSize()
                                .testTag("quick_disconnect_button"),
                            shape = RoundedCornerShape(10.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.error,
                                contentColor = MaterialTheme.colorScheme.onError,
                            ),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(text = stringResource(R.string.action_quick_disconnect))
                        }
                    } else {
                        if (network.isSecured) {
                            OutlinedTextField(
                                value = passphrase,
                                onValueChange = onPassphraseChange,
                                enabled = enabled,
                                singleLine = true,
                                visualTransformation = if (showInlinePassword) VisualTransformation.None else PasswordVisualTransformation(),
                                keyboardOptions = KeyboardOptions(
                                    keyboardType = KeyboardType.Password,
                                    autoCorrectEnabled = false,
                                ),
                                label = { Text(stringResource(R.string.label_wpa2_passphrase)) },
                                placeholder = { Text("Enter 8..63 char password") },
                                trailingIcon = {
                                    IconButton(
                                        onClick = { showInlinePassword = !showInlinePassword },
                                        modifier = Modifier.minimumInteractiveComponentSize(),
                                    ) {
                                        Icon(
                                            imageVector = if (showInlinePassword) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                            contentDescription = if (showInlinePassword) "Hide password" else "Show password",
                                        )
                                    }
                                },
                                textStyle = MaterialTheme.typography.labelMedium.copy(
                                    fontFamily = JetBrainsMonoFontFamily,
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("quick_password_input"),
                            )

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = stringResource(R.string.label_save_credentials),
                                        style = MaterialTheme.typography.labelMedium,
                                    )
                                    Text(
                                        text = if (saveCredentials) {
                                            "Encrypted in Android Keystore · $savedCount saved"
                                        } else {
                                            "Session only (not saved)"
                                        },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Spacer(Modifier.width(8.dp))
                                Switch(
                                    checked = saveCredentials,
                                    onCheckedChange = onSaveCredentialsChange,
                                    enabled = enabled,
                                    modifier = Modifier.testTag("quick_save_credentials_switch"),
                                )
                            }
                        } else {
                            Text(
                                text = "Open network — no password required.",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.tertiary,
                            )
                        }

                        Button(
                            onClick = onConnect,
                            enabled = enabled && (!network.isSecured || passphrase.length in 8..63),
                            modifier = Modifier
                                .fillMaxWidth()
                                .minimumInteractiveComponentSize()
                                .testTag("quick_connect_button"),
                            shape = RoundedCornerShape(10.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.VpnLock,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(text = stringResource(R.string.action_quick_connect))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun QuickConnectStatusBanner(status: QuickConnectStatus) {
    val (bgColor, fgColor, label, detail) = when (status) {
        QuickConnectStatus.Idle -> Quad(
            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
            MaterialTheme.colorScheme.onSurfaceVariant,
            "Ready",
            "Tap a Wi-Fi network to connect.",
        )
        is QuickConnectStatus.Scanning -> Quad(
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f),
            MaterialTheme.colorScheme.onPrimaryContainer,
            "Scanning Channels 1–13",
            status.detail,
        )
        is QuickConnectStatus.Connecting -> Quad(
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f),
            MaterialTheme.colorScheme.onPrimaryContainer,
            "Connecting",
            status.detail,
        )
        is QuickConnectStatus.Connected -> Quad(
            MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.72f),
            MaterialTheme.colorScheme.onTertiaryContainer,
            "Connected",
            buildString {
                append("${status.ssid} · IP=${status.leasedIp ?: "obtaining..."}")
                if (status.txRateMbps != null) append(" · ${status.txRateMbps} Mbps")
                if (status.vpnActive) {
                    append(" · VPN Active (TX=${status.txPackets} / RX=${status.rxPackets})")
                } else {
                    append(" · Session Up")
                }
            },
        )
        is QuickConnectStatus.Failed -> Quad(
            MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.72f),
            MaterialTheme.colorScheme.onErrorContainer,
            "Connection Failed",
            PlainErrorFormatter.toPlainMessage(status.reason, ErrorCategory.WIFI),
        )
    }

    GlassSurface(
        shape = RoundedCornerShape(12.dp),
        containerColor = bgColor,
        borderColor = fgColor.copy(alpha = 0.35f),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("quick_connect_status_banner"),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            when (status) {
                is QuickConnectStatus.Scanning, is QuickConnectStatus.Connecting -> CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                    color = fgColor,
                )
                is QuickConnectStatus.Connected -> Icon(
                    imageVector = Icons.Rounded.CheckCircle,
                    contentDescription = "Connected",
                    tint = fgColor,
                    modifier = Modifier.size(18.dp),
                )
                is QuickConnectStatus.Failed -> Icon(
                    imageVector = Icons.Rounded.ErrorOutline,
                    contentDescription = "Failed",
                    tint = fgColor,
                    modifier = Modifier.size(18.dp),
                )
                QuickConnectStatus.Idle -> Icon(
                    imageVector = Icons.Rounded.Wifi,
                    contentDescription = "Ready",
                    tint = fgColor,
                    modifier = Modifier.size(18.dp),
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelLarge,
                    color = fgColor,
                )
                Text(
                    text = detail,
                    style = MaterialTheme.typography.labelSmall,
                    color = fgColor.copy(alpha = 0.9f),
                )
            }
        }
    }
}

@Composable
private fun WifiPasswordPromptDialog(
    network: ScannedWifiNetwork,
    initialPassphrase: String,
    initialRemember: Boolean,
    fromQr: Boolean = false,
    onDismiss: () -> Unit,
    onConfirmConnect: (ssid: String, passphrase: String, remember: Boolean) -> Unit,
) {
    val isHidden = network.ssid == "<hidden>" || network.ssid.isBlank()
    val isOpen = !network.isSecured
    var ssidInput by remember(network.bssid, fromQr) { mutableStateOf(if (isHidden) "" else network.ssid) }
    var passInput by remember(network.bssid, fromQr) { mutableStateOf(initialPassphrase) }
    var rememberChecked by remember(network.bssid, fromQr) { mutableStateOf(initialRemember) }
    var showPass by remember { mutableStateOf(false) }

    val canConnect = ssidInput.trim().isNotEmpty() && (isOpen || passInput.length in 8..63)

    GlassDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("wifi_password_dialog"),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = if (isOpen) Icons.Rounded.LockOpen else Icons.Rounded.Lock,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
            Text(
                text = if (isHidden) "Connect to Hidden Wi-Fi" else network.ssid,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }

        Text(
            text = when {
                fromQr && isOpen -> "Scanned from QR · Open network · Review and tap Connect"
                fromQr -> "Scanned from QR · Secured · Review and tap Connect"
                isHidden -> "Enter exact SSID & WPA2 passphrase"
                isOpen -> "Ch ${network.channel} · ${network.rssiDbm} dBm · Open"
                else -> "Ch ${network.channel} · ${network.rssiDbm} dBm · Secured"
            },
            style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFontFamily),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (isHidden || fromQr) {
            OutlinedTextField(
                value = ssidInput,
                onValueChange = { ssidInput = it },
                singleLine = true,
                label = { Text(stringResource(R.string.label_target_ssid)) },
                modifier = Modifier.fillMaxWidth(),
            )
        }

        if (!isOpen) {
            OutlinedTextField(
                value = passInput,
                onValueChange = { passInput = it },
                singleLine = true,
                label = { Text("Wi-Fi Password") },
                placeholder = { Text("8..63 characters") },
                visualTransformation = if (showPass) VisualTransformation.None else PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Password,
                    autoCorrectEnabled = false,
                ),
                trailingIcon = {
                    IconButton(
                        onClick = { showPass = !showPass },
                        modifier = Modifier.minimumInteractiveComponentSize(),
                    ) {
                        Icon(
                            imageVector = if (showPass) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                            contentDescription = if (showPass) "Hide password" else "Show password",
                        )
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("dialog_password_input"),
            )

            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .minimumInteractiveComponentSize()
                    .clickable { rememberChecked = !rememberChecked },
            ) {
                Checkbox(
                    checked = rememberChecked,
                    onCheckedChange = { rememberChecked = it },
                )
                Text(
                    text = stringResource(R.string.label_save_credentials),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        } else {
            Text(
                text = "Open network — no password required.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.minimumInteractiveComponentSize(),
            ) {
                Text("Cancel")
            }
            Spacer(Modifier.width(8.dp))
            Button(
                onClick = { onConfirmConnect(ssidInput.trim(), passInput, rememberChecked) },
                enabled = canConnect,
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .testTag("dialog_connect_button"),
            ) {
                Text(stringResource(R.string.action_quick_connect))
            }
        }
    }
}

private data class Quad<A, B, C, D>(
    val first: A,
    val second: B,
    val third: C,
    val fourth: D,
)
