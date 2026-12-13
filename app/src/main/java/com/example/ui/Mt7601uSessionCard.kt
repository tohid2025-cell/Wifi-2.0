package com.example.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.example.R
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.usb.Mt7601uProtocol
import com.example.usb.SessionConnectionState
import com.example.usb.UsbSwitcherUiState
import java.util.Locale

@Composable
fun Mt7601uSessionCard(
    state: UsbSwitcherUiState,
    isOtherUsbBusy: Boolean,
    onConnectSession: () -> Unit,
    onDisconnectSession: () -> Unit,
    onUpdateTargetSsid: (String) -> Unit,
    onUpdateWpa2Passphrase: (String) -> Unit,
    onSetSavePassphraseEncrypted: (Boolean) -> Unit,
) {
    val context = LocalContext.current
    val notifPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) {
        onConnectSession()
    }

    val snap = state.sessionSnapshot
    val isSessionActive = snap.state != SessionConnectionState.IDLE
    val isFwRunning = state.firmwareState.lastComReg0Value == 1
    val result = state.mt7601uSessionResult

    val handleConnectClick = {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            onConnectSession()
        }
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("session_card"),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(
            width = 1.dp,
            color = when {
                state.sessionRestoreFailed || result?.failed == true -> MaterialTheme.colorScheme.error
                snap.state == SessionConnectionState.CONNECTED -> MaterialTheme.colorScheme.tertiary
                isSessionActive -> MaterialTheme.colorScheme.primary
                result != null -> MaterialTheme.colorScheme.tertiary.copy(alpha = 0.7f)
                else -> MaterialTheme.colorScheme.outline.copy(alpha = 0.7f)
            },
        ),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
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
                        imageVector = Icons.Rounded.Wifi,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = "Step 17a: Persistent Session",
                        style = MaterialTheme.typography.titleSmall,
                    )
                }

                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = when {
                        snap.state == SessionConnectionState.CONNECTED -> MaterialTheme.colorScheme.tertiaryContainer
                        isSessionActive -> MaterialTheme.colorScheme.primaryContainer
                        isFwRunning -> MaterialTheme.colorScheme.tertiaryContainer
                        else -> MaterialTheme.colorScheme.secondaryContainer
                    },
                ) {
                    Text(
                        text = when {
                            isSessionActive -> snap.state.name
                            isFwRunning -> "COM_REG0 == 1"
                            else -> "RUN STEP 3 FIRST"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = when {
                            snap.state == SessionConnectionState.CONNECTED -> MaterialTheme.colorScheme.onTertiaryContainer
                            isSessionActive -> MaterialTheme.colorScheme.onPrimaryContainer
                            isFwRunning -> MaterialTheme.colorScheme.onTertiaryContainer
                            else -> MaterialTheme.colorScheme.onSecondaryContainer
                        },
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
            }

            Text(
                text = "Foreground service keeps Wi-Fi session alive (no VpnService yet): OFDM 6-54 Mbps rate control, ARP replies, Group M1/M2 rekey, Null-Data keepalives, DHCP T1 renew, reconnect on drop, 5-min safety cap, full cleanup on Disconnect.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            OutlinedTextField(
                value = state.openAuthAssocTargetSsid,
                onValueChange = onUpdateTargetSsid,
                enabled = !isOtherUsbBusy && !isSessionActive,
                singleLine = true,
                label = { Text(stringResource(R.string.label_target_ssid)) },
                textStyle = MaterialTheme.typography.labelMedium.copy(
                    fontFamily = JetBrainsMonoFontFamily,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("session_target_ssid_input"),
            )

            OutlinedTextField(
                value = state.wpa2Passphrase,
                onValueChange = onUpdateWpa2Passphrase,
                enabled = !isOtherUsbBusy && !isSessionActive,
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Password,
                    autoCorrectEnabled = false,
                ),
                label = { Text(stringResource(R.string.label_wpa2_passphrase)) },
                placeholder = { Text("Enter 8..63 char passphrase") },
                textStyle = MaterialTheme.typography.labelMedium.copy(
                    fontFamily = JetBrainsMonoFontFamily,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("session_passphrase_input"),
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.label_remember_passphrase_keystore),
                        style = MaterialTheme.typography.labelMedium,
                    )
                    Text(
                        text = when {
                            state.savePassphraseEncrypted && state.hasSavedEncryptedPassphrase ->
                                "Saved encrypted via Android Keystore (AES-256-GCM)"
                            state.savePassphraseEncrypted ->
                                "Will encrypt with Android Keystore on entry/Connect"
                            else ->
                                "Memory-only (cleared on app exit)"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.width(8.dp))
                Switch(
                    checked = state.savePassphraseEncrypted,
                    onCheckedChange = onSetSavePassphraseEncrypted,
                    enabled = !isOtherUsbBusy && !isSessionActive,
                    modifier = Modifier.testTag("session_remember_passphrase_switch"),
                )
            }

            Surface(
                shape = RoundedCornerShape(8.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("session_live_status"),
            ) {
                val liveLine = if (isSessionActive) {
                    val ipStr = snap.leasedIp ?: "obtaining..."
                    "State=${snap.state.name} · SSID=${snap.ssid ?: "?"} · IP=$ipStr · ${snap.currentTxRateMbps ?: "?"} Mbps · up=${snap.uptimeSec}s · KA=${snap.keepalivesSent} · Rekey=${snap.groupRekeysHandled} · RX drop/err=${snap.rxDropCount}/${snap.rxErrorCount}"
                } else {
                    "Status: IDLE · ${state.sessionStatusNote ?: "Ready to Connect"}"
                }
                Text(
                    text = liveLine,
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontFamily = JetBrainsMonoFontFamily,
                    ),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = handleConnectClick,
                    enabled = !isOtherUsbBusy && !isSessionActive && state.wpa2Passphrase.length in 8..63,
                    modifier = Modifier
                        .weight(1f)
                        .minimumInteractiveComponentSize()
                        .testTag("session_connect_button"),
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (isFwRunning) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.secondary
                        },
                        contentColor = if (isFwRunning) {
                            MaterialTheme.colorScheme.onPrimary
                        } else {
                            MaterialTheme.colorScheme.onSecondary
                        },
                    ),
                ) {
                    if (snap.state == SessionConnectionState.CONNECTING ||
                        snap.state == SessionConnectionState.RECONNECTING
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onPrimary,
                        )
                        Spacer(Modifier.width(8.dp))
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.Wifi,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                    }
                    Text(
                        text = stringResource(R.string.action_connect_session),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                OutlinedButton(
                    onClick = onDisconnectSession,
                    enabled = isSessionActive && snap.state != SessionConnectionState.DISCONNECTING,
                    modifier = Modifier
                        .weight(1f)
                        .minimumInteractiveComponentSize()
                        .testTag("session_disconnect_button"),
                    shape = RoundedCornerShape(10.dp),
                ) {
                    if (snap.state == SessionConnectionState.DISCONNECTING) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                        )
                        Spacer(Modifier.width(8.dp))
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                    }
                    Text(
                        text = stringResource(R.string.action_disconnect_session),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            if (state.sessionRestoreFailed && !state.sessionStatusNote.isNullOrBlank()) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.error),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("session_restore_error"),
                ) {
                    Row(
                        modifier = Modifier.padding(10.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.ErrorOutline,
                            contentDescription = "MAC restore error",
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = state.sessionStatusNote,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                    }
                }
            }

            if (result != null) {
                val isFailed = result.failed
                val headerAccent = if (isFailed) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.tertiary
                }
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    border = BorderStroke(
                        1.dp,
                        if (isFailed) headerAccent.copy(alpha = 0.6f) else MaterialTheme.colorScheme.outline.copy(alpha = 0.5f),
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("session_result_summary"),
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(
                                imageVector = if (isFailed) Icons.Rounded.ErrorOutline else Icons.Rounded.CheckCircle,
                                contentDescription = if (isFailed) "Step 17a failed" else "Step 17a completed",
                                tint = headerAccent,
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                text = result.summaryHeadline,
                                style = MaterialTheme.typography.labelLarge,
                                color = headerAccent,
                            )
                        }

                        if (!result.failureReason.isNullOrBlank()) {
                            Text(
                                text = "Failure: ${result.failureReason}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }

                        val macCtrlHex = if (result.macSysCtrlFinal == -1) {
                            "N/A"
                        } else {
                            Mt7601uProtocol.formatU32Hex(result.macSysCtrlFinal)
                        }
                        val routerRtt = formatRttsSummary(result.routerPingRttsMs, "none")
                        val pubRtt = formatRttsSummary(
                            result.publicPingRttsMs,
                            result.publicPingNote ?: "no reply",
                        )

                        Text(
                            text = "AP: ${result.targetSsid} | BSSID=${result.apBssid ?: "N/A"} | ch=${result.apChannel ?: "?"} | IP=${result.leasedIp ?: "N/A"} | Router=${result.routerIp ?: "N/A"} (${result.routerMac ?: "N/A"})\n" +
                                "1) Link stayed up 60s: ${if (result.linkStayedUp60s) "yes" else "no"} (${result.uptimeSec}s uptime, total=${result.elapsedMs / 1000L}s, reconnects=${result.reconnectCount}, reason=${result.disconnectedReason})\n" +
                                "2) TX rate: ${result.currentTxRateMbps} Mbps (${result.txRateSummary})\n" +
                                "3) 1000B Router Ping: ${result.routerPingReplies}/${result.routerPingSent} ($routerRtt) | 1000B 8.8.8.8: ${result.publicPingReplies}/${result.publicPingSent} ($pubRtt)\n" +
                                "4) UDP DNS (${result.dnsQueryDomain} -> ${result.dnsServerUsed ?: "none"}): ${result.dnsQueryResult}\n" +
                                "5) Keepalives sent: ${result.keepalivesSent} | ARP replies: ${result.arpRepliesSent} | DHCP renewals: ${result.dhcpRenewalsCompleted}\n" +
                                "6) Group-key rekeys handled: ${result.groupRekeysHandled}\n" +
                                "7) Group-key frames DECRYPT=1 OK: ${result.groupFramesDecryptedOk}\n" +
                                "8) RX total=${result.rxTotalFrames}, drops=${result.rxDropCount}, errors=${result.rxErrorCount} (${result.rxErrorDetails})\n" +
                                "9) MAC_SYS_CTRL=$macCtrlHex verifiedZero=${result.macSysCtrlVerifiedZero} (Release=${result.dhcpReleaseSent}, KeysWiped=${result.keysWiped}, Deauth=${result.deauthSent})",
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontFamily = JetBrainsMonoFontFamily,
                            ),
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
        }
    }
}

private fun formatRttsSummary(rttsMs: List<Double>, fallback: String): String {
    if (rttsMs.isEmpty()) return fallback
    val min = rttsMs.minOrNull() ?: 0.0
    val avg = rttsMs.average()
    val max = rttsMs.maxOrNull() ?: 0.0
    return "min/avg/max=${"%.1f".format(Locale.US, min)}/${"%.1f".format(Locale.US, avg)}/${"%.1f".format(Locale.US, max)}ms"
}
