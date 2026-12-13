package com.example.ui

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
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.usb.Mt7601uProtocol
import com.example.usb.UsbSwitcherUiState

@Composable
fun Mt7601uDhcpCard(
    state: UsbSwitcherUiState,
    isBusy: Boolean,
    onRunDhcpDiscover: () -> Unit,
    onUpdateTargetSsid: (String) -> Unit,
    onUpdateWpa2Passphrase: (String) -> Unit,
) {
    val isFwRunning = state.firmwareState.lastComReg0Value == 1
    val result = state.mt7601uDhcpResult

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("dhcp_discover_card"),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(
            width = 1.dp,
            color = when {
                state.dhcpRestoreFailed || result?.failed == true -> MaterialTheme.colorScheme.error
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
                        text = "Step 16a: DHCP Discover / Offer",
                        style = MaterialTheme.typography.titleSmall,
                    )
                }

                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = if (isFwRunning) {
                        MaterialTheme.colorScheme.tertiaryContainer
                    } else {
                        MaterialTheme.colorScheme.secondaryContainer
                    },
                ) {
                    Text(
                        text = if (isFwRunning) "COM_REG0 == 1" else "RUN STEP 3 FIRST",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (isFwRunning) {
                            MaterialTheme.colorScheme.onTertiaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSecondaryContainer
                        },
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
            }

            Text(
                text = "Reuses Step 15c (M1-M4 + PTK/GTK) -> sends encrypted DHCP DISCOVER (WIV=0, flags=0, max 3, 2000ms wait) -> accepts matching OFFER only (NO DHCP REQUEST, no lease taken) -> wipes keys & restores.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            OutlinedTextField(
                value = state.openAuthAssocTargetSsid,
                onValueChange = onUpdateTargetSsid,
                enabled = !isBusy,
                singleLine = true,
                label = { Text(stringResource(R.string.label_target_ssid)) },
                textStyle = MaterialTheme.typography.labelMedium.copy(
                    fontFamily = JetBrainsMonoFontFamily,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("dhcp_target_ssid_input"),
            )

            OutlinedTextField(
                value = state.wpa2Passphrase,
                onValueChange = onUpdateWpa2Passphrase,
                enabled = !isBusy,
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Password,
                    autoCorrectEnabled = false,
                ),
                label = { Text(stringResource(R.string.label_wpa2_passphrase)) },
                placeholder = { Text("Enter 8..63 char passphrase (memory only)") },
                textStyle = MaterialTheme.typography.labelMedium.copy(
                    fontFamily = JetBrainsMonoFontFamily,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("dhcp_passphrase_input"),
            )

            Button(
                onClick = onRunDhcpDiscover,
                enabled = !isBusy && state.wpa2Passphrase.isNotEmpty(),
                modifier = Modifier
                    .fillMaxWidth()
                    .minimumInteractiveComponentSize()
                    .testTag("dhcp_discover_button"),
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
                if (state.isRunningDhcpDiscover) {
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
                    text = stringResource(R.string.action_dhcp_discover),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            if (state.dhcpRestoreFailed && !state.dhcpStatusNote.isNullOrBlank()) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.error),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("dhcp_restore_error"),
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
                            text = state.dhcpStatusNote,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                    }
                }
            } else if (!state.dhcpStatusNote.isNullOrBlank()) {
                Text(
                    text = state.dhcpStatusNote,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (result?.failed == true) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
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
                        .testTag("dhcp_summary"),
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
                                contentDescription = if (isFailed) "Step 16a failed" else "Step 16a completed",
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

                        val apLine = if (result.apFound) {
                            "AP: ${result.targetSsid} | ${result.apBssid ?: "N/A"} | ch ${result.apChannel ?: "?"} | ${result.apRssiDbm ?: "?"} dBm"
                        } else {
                            "AP: \"${result.targetSsid}\" NOT FOUND"
                        }
                        val macStr = if (result.macSysCtrlFinal == -1) {
                            "N/A"
                        } else {
                            Mt7601uProtocol.formatU32Hex(result.macSysCtrlFinal)
                        }
                        val gtkInfo = if (result.gtkInstalled) {
                            "yes (id=${result.gtkKeyId ?: "?"}, ${result.gtkCipherLabel ?: "?"})"
                        } else {
                            "no"
                        }
                        val leaseStr = result.leaseTimeSec?.let { "${it}s" } ?: "N/A"

                        Text(
                            text = "$apLine\n" +
                                "Auth=${result.authStatusCode ?: "N/A"} · Assoc=${result.assocStatusCode ?: "N/A"} AID=${result.assocAid ?: "N/A"} · M3 MIC=${if (result.m3MicOk) "OK" else "FAIL/N/A"}\n" +
                                "M4=${if (result.m4Sent) "yes" else "no"} (ack=${result.m4Acked}) · PTK=${if (result.ptkInstalled) "yes" else "no"} · GTK=$gtkInfo\n" +
                                "Group M1=${if (result.groupM1Received) "yes" else "no"} · Group M2=${if (result.groupM2Sent) "yes" else "no"}\n" +
                                "Outcome: ${result.outcomeCategory}\n" +
                                "Discover: ${result.discoverSentCount}/${com.example.usb.Mt7601uDhcpClient.MAX_DISCOVER_TRIES} · xid=${result.xidHex}\n" +
                                "Offered IP: ${result.offeredIp ?: "N/A"} · Server ID: ${result.serverId ?: "N/A"}\n" +
                                "Mask: ${result.subnetMask ?: "N/A"} · Router: ${result.routerIp ?: "N/A"}\n" +
                                "DNS: ${result.dnsServers ?: "N/A"} · Lease: $leaseStr\n" +
                                "RX: total=${result.totalRxFrames}, data=${result.dataFrames}, prot=${result.protectedDataFrames}, DECRYPT=${result.decryptCount}, ICVERR=${result.icvErrCount}, MICERR=${result.micErrCount}\n" +
                                "KeysWiped=${result.keysWiped} · Deauth=${result.deauthSent} · MAC_SYS_CTRL=$macStr · ${result.elapsedMs}ms",
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontFamily = JetBrainsMonoFontFamily,
                            ),
                            color = MaterialTheme.colorScheme.onSurface,
                        )

                        if (!result.apFound) {
                            val seenText = if (result.seenAps.isEmpty()) {
                                "Seen APs (0): none"
                            } else {
                                "Seen APs (${result.seenAps.size}):\n" +
                                    result.seenAps.joinToString("\n") { "  ${it.formattedQuotedLine()}" }
                            }
                            Text(
                                text = seenText,
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontFamily = JetBrainsMonoFontFamily,
                                ),
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.testTag("dhcp_seen_aps"),
                            )
                        }

                        val rxFlagsText = if (result.rxFlagLogs.isEmpty()) {
                            "RX flags: none"
                        } else {
                            "RX frames (${result.rxFlagLogs.size}):\n" +
                                result.rxFlagLogs.joinToString("\n") { "  $it" }
                        }
                        Text(
                            text = rxFlagsText,
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontFamily = JetBrainsMonoFontFamily,
                            ),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.testTag("dhcp_rx_flags"),
                        )

                        val txStatText = if (result.txStatEntries.isEmpty()) {
                            "TX_STAT: none"
                        } else {
                            "TX_STAT (${result.txStatEntries.size}): " +
                                result.txStatEntries.joinToString(" | ") { it.formattedShort() }
                        }
                        Text(
                            text = txStatText,
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontFamily = JetBrainsMonoFontFamily,
                            ),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.testTag("dhcp_tx_stat"),
                        )
                    }
                }
            }
        }
    }
}
