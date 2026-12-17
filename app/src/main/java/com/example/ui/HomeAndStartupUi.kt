package com.example.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Usb
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.BuildConfig
import com.example.R
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.usb.ScannedWifiNetwork
import com.example.usb.SessionConnectionState
import com.example.usb.SpeedDebugController
import com.example.usb.SpeedTestRunner
import com.example.usb.StartupInitState
import com.example.usb.StartupInitStep
import com.example.usb.StartupStepStatus
import com.example.usb.UsbSwitcherUiState
import com.example.usb.VpnBridgeState
import java.util.Locale
import kotlinx.coroutines.delay

@Composable
fun StartupInitScreen(
    startupState: StartupInitState,
    onRetry: () -> Unit,
    onContinueToHome: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val bgBrush = Brush.verticalGradient(
        colors = listOf(
            MaterialTheme.colorScheme.background,
            MaterialTheme.colorScheme.surface,
            MaterialTheme.colorScheme.background,
        ),
    )

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(bgBrush)
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .testTag("startup_init_screen"),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 520.dp)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.primaryContainer,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Usb,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .padding(12.dp)
                            .size(28.dp),
                    )
                }
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = stringResource(R.string.app_name),
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onBackground,
                    )
                    Text(
                        text = "${stringResource(R.string.title_startup_init)} · v${BuildConfig.VERSION_NAME}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f))

            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                startupState.steps.forEachIndexed { index, step ->
                    val shouldReveal = index == 0 ||
                        step.status != StartupStepStatus.PENDING ||
                        startupState.steps.getOrNull(index - 1)?.status == StartupStepStatus.DONE ||
                        startupState.steps.getOrNull(index - 1)?.status == StartupStepStatus.ERROR

                    AnimatedVisibility(
                        visible = shouldReveal,
                        enter = slideInVertically(
                            animationSpec = spring(
                                dampingRatio = 0.86f,
                                stiffness = Spring.StiffnessMediumLow,
                            ),
                            initialOffsetY = { fullHeight -> fullHeight / 2 + 40 },
                        ) + fadeIn(),
                    ) {
                        StartupStepCard(step = step)
                    }
                }
            }

            if (startupState.hasError) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Button(
                        onClick = onRetry,
                        modifier = Modifier
                            .weight(1f)
                            .minimumInteractiveComponentSize()
                            .testTag("startup_retry_button"),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(text = stringResource(R.string.action_retry_step))
                    }
                    OutlinedButton(
                        onClick = onContinueToHome,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("startup_continue_button"),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text(text = stringResource(R.string.action_continue_home))
                    }
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    OutlinedButton(
                        onClick = onContinueToHome,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("startup_skip_button"),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text(text = stringResource(R.string.action_continue_home))
                    }
                }
            }
        }
    }
}

@Composable
private fun StartupStepCard(step: StartupInitStep) {
    val borderColor = when (step.status) {
        StartupStepStatus.DONE -> MaterialTheme.colorScheme.tertiary.copy(alpha = 0.65f)
        StartupStepStatus.ERROR -> MaterialTheme.colorScheme.error.copy(alpha = 0.85f)
        StartupStepStatus.RUNNING -> MaterialTheme.colorScheme.primary.copy(alpha = 0.75f)
        StartupStepStatus.PENDING -> MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)
    }
    val containerColor = when (step.status) {
        StartupStepStatus.ERROR -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.35f)
        StartupStepStatus.DONE -> MaterialTheme.colorScheme.surface
        else -> MaterialTheme.colorScheme.surface
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("startup_step_${step.id}"),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = containerColor),
        border = BorderStroke(1.dp, borderColor),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceVariant),
                contentAlignment = Alignment.Center,
            ) {
                when (step.status) {
                    StartupStepStatus.PENDING -> Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.outline),
                    )
                    StartupStepStatus.RUNNING -> CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    StartupStepStatus.DONE -> Icon(
                        imageVector = Icons.Rounded.CheckCircle,
                        contentDescription = "Done",
                        tint = MaterialTheme.colorScheme.tertiary,
                        modifier = Modifier.size(20.dp),
                    )
                    StartupStepStatus.ERROR -> Icon(
                        imageVector = Icons.Rounded.ErrorOutline,
                        contentDescription = "Error",
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = step.title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = step.detail,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (step.status == StartupStepStatus.ERROR) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
        }
    }
}

@Composable
fun HomeScreenContent(
    state: UsbSwitcherUiState,
    isBaseOtherUsbBusy: Boolean,
    onScanWifi: () -> Unit,
    onSelectNetwork: (ScannedWifiNetwork) -> Unit,
    onOpenPasswordPrompt: () -> Unit,
    onDismissPasswordPrompt: () -> Unit,
    onSubmitPasswordPrompt: (String, String, Boolean, Boolean) -> Unit,
    onUpdateTargetSsid: (String) -> Unit,
    onUpdateWpa2Passphrase: (String) -> Unit,
    onSetSavePassphraseEncrypted: (Boolean) -> Unit,
    onQuickConnectAll: () -> Unit,
    onQuickDisconnectAll: () -> Unit,
    onReportQuickConnectFailure: (String) -> Unit,
    onDownloadUpdate: () -> Unit,
    onOpenFastComError: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 680.dp)
                .fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (state.updateState.updateAvailable) {
                UpdateAvailableBanner(
                    updateState = state.updateState,
                    onDownload = onDownloadUpdate,
                )
            }

            if (!state.isUsbHostSupported) {
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = stringResource(R.string.usb_host_unsupported),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }

            Mt7601uQuickConnectCard(
                state = state,
                isOtherUsbBusy = isBaseOtherUsbBusy,
                onScanWifi = onScanWifi,
                onSelectNetwork = onSelectNetwork,
                onOpenPasswordPrompt = onOpenPasswordPrompt,
                onDismissPasswordPrompt = onDismissPasswordPrompt,
                onSubmitPasswordPrompt = onSubmitPasswordPrompt,
                onUpdateTargetSsid = onUpdateTargetSsid,
                onUpdateWpa2Passphrase = onUpdateWpa2Passphrase,
                onSetSavePassphraseEncrypted = onSetSavePassphraseEncrypted,
                onConnectAll = onQuickConnectAll,
                onDisconnectAll = onQuickDisconnectAll,
                onReportFailure = onReportQuickConnectFailure,
            )

            HomeSpeedCard(
                state = state,
                onOpenFastComError = onOpenFastComError,
            )

            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
fun HomeSpeedCard(
    state: UsbSwitcherUiState,
    onOpenFastComError: (String) -> Unit,
) {
    val context = LocalContext.current
    val settings by SpeedDebugController.settings.collectAsStateWithLifecycle()
    val telemetry by SpeedDebugController.telemetry.collectAsStateWithLifecycle()
    val latestSessionState by rememberUpdatedState(state.sessionSnapshot.state)

    LaunchedEffect(Unit) {
        while (true) {
            delay(1000L)
            if (latestSessionState != SessionConnectionState.CONNECTED) {
                SpeedDebugController.tickMbpsWindow()
            }
        }
    }

    val dongleVpnReady = state.sessionSnapshot.state == SessionConnectionState.CONNECTED &&
        state.vpnSnapshot.state == VpnBridgeState.ACTIVE

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("home_speed_card"),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.65f)),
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
                        imageVector = Icons.Rounded.Speed,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp),
                    )
                    Text(
                        text = "Speed",
                        style = MaterialTheme.typography.titleMedium,
                    )
                }
                val linkBadge = if (dongleVpnReady) {
                    "${state.sessionSnapshot.currentPhyMode ?: "Link"} · ${state.sessionSnapshot.currentTxRateMbps ?: 0} Mbps"
                } else {
                    "Disconnected"
                }
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = if (dongleVpnReady) {
                        MaterialTheme.colorScheme.tertiaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant
                    },
                ) {
                    Text(
                        text = linkBadge,
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFontFamily),
                        color = if (dongleVpnReady) {
                            MaterialTheme.colorScheme.onTertiaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
            }

            // Live throughput tiles
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                HomeSpeedTile(
                    label = "Live Download",
                    value = formatHomeMbps(telemetry.rxMbps),
                    sub = "Test: ${formatHomeMbps(telemetry.speedTestDownloadMbps)}",
                    modifier = Modifier.weight(1f),
                )
                HomeSpeedTile(
                    label = "Live Upload",
                    value = formatHomeMbps(telemetry.txMbps),
                    sub = "Test: ${formatHomeMbps(telemetry.speedTestUploadMbps)}",
                    modifier = Modifier.weight(1f),
                )
            }

            Text(
                text = telemetry.speedTestSummary,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = {
                        if (telemetry.speedTestRunning) {
                            SpeedTestRunner.stop()
                        } else {
                            SpeedTestRunner.start(settings.speedTestTargetUrl)
                        }
                    },
                    enabled = dongleVpnReady || telemetry.speedTestRunning,
                    colors = if (telemetry.speedTestRunning) {
                        ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError,
                        )
                    } else {
                        ButtonDefaults.buttonColors()
                    },
                    modifier = Modifier
                        .weight(1f)
                        .minimumInteractiveComponentSize()
                        .testTag("home_speed_test_button"),
                    shape = RoundedCornerShape(10.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                ) {
                    Icon(
                        imageVector = if (telemetry.speedTestRunning) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = stringResource(
                            if (telemetry.speedTestRunning) {
                                R.string.action_stop_speed_test
                            } else {
                                R.string.action_start_speed_test
                            },
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                OutlinedButton(
                    onClick = {
                        runCatching {
                            context.startActivity(
                                Intent(Intent.ACTION_VIEW, Uri.parse(SpeedTestRunner.FAST_COM_URL)),
                            )
                        }.onFailure { err ->
                            onOpenFastComError("Could not open fast.com: ${err.message}")
                        }
                    },
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("open_fast_com_button"),
                    shape = RoundedCornerShape(10.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.action_open_fast_com),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun HomeSpeedTile(
    label: String,
    value: String,
    sub: String,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = value,
                style = MaterialTheme.typography.titleMedium.copy(fontFamily = JetBrainsMonoFontFamily),
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = sub,
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFontFamily),
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private fun formatHomeMbps(value: Double): String =
    String.format(Locale.US, "%.2f Mbps", value)
