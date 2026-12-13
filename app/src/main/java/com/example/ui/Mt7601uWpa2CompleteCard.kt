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
import androidx.compose.material.icons.rounded.Security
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
fun Mt7601uWpa2CompleteCard(
    state: UsbSwitcherUiState,
    isBusy: Boolean,
    onRunWpa2Complete: () -> Unit,
    onUpdateTargetSsid: (String) -> Unit,
    onUpdateWpa2Passphrase: (String) -> Unit,
    onUpdateWpa2RouterIp: (String) -> Unit,
    onUpdateWpa2ClientIp: (String) -> Unit,
) {
    val isFwRunning = state.firmwareState.lastComReg0Value == 1
    val result = state.mt7601uWpa2CompleteResult

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("wpa2_complete_card"),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(
            width = 1.dp,
            color = when {
                state.wpa2CompleteRestoreFailed || result?.failed == true -> MaterialTheme.colorScheme.error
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
                        imageVector = Icons.Rounded.Security,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = "Step 15c: WPA2 Connect + ARP",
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
                text = "Full 4-way M1-M4 (M4 unencrypted + ACK) -> install PTK (WCID 1) & GTK (WCID 126 + SKEY) + read back cipher mode -> ARP requests (SPA = unused client IP -> TPA = Router IP, WIV=0, max 3, 1000ms wait) -> log TX#1 & RX data diagnostics -> wipe keys & restore (chip stays powered).",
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
                    .testTag("wpa2_complete_target_ssid_input"),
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
                    .testTag("wpa2_complete_passphrase_input"),
            )

            OutlinedTextField(
                value = state.wpa2RouterIp,
                onValueChange = onUpdateWpa2RouterIp,
                enabled = !isBusy,
                singleLine = true,
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Ascii,
                    autoCorrectEnabled = false,
                ),
                label = { Text(stringResource(R.string.label_router_ip)) },
                placeholder = { Text("e.g. 192.168.1.1") },
                textStyle = MaterialTheme.typography.labelMedium.copy(
                    fontFamily = JetBrainsMonoFontFamily,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("wpa2_router_ip_input"),
            )

            OutlinedTextField(
                value = state.wpa2ClientIp,
                onValueChange = onUpdateWpa2ClientIp,
                enabled = !isBusy,
                singleLine = true,
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Ascii,
                    autoCorrectEnabled = false,
                ),
                label = { Text(stringResource(R.string.label_client_ip)) },
                placeholder = { Text("Unused IP on AP subnet, e.g. 192.168.1.250") },
                textStyle = MaterialTheme.typography.labelMedium.copy(
                    fontFamily = JetBrainsMonoFontFamily,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("wpa2_client_ip_input"),
            )

            Button(
                onClick = onRunWpa2Complete,
                enabled = !isBusy &&
                    state.wpa2Passphrase.isNotEmpty() &&
                    state.wpa2RouterIp.isNotBlank() &&
                    state.wpa2ClientIp.isNotBlank(),
                modifier = Modifier
                    .fillMaxWidth()
                    .minimumInteractiveComponentSize()
                    .testTag("wpa2_complete_button"),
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
                if (state.isRunningWpa2Complete) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary,
                    )
                    Spacer(Modifier.width(8.dp))
                } else {
                    Icon(
                        imageVector = Icons.Rounded.Security,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                }
                Text(
                    text = stringResource(R.string.action_wpa2_complete),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            if (state.wpa2CompleteRestoreFailed && !state.wpa2CompleteStatusNote.isNullOrBlank()) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.error),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("wpa2_complete_restore_error"),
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
                            text = state.wpa2CompleteStatusNote,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                    }
                }
            } else if (!state.wpa2CompleteStatusNote.isNullOrBlank()) {
                Text(
                    text = state.wpa2CompleteStatusNote,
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
                        .testTag("wpa2_complete_summary"),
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
                                contentDescription = if (isFailed) "Step 15c failed" else "Step 15c passed",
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
                        val authStr = result.authStatusCode?.toString() ?: "N/A"
                        val assocStr = result.assocStatusCode?.toString() ?: "N/A"
                        val aidStr = result.assocAid?.toString() ?: "N/A"
                        val gtkInfo = if (result.gtkInstalled) {
                            "yes (id=${result.gtkKeyId ?: "?"}, ${result.gtkCipherLabel ?: "?"})"
                        } else {
                            "no"
                        }
                        val arpInfo = if (result.arpReplied) {
                            "YES (${result.arpReplyType ?: "DECRYPT=1"}, sent=${result.arpSentCount}/3)"
                        } else {
                            "not proven (sent=${result.arpSentCount}/3)"
                        }

                        val outcomeCategory = result.arpOutcomeCategory.ifBlank {
                            if (result.arpReplied) "decrypted reply OK" else "no RX data frames at all"
                        }
                        val wcidAttrLine = result.wcidAttr1ReadBack ?: "N/A"
                        val skeyModeLine = result.skeyModeReadBack ?: "N/A"

                        Text(
                            text = "$apLine\n" +
                                "Auth=$authStr · Assoc=$assocStr AID=$aidStr · M3 MIC=${if (result.m3MicOk) "OK" else "FAIL/N/A"}\n" +
                                "M4=${if (result.m4Sent) "yes" else "no"} (ack=${result.m4Acked}) · PTK=${if (result.ptkInstalled) "yes" else "no"} · GTK=$gtkInfo\n" +
                                "Key read-back: WCID_ATTR(1)=[$wcidAttrLine] · SKEY_MODE(0)=[$skeyModeLine]\n" +
                                "Group M1=${if (result.groupM1Received) "yes" else "no"} · Group M2=${if (result.groupM2Sent) "yes" else "no"}\n" +
                                "ARP(${result.clientIp} -> ${result.routerIp}): $arpInfo\n" +
                                "Outcome: $outcomeCategory\n" +
                                "RX phase: total=${result.arpPhaseTotalRxFrames}, data=${result.arpPhaseDataFrames}, protected=${result.arpPhaseProtectedDataFrames}\n" +
                                "KeysWiped=${result.keysWiped} · Deauth=${result.deauthSent} · MAC_SYS_CTRL=$macStr · ${result.elapsedMs}ms",
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontFamily = JetBrainsMonoFontFamily,
                            ),
                            color = MaterialTheme.colorScheme.onSurface,
                        )

                        if (!result.firstArpTxDump.isNullOrBlank()) {
                            Text(
                                text = "TX#1: ${result.firstArpTxDump}",
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontFamily = JetBrainsMonoFontFamily,
                                ),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.testTag("wpa2_complete_tx1_dump"),
                            )
                        }

                        if (result.arpDataHeaderHexList.isNotEmpty()) {
                            Text(
                                text = "RX Data HDR24 (${result.arpDataHeaderHexList.size}):\n" +
                                    result.arpDataHeaderHexList.joinToString("\n") { "  $it" },
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontFamily = JetBrainsMonoFontFamily,
                                ),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.testTag("wpa2_complete_rx_data_hdrs"),
                            )
                        }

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
                                modifier = Modifier.testTag("wpa2_complete_seen_aps"),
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
                            modifier = Modifier.testTag("wpa2_complete_rx_flags"),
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
                            modifier = Modifier.testTag("wpa2_complete_tx_stat"),
                        )
                    }
                }
            }
        }
    }
}
