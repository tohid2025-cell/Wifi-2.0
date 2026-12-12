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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.WifiTethering
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.usb.Mt7601uProtocol
import com.example.usb.UsbSwitcherUiState

@Composable
fun Mt7601uActiveScanCard(
    state: UsbSwitcherUiState,
    isBusy: Boolean,
    onRunActiveScan: () -> Unit,
) {
    val isFwRunning = state.firmwareState.lastComReg0Value == 1
    val scanResult = state.mt7601uActiveScanResult

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("active_scan_card"),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(
            width = 1.dp,
            color = when {
                state.activeScanRestoreFailed || scanResult?.failed == true -> MaterialTheme.colorScheme.error
                scanResult != null -> MaterialTheme.colorScheme.tertiary.copy(alpha = 0.7f)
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
                        imageVector = Icons.Rounded.WifiTethering,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = "Step 13: Active Scan (1 Probe/Ch)",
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
                text = "Sends 1 wildcard Probe Request per channel (1, 6, 11; 3 frames hard cap) at EEPROM TX power via out_eps[4], listens ~300 ms/ch for Probe Responses (DA == chip MAC, no assoc), and restores MAC_SYS_CTRL=0 & chip off in finally.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Button(
                onClick = onRunActiveScan,
                enabled = !isBusy,
                modifier = Modifier
                    .fillMaxWidth()
                    .minimumInteractiveComponentSize()
                    .testTag("active_scan_button"),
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
                if (state.isRunningActiveScan) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary,
                    )
                    Spacer(Modifier.width(8.dp))
                } else {
                    Icon(
                        imageVector = Icons.Rounded.WifiTethering,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                }
                Text(
                    text = stringResource(R.string.action_active_scan),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            if (state.activeScanRestoreFailed && !state.activeScanStatusNote.isNullOrBlank()) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.error),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("active_scan_restore_error"),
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
                            text = state.activeScanStatusNote,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                    }
                }
            } else if (!state.activeScanStatusNote.isNullOrBlank()) {
                Text(
                    text = state.activeScanStatusNote,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (scanResult?.failed == true) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }

            if (scanResult != null) {
                val isFailed = scanResult.failed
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
                        .testTag("active_scan_summary"),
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
                                contentDescription = null,
                                tint = headerAccent,
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                text = scanResult.summaryHeadline,
                                style = MaterialTheme.typography.labelLarge,
                                color = headerAccent,
                            )
                        }

                        if (!scanResult.failureReason.isNullOrBlank()) {
                            Text(
                                text = "Failure: ${scanResult.failureReason}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }

                        val chStatsLine = if (scanResult.channelStats.isNotEmpty()) {
                            scanResult.channelStats.joinToString(" | ") { stat ->
                                "ch${stat.channel}:${stat.probesSent}tx/${stat.probeResponses}r/${stat.totalFrames}f"
                            }
                        } else {
                            "no channels finished"
                        }
                        val macStr = if (scanResult.macSysCtrlFinal == -1) {
                            "N/A"
                        } else {
                            Mt7601uProtocol.formatU32Hex(scanResult.macSysCtrlFinal)
                        }
                        val epStr = if (scanResult.txEndpointAddress >= 0) {
                            "0x%02X".format(scanResult.txEndpointAddress)
                        } else {
                            "N/A"
                        }
                        Text(
                            text = "Probes=${scanResult.probesSentTotal}/3 · Resp=${scanResult.totalResponses} · $chStatsLine · EP_TX=$epStr · MAC_SYS_CTRL=$macStr",
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontFamily = JetBrainsMonoFontFamily,
                            ),
                            color = MaterialTheme.colorScheme.onSurface,
                        )

                        if (scanResult.responders.isNotEmpty()) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("active_scan_responder_list"),
                                verticalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                scanResult.responders.forEach { resp ->
                                    Text(
                                        text = "• ${resp.formattedLine()}",
                                        style = MaterialTheme.typography.labelSmall.copy(
                                            fontFamily = JetBrainsMonoFontFamily,
                                        ),
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                }
                            }
                        } else if (scanResult.totalFrames > 0 && !scanResult.firstFrameHex64.isNullOrBlank()) {
                            Text(
                                text = "0 Probe Responses (DA==chipMAC) from ${scanResult.totalFrames} frame(s). First 64B:\n${scanResult.firstFrameHex64}",
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontFamily = JetBrainsMonoFontFamily,
                                ),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.testTag("active_scan_hex64"),
                            )
                        }
                    }
                }
            }
        }
    }
}
