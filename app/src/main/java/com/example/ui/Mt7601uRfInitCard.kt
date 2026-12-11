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
import androidx.compose.material.icons.rounded.SettingsInputAntenna
import androidx.compose.material.icons.rounded.WarningAmber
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
import com.example.usb.Mt7601uRfInitializer
import com.example.usb.UsbSwitcherUiState

@Composable
fun Mt7601uRfInitCard(
    state: UsbSwitcherUiState,
    isBusy: Boolean,
    onRunRfInit: () -> Unit,
) {
    val isFwRunning = state.firmwareState.lastComReg0Value == 1
    val rfInitResult = state.mt7601uRfInitResult

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("rf_init_card"),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(
            width = 1.dp,
            color = when {
                rfInitResult != null && rfInitResult.mismatches.isEmpty() ->
                    MaterialTheme.colorScheme.tertiary.copy(alpha = 0.7f)
                rfInitResult != null ->
                    MaterialTheme.colorScheme.secondary.copy(alpha = 0.7f)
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
                        imageVector = Icons.Rounded.SettingsInputAntenna,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = "Step 9: RF Init",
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
                text = "Writes Linux mt7601u initvals_phy.h B0 R12 + rf_central (${Mt7601uRfInitializer.RF_CENTRAL_VALS.size}) + rf_channel (${Mt7601uRfInitializer.RF_CHANNEL_VALS.size}) + rf_vga (${Mt7601uRfInitializer.RF_VGA_VALS.size}) via MT_RF_CSR_CFG 0x0500 (no calibration/channel/RX/TX; MAC_SYS_CTRL stays 0x00000000).",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Button(
                onClick = onRunRfInit,
                enabled = !isBusy,
                modifier = Modifier
                    .fillMaxWidth()
                    .minimumInteractiveComponentSize()
                    .testTag("rf_init_button"),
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
                if (state.isInitializingRf) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary,
                    )
                    Spacer(Modifier.width(8.dp))
                } else {
                    Icon(
                        imageVector = Icons.Rounded.SettingsInputAntenna,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                }
                Text(
                    text = stringResource(R.string.action_rf_init),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            if (!state.rfInitStatusNote.isNullOrBlank()) {
                Text(
                    text = state.rfInitStatusNote,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (rfInitResult != null) {
                val hasMismatches = rfInitResult.mismatches.isNotEmpty()
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("rf_init_summary"),
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(
                                imageVector = if (hasMismatches) {
                                    Icons.Rounded.WarningAmber
                                } else {
                                    Icons.Rounded.CheckCircle
                                },
                                contentDescription = null,
                                tint = if (hasMismatches) {
                                    MaterialTheme.colorScheme.secondary
                                } else {
                                    MaterialTheme.colorScheme.tertiary
                                },
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                text = "${rfInitResult.summaryHeadline} · B0_R12=0x%02X".format(rfInitResult.rfFreqOff),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.tertiary,
                            )
                        }

                        Text(
                            text = "Central=${rfInitResult.centralCount}, Ch=${rfInitResult.channelCount}, VGA=${rfInitResult.vgaCount} · Mismatches=${rfInitResult.mismatches.size}${if (hasMismatches) " (non-fatal)" else ""} · BBP_R0=0x%02X · MAC_SYS_CTRL=${Mt7601uProtocol.formatU32Hex(rfInitResult.macSysCtrlValue)}".format(
                                rfInitResult.bbpVersionByte,
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )

                        if (hasMismatches) {
                            val diffLines = rfInitResult.mismatches.take(6).joinToString("\n") { m ->
                                "[%02d] RF B%d R%d (%s): wrote 0x%02X != read 0x%02X".format(
                                    m.index,
                                    m.bank,
                                    m.rfReg,
                                    m.sourceGroup,
                                    m.writtenValue,
                                    m.readBackValue,
                                )
                            }
                            Text(
                                text = diffLines + if (rfInitResult.mismatches.size > 6) "\n+${rfInitResult.mismatches.size - 6} more in logs" else "",
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontFamily = JetBrainsMonoFontFamily,
                                ),
                                color = MaterialTheme.colorScheme.secondary,
                            )
                        }
                    }
                }
            }
        }
    }
}
