package com.example.ui

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.SignalWifi4Bar
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.VpnLock
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material.icons.rounded.WifiFind
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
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
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.usb.QuickConnectStatus
import com.example.usb.ScannedWifiNetwork
import com.example.usb.SessionConnectionState
import com.example.usb.UsbSwitcherUiState
import com.example.usb.VpnBridgeState

@Composable
fun Mt7601uQuickConnectCard(
    state: UsbSwitcherUiState,
    isOtherUsbBusy: Boolean,
    onScanWifi: () -> Unit,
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
    var showInlinePassword by remember { mutableStateOf(false) }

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

    val promptNet = state.passwordPromptNetwork
    if (promptNet != null) {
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

    val borderColor = when (qStatus) {
        is QuickConnectStatus.Failed -> MaterialTheme.colorScheme.error
        is QuickConnectStatus.Connected -> MaterialTheme.colorScheme.tertiary
        is QuickConnectStatus.Scanning, is QuickConnectStatus.Connecting -> MaterialTheme.colorScheme.primary
        QuickConnectStatus.Idle -> MaterialTheme.colorScheme.outline.copy(alpha = 0.7f)
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("quick_connect_card"),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, borderColor),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Header + Hardware badge
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.VpnLock,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp),
                    )
                    Text(
                        text = stringResource(R.string.title_quick_connect),
                        style = MaterialTheme.typography.titleMedium,
                    )
                }

                val hwChipText = when {
                    state.firmwareState.lastComReg0Value == 1 && state.mt7601uRxdcCalResult != null -> "Adapter Ready"
                    state.targetWifiDevice != null -> "USB Wi-Fi Ready"
                    state.targetMassStorageDevice != null -> "Storage Mode"
                    else -> "No Dongle"
                }
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = when {
                        state.targetWifiDevice != null -> MaterialTheme.colorScheme.tertiaryContainer
                        state.targetMassStorageDevice != null -> MaterialTheme.colorScheme.secondaryContainer
                        else -> MaterialTheme.colorScheme.surfaceVariant
                    },
                ) {
                    Text(
                        text = hwChipText,
                        style = MaterialTheme.typography.labelSmall,
                        color = when {
                            state.targetWifiDevice != null -> MaterialTheme.colorScheme.onTertiaryContainer
                            state.targetMassStorageDevice != null -> MaterialTheme.colorScheme.onSecondaryContainer
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
            }

            // Clear Status Banner (Scanning / Connecting / Connected / Failed / Idle)
            QuickConnectStatusBanner(status = qStatus)

            // Nearby Wi-Fi Networks Header + Scan button
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Wi-Fi Networks (${state.scannedNetworks.size})",
                    style = MaterialTheme.typography.titleSmall,
                )
                OutlinedButton(
                    onClick = onScanWifi,
                    enabled = !isOtherUsbBusy && !isConnectingOrScanning && !isSessionOrVpnActive,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("quick_scan_button"),
                    shape = RoundedCornerShape(10.dp),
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
                    Text(text = stringResource(R.string.action_scan_wifi))
                }
            }

            // Tappable Network List
            if (state.scannedNetworks.isEmpty()) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "No networks scanned yet. Tap \"Scan Wi-Fi\" to discover nearby networks.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            } else {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("scanned_networks_list"),
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        state.scannedNetworks.forEachIndexed { idx, net ->
                            val isSelected = (state.selectedNetworkBssid != null && state.selectedNetworkBssid == net.bssid) ||
                                (net.ssid != "<hidden>" && state.openAuthAssocTargetSsid.trim() == net.ssid)
                            ScannedNetworkRow(
                                network = net,
                                isSelected = isSelected,
                                enabled = !isOtherUsbBusy && !isConnectingOrScanning && !isSessionOrVpnActive,
                                onClick = { onSelectNetwork(net) },
                                onEditPassword = onOpenPasswordPrompt,
                            )
                            if (idx < state.scannedNetworks.lastIndex) {
                                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))
                            }
                        }
                    }
                }
            }

            // Selected SSID & Auto-filled Encrypted Password
            OutlinedTextField(
                value = state.openAuthAssocTargetSsid,
                onValueChange = onUpdateTargetSsid,
                enabled = !isOtherUsbBusy && !isConnectingOrScanning && !isSessionOrVpnActive,
                singleLine = true,
                label = { Text(stringResource(R.string.label_target_ssid)) },
                textStyle = MaterialTheme.typography.labelMedium.copy(
                    fontFamily = JetBrainsMonoFontFamily,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("quick_ssid_input"),
            )

            OutlinedTextField(
                value = state.wpa2Passphrase,
                onValueChange = onUpdateWpa2Passphrase,
                enabled = !isOtherUsbBusy && !isConnectingOrScanning && !isSessionOrVpnActive,
                singleLine = true,
                visualTransformation = if (showInlinePassword) VisualTransformation.None else PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Password,
                    autoCorrectEnabled = false,
                ),
                label = { Text(stringResource(R.string.label_wpa2_passphrase)) },
                placeholder = {
                    Text(
                        if (state.selectedNetworkIsSecured == false) {
                            "Open network — no password required"
                        } else {
                            "Enter 8..63 char password (auto-fills if saved)"
                        },
                    )
                },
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
                        text = if (state.savePassphraseEncrypted) {
                            "Encrypted via Android Keystore · ${state.savedSsids.size} saved network(s)"
                        } else {
                            "Not persisted (memory only)"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.width(8.dp))
                Switch(
                    checked = state.savePassphraseEncrypted,
                    onCheckedChange = onSetSavePassphraseEncrypted,
                    enabled = !isOtherUsbBusy && !isConnectingOrScanning && !isSessionOrVpnActive,
                    modifier = Modifier.testTag("quick_save_credentials_switch"),
                )
            }

            // Single Connect / Disconnect Action Button
            if (isConnected || isSessionOrVpnActive || qStatus is QuickConnectStatus.Connecting) {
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
            } else {
                Button(
                    onClick = {
                        val trimmedSsid = state.openAuthAssocTargetSsid.trim()
                        val matchedNet = state.scannedNetworks.firstOrNull {
                            (state.selectedNetworkBssid != null && it.bssid == state.selectedNetworkBssid) ||
                                it.ssid == trimmedSsid
                        }
                        val isSecured = state.selectedNetworkIsSecured ?: matchedNet?.isSecured ?: true
                        if (trimmedSsid.isNotEmpty() && isSecured && state.wpa2Passphrase.isEmpty()) {
                            onConnectAll() // opens password dialog first
                        } else {
                            ensurePermissionsAndConnect(null)
                        }
                    },
                    enabled = !isOtherUsbBusy && qStatus !is QuickConnectStatus.Scanning,
                    modifier = Modifier
                        .fillMaxWidth()
                        .minimumInteractiveComponentSize()
                        .testTag("quick_connect_button"),
                    shape = RoundedCornerShape(12.dp),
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

@Composable
private fun QuickConnectStatusBanner(status: QuickConnectStatus) {
    val (bgColor, fgColor, label, detail) = when (status) {
        QuickConnectStatus.Idle -> Quad(
            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f),
            MaterialTheme.colorScheme.onSurfaceVariant,
            "Ready",
            "Scan Wi-Fi, tap a network, and tap Connect (Session + VPN).",
        )
        is QuickConnectStatus.Scanning -> Quad(
            MaterialTheme.colorScheme.primaryContainer,
            MaterialTheme.colorScheme.onPrimaryContainer,
            "Scanning",
            status.detail,
        )
        is QuickConnectStatus.Connecting -> Quad(
            MaterialTheme.colorScheme.primaryContainer,
            MaterialTheme.colorScheme.onPrimaryContainer,
            "Connecting",
            status.detail,
        )
        is QuickConnectStatus.Connected -> Quad(
            MaterialTheme.colorScheme.tertiaryContainer,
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
            MaterialTheme.colorScheme.errorContainer,
            MaterialTheme.colorScheme.onErrorContainer,
            "Failed",
            status.reason,
        )
    }

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = bgColor,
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
private fun ScannedNetworkRow(
    network: ScannedWifiNetwork,
    isSelected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    onEditPassword: () -> Unit,
) {
    val signalColor = when {
        network.rssiDbm >= -60 -> MaterialTheme.colorScheme.tertiary
        network.rssiDbm >= -75 -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    Surface(
        color = if (isSelected) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)
        } else {
            MaterialTheme.colorScheme.surface.copy(alpha = 0f)
        },
        modifier = Modifier
            .fillMaxWidth()
            .minimumInteractiveComponentSize()
            .clip(RoundedCornerShape(8.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .testTag("network_row_${network.bssid}"),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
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
                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (network.hasSavedPassword) {
                        Surface(
                            shape = RoundedCornerShape(4.dp),
                            color = MaterialTheme.colorScheme.tertiaryContainer,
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
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Surface(
                        shape = RoundedCornerShape(4.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer,
                    ) {
                        Text(
                            text = "Ch ${network.channel}",
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFontFamily),
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                        )
                    }
                    Text(
                        text = "${network.rssiDbm} dBm · ${if (network.isSecured) "Secured" else "Open · Tap to connect"}",
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFontFamily),
                        color = if (network.isSecured) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.tertiary,
                    )
                }
            }

            if (isSelected && network.isSecured) {
                IconButton(
                    onClick = onEditPassword,
                    enabled = enabled,
                    modifier = Modifier.minimumInteractiveComponentSize(),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Key,
                        contentDescription = "Edit password",
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp),
                    )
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
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@Composable
private fun WifiPasswordPromptDialog(
    network: ScannedWifiNetwork,
    initialPassphrase: String,
    initialRemember: Boolean,
    onDismiss: () -> Unit,
    onConfirmConnect: (ssid: String, passphrase: String, remember: Boolean) -> Unit,
) {
    val isHidden = network.ssid == "<hidden>" || network.ssid.isBlank()
    var ssidInput by remember(network.bssid) { mutableStateOf(if (isHidden) "" else network.ssid) }
    var passInput by remember(network.bssid) { mutableStateOf(initialPassphrase) }
    var rememberChecked by remember(network.bssid) { mutableStateOf(initialRemember) }
    var showPass by remember { mutableStateOf(false) }

    val canConnect = ssidInput.trim().isNotEmpty() && passInput.length in 8..63

    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("wifi_password_dialog"),
        title = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Lock,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = if (isHidden) "Connect to Hidden Wi-Fi" else network.ssid,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "Ch ${network.channel} · ${network.rssiDbm} dBm · Secured",
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFontFamily),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (isHidden) {
                    OutlinedTextField(
                        value = ssidInput,
                        onValueChange = { ssidInput = it },
                        singleLine = true,
                        label = { Text(stringResource(R.string.label_target_ssid)) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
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
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirmConnect(ssidInput.trim(), passInput, rememberChecked) },
                enabled = canConnect,
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .testTag("dialog_connect_button"),
            ) {
                Text(stringResource(R.string.action_quick_connect))
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.minimumInteractiveComponentSize(),
            ) {
                Text("Cancel")
            }
        },
    )
}

private data class Quad<A, B, C, D>(
    val first: A,
    val second: B,
    val third: C,
    val fourth: D,
)
