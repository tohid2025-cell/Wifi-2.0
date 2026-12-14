package com.example.ui

import android.app.Activity
import android.net.VpnService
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.VpnKey
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.usb.Mt7601uProtocol
import com.example.usb.SessionConnectionState
import com.example.usb.UsbSwitcherUiState
import com.example.usb.VpnBridgeState

@Composable
fun Mt7601uVpnCard(
    state: UsbSwitcherUiState,
    onStartVpn: () -> Unit,
    onStopVpn: () -> Unit,
) {
    val context = LocalContext.current
    val vpnConsentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) { res ->
        if (res.resultCode == Activity.RESULT_OK) {
            onStartVpn()
        }
    }

    val vSnap = state.vpnSnapshot
    val isVpnActive = vSnap.state != VpnBridgeState.IDLE
    val isSessionConnected = state.sessionSnapshot.state == SessionConnectionState.CONNECTED &&
        !state.sessionSnapshot.leasedIp.isNullOrBlank()
    val result = state.mt7601uVpnResult

    val handleStartVpnClick = {
        val prepareIntent = VpnService.prepare(context)
        if (prepareIntent != null) {
            vpnConsentLauncher.launch(prepareIntent)
        } else {
            onStartVpn()
        }
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("vpn_card"),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(
            width = 1.dp,
            color = when {
                vSnap.state == VpnBridgeState.FAIL_CLOSED || result?.failed == true -> MaterialTheme.colorScheme.error
                vSnap.state == VpnBridgeState.ACTIVE -> MaterialTheme.colorScheme.tertiary
                isVpnActive -> MaterialTheme.colorScheme.primary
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
                        imageVector = Icons.Rounded.VpnKey,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = "Step 17b: Android VPN Bridge",
                        style = MaterialTheme.typography.titleSmall,
                    )
                }

                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = when {
                        vSnap.state == VpnBridgeState.FAIL_CLOSED -> MaterialTheme.colorScheme.errorContainer
                        vSnap.state == VpnBridgeState.ACTIVE -> MaterialTheme.colorScheme.tertiaryContainer
                        isVpnActive -> MaterialTheme.colorScheme.primaryContainer
                        isSessionConnected -> MaterialTheme.colorScheme.tertiaryContainer
                        else -> MaterialTheme.colorScheme.secondaryContainer
                    },
                ) {
                    Text(
                        text = when {
                            isVpnActive -> vSnap.state.name
                            isSessionConnected -> "17a READY"
                            else -> "CONNECT 17a FIRST"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = when {
                            vSnap.state == VpnBridgeState.FAIL_CLOSED -> MaterialTheme.colorScheme.onErrorContainer
                            vSnap.state == VpnBridgeState.ACTIVE -> MaterialTheme.colorScheme.onTertiaryContainer
                            isVpnActive -> MaterialTheme.colorScheme.onPrimaryContainer
                            isSessionConnected -> MaterialTheme.colorScheme.onTertiaryContainer
                            else -> MaterialTheme.colorScheme.onSecondaryContainer
                        },
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
            }

            Text(
                text = "Bridges raw IPv4 packets between Android TUN (MTU 1400, 0.0.0.0/0, no IPv6) and Step 17a dongle link. Fail-closed if 17a drops, 10-min cap, TUN closes first on Stop.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Surface(
                shape = RoundedCornerShape(8.dp),
                color = if (vSnap.state == VpnBridgeState.FAIL_CLOSED) {
                    MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.7f)
                } else {
                    MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("vpn_live_status"),
            ) {
                val liveLine = if (isVpnActive) {
                    "State=${vSnap.state.name} · TUN=${vSnap.tunAddress ?: "?"}/${vSnap.prefixLength ?: "?"} (open=${vSnap.tunOpen}) · up=${vSnap.uptimeSec}s\n" +
                        "TX=${vSnap.txPackets}p/${vSnap.txBytes}B | RX=${vSnap.rxPackets}p/${vSnap.rxBytes}B | ARP cache=${vSnap.arpCacheEntries} (probes=${vSnap.arpRequestsSent})\n" +
                        "Drops: sessDown=${vSnap.txDropSessionDown}, v6tx=${vSnap.txDropIpv6}, v6rx=${vSnap.rxDropIpv6}, amsdu=${vSnap.rxDropAmsdu}, qFull=${vSnap.txDropQueueFull} | Net: ${vSnap.androidVpnCapabilitiesSummary}"
                } else {
                    "Status: IDLE · ${state.vpnStatusNote ?: if (isSessionConnected) "17a Connected — Ready to Start VPN" else "Requires Step 17a CONNECTED"}"
                }
                Text(
                    text = liveLine,
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontFamily = JetBrainsMonoFontFamily,
                    ),
                    color = if (vSnap.state == VpnBridgeState.FAIL_CLOSED) {
                        MaterialTheme.colorScheme.onErrorContainer
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = handleStartVpnClick,
                    enabled = isSessionConnected && !isVpnActive,
                    modifier = Modifier
                        .weight(1f)
                        .minimumInteractiveComponentSize()
                        .testTag("vpn_start_button"),
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (isSessionConnected) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.secondary
                        },
                        contentColor = if (isSessionConnected) {
                            MaterialTheme.colorScheme.onPrimary
                        } else {
                            MaterialTheme.colorScheme.onSecondary
                        },
                    ),
                ) {
                    if (vSnap.state == VpnBridgeState.STARTING) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onPrimary,
                        )
                        Spacer(Modifier.width(8.dp))
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.VpnKey,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                    }
                    Text(
                        text = stringResource(R.string.action_start_vpn),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                OutlinedButton(
                    onClick = onStopVpn,
                    enabled = isVpnActive && vSnap.state != VpnBridgeState.STOPPING,
                    modifier = Modifier
                        .weight(1f)
                        .minimumInteractiveComponentSize()
                        .testTag("vpn_stop_button"),
                    shape = RoundedCornerShape(10.dp),
                ) {
                    if (vSnap.state == VpnBridgeState.STOPPING) {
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
                        text = stringResource(R.string.action_stop_vpn),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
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
                        .testTag("vpn_result_summary"),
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
                                contentDescription = if (isFailed) "Step 17b failed" else "Step 17b completed",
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
                        Text(
                            text = "VPN started=${if (result.vpnStarted) "yes" else "no"} | TUN=${result.tunAddress ?: "N/A"}/${result.prefixLength ?: "?"} MTU=${result.mtu} | vpnUp=${result.vpnUptimeSec}s | sessionUp=${result.sessionUptimeSec}s\n" +
                                "TX=${result.txPackets} pkts (${result.txBytes} B) | RX=${result.rxPackets} pkts (${result.rxBytes} B) | ARP probes=${result.arpRequestsSent}\n" +
                                "TX drops: sessDown=${result.txDropSessionDown}, ipv6=${result.txDropIpv6}, other=${result.txDropOther}, qFull=${result.txDropQueueFull}, arpTimeout=${result.txDropArpTimeout}\n" +
                                "RX drops: amsdu=${result.rxDropAmsdu}, ipv6=${result.rxDropIpv6}, other=${result.rxDropOther}, frameErr=${result.rxDropFrameErrors} | errs: rx=${result.rxErrors}, tx=${result.txErrors}\n" +
                                "Android VPN: connected=${result.androidVpnConnected}, validated=${result.androidVpnValidated} (${result.androidVpnStatus})\n" +
                                "Cleanup: tunClosedFirst=${result.tunClosedFirst}, clean17a=${result.sessionCleanDisconnect}, keysWiped=${result.keysWiped}, MAC_SYS_CTRL=$macCtrlHex verifiedZero=${result.macSysCtrlVerifiedZero} (${result.stopReason})",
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
