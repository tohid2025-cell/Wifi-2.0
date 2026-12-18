package com.example.ui

import android.content.Intent
import android.graphics.Paint
import android.graphics.Typeface
import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Lan
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Sensors
import androidx.compose.material.icons.rounded.SignalWifi4Bar
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Usb
import androidx.compose.material.icons.rounded.VpnLock
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material.icons.rounded.WifiOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.BuildConfig
import com.example.R
import com.example.ui.theme.FailureDiagnosticsCard
import com.example.ui.theme.GlassCard
import com.example.ui.theme.GlassCardFill
import com.example.ui.theme.GlassSurface
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.MatrixCodeBg
import com.example.ui.theme.MatrixCodeBright
import com.example.ui.theme.MatrixCodeTail
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.IconButton
import com.example.usb.BringupOverlayState
import com.example.usb.ChipDriverSupportLevel
import com.example.usb.QuickConnectStatus
import com.example.usb.ScannedWifiNetwork
import com.example.usb.SessionConnectionState
import com.example.usb.SpeedDebugController
import com.example.usb.SpeedTestRunner
import com.example.usb.StartupInitState
import com.example.usb.StartupInitStep
import com.example.usb.StartupStepStatus
import com.example.usb.SwitchPhase
import com.example.usb.UsbSwitcherUiState
import com.example.usb.VpnBridgeState
import com.example.usb.sanitizeUsbDescriptorText
import java.util.Locale
import kotlin.random.Random
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

@Composable
fun StartupInitScreen(
    startupState: StartupInitState,
    onRetry: () -> Unit,
    onContinueToHome: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val animationActive = !startupState.completed

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(MatrixCodeBg)
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .testTag("startup_init_screen"),
        contentAlignment = Alignment.Center,
    ) {
        MatrixCodeRainBackground(
            running = animationActive,
            modifier = Modifier.fillMaxSize(),
        )

        Column(
            modifier = Modifier
                .widthIn(max = 520.dp)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            GlassCard(
                shape = RoundedCornerShape(18.dp),
                accentBorderColor = MaterialTheme.colorScheme.tertiary,
                accentBorderAlpha = 0.55f,
                containerColor = GlassCardFill.copy(alpha = 0.78f),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    GlassSurface(
                        shape = RoundedCornerShape(12.dp),
                        containerColor = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.65f),
                        borderColor = MaterialTheme.colorScheme.tertiary.copy(alpha = 0.55f),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Usb,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.tertiary,
                            modifier = Modifier
                                .padding(10.dp)
                                .size(24.dp),
                        )
                    }
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.app_name),
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onBackground,
                        )
                        Text(
                            text = "${stringResource(R.string.title_startup_init)} · v${BuildConfig.VERSION_NAME}",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    OutlinedButton(
                        onClick = onContinueToHome,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("startup_skip_button"),
                        shape = RoundedCornerShape(10.dp),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.action_skip_startup),
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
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
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError,
                        ),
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
            }
        }
    }
}

@Composable
private fun MatrixCodeRainBackground(
    running: Boolean,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val glyphSizePx = remember(density) { with(density) { 14.dp.toPx() } }
    val colSpacingPx = remember(density) { with(density) { 18.dp.toPx() } }
    val paint = remember(glyphSizePx) {
        Paint().apply {
            isAntiAlias = true
            typeface = Typeface.MONOSPACE
            textSize = glyphSizePx
        }
    }
    val charset = remember { "01MT7601UABCDEFXYZ#*%+=-" }
    val brightArgb = MatrixCodeBright.toArgb()
    val tailArgb = MatrixCodeTail.toArgb()
    val columnsRef = remember { mutableListOf<Float>() }
    val speedsRef = remember { mutableListOf<Float>() }
    var tick by remember { mutableIntStateOf(0) }

    LaunchedEffect(running) {
        if (!running) return@LaunchedEffect
        var lastMs = 0L
        while (running && isActive) {
            withFrameMillis { nowMs ->
                val dtSec = if (lastMs == 0L) 0.016f else ((nowMs - lastMs).coerceIn(1L, 64L)) / 1000f
                lastMs = nowMs
                for (i in 0 until columnsRef.size) {
                    columnsRef[i] = columnsRef[i] + speedsRef[i] * dtSec
                }
                tick++
            }
        }
    }

    Canvas(modifier = modifier) {
        drawRect(color = MatrixCodeBg)
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return@Canvas
        val frameSalt = tick
        val colCount = ((w / colSpacingPx).toInt()).coerceIn(8, 72)
        if (columnsRef.size != colCount) {
            columnsRef.clear()
            speedsRef.clear()
            for (c in 0 until colCount) {
                columnsRef += Random.nextFloat() * h
                speedsRef += 140f + Random.nextFloat() * 190f
            }
        }
        val trailLen = 10
        drawIntoCanvas { canvas ->
            val native = canvas.nativeCanvas
            for (c in 0 until colCount) {
                var headY = columnsRef[c]
                if (headY - trailLen * glyphSizePx > h) {
                    headY = -Random.nextFloat() * (h * 0.25f)
                    columnsRef[c] = headY
                }
                val x = c * colSpacingPx + 4f
                for (stepIdx in 0 until trailLen) {
                    val y = headY - stepIdx * glyphSizePx
                    if (y < -glyphSizePx || y > h + glyphSizePx) continue
                    val alpha = if (stepIdx == 0) {
                        220
                    } else {
                        ((1f - stepIdx.toFloat() / trailLen.toFloat()) * 145f).toInt().coerceIn(18, 160)
                    }
                    paint.color = if (stepIdx == 0) brightArgb else tailArgb
                    paint.alpha = alpha
                    val ch = charset[((c * 13 + stepIdx * 7 + (frameSalt / 3)) and 0x7FFFFFFF) % charset.length]
                    native.drawText(ch.toString(), x, y, paint)
                }
            }
        }
    }
}

@Composable
private fun StartupStepCard(step: StartupInitStep) {
    val borderColor = when (step.status) {
        StartupStepStatus.DONE -> MaterialTheme.colorScheme.tertiary
        StartupStepStatus.ERROR -> MaterialTheme.colorScheme.error
        StartupStepStatus.RUNNING -> MaterialTheme.colorScheme.primary
        StartupStepStatus.PENDING -> MaterialTheme.colorScheme.outline
    }
    val containerColor = when (step.status) {
        StartupStepStatus.ERROR -> Color(0xFF33141E).copy(alpha = 0.80f)
        StartupStepStatus.DONE -> GlassCardFill.copy(alpha = 0.78f)
        else -> GlassCardFill.copy(alpha = 0.70f)
    }

    GlassCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("startup_step_${step.id}"),
        shape = RoundedCornerShape(14.dp),
        accentBorderColor = borderColor,
        accentBorderAlpha = if (step.status == StartupStepStatus.PENDING) 0.25f else 0.72f,
        containerColor = containerColor,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(30.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f)),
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
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    StartupStepStatus.DONE -> Icon(
                        imageVector = Icons.Rounded.CheckCircle,
                        contentDescription = "Access granted",
                        tint = MaterialTheme.colorScheme.tertiary,
                        modifier = Modifier.size(18.dp),
                    )
                    StartupStepStatus.ERROR -> Icon(
                        imageVector = Icons.Rounded.ErrorOutline,
                        contentDescription = "Access denied",
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(18.dp),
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
            if (step.status == StartupStepStatus.DONE || step.status == StartupStepStatus.ERROR) {
                val isDone = step.status == StartupStepStatus.DONE
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = if (isDone) {
                        MaterialTheme.colorScheme.tertiaryContainer
                    } else {
                        MaterialTheme.colorScheme.errorContainer
                    },
                    border = BorderStroke(
                        1.dp,
                        if (isDone) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.error,
                    ),
                ) {
                    Text(
                        text = if (isDone) "ACCESS GRANTED" else "ACCESS DENIED",
                        fontFamily = JetBrainsMonoFontFamily,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = if (isDone) {
                            MaterialTheme.colorScheme.tertiary
                        } else {
                            MaterialTheme.colorScheme.error
                        },
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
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
    onCopySummaryLogs: () -> Unit,
    onDismissFailureReport: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 680.dp)
                .fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            if (state.updateState.updateAvailable) {
                UpdateAvailableBanner(
                    updateState = state.updateState,
                    onDownload = onDownloadUpdate,
                )
            }

            if (!state.isUsbHostSupported) {
                GlassSurface(
                    containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.72f),
                    borderColor = MaterialTheme.colorScheme.error.copy(alpha = 0.55f),
                    shape = RoundedCornerShape(14.dp),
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

            HomeConnectedHeroCard(
                state = state,
                onDisconnectAll = onQuickDisconnectAll,
            )

            state.latestFailureReport?.let { report ->
                FailureDiagnosticsCard(
                    report = report,
                    onCopySummary = onCopySummaryLogs,
                    onDismiss = onDismissFailureReport,
                )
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

            Spacer(Modifier.height(6.dp))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HomeConnectedHeroCard(
    state: UsbSwitcherUiState,
    onDisconnectAll: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val snap = state.sessionSnapshot
    val vpn = state.vpnSnapshot
    val qStatus = state.quickConnectStatus
    val telem by SpeedDebugController.telemetry.collectAsStateWithLifecycle()

    val isConnected = snap.state == SessionConnectionState.CONNECTED || qStatus is QuickConnectStatus.Connected
    val isConnecting = snap.state == SessionConnectionState.CONNECTING ||
        snap.state == SessionConnectionState.RECONNECTING ||
        qStatus is QuickConnectStatus.Connecting
    val isFailed = qStatus is QuickConnectStatus.Failed || vpn.state == VpnBridgeState.FAIL_CLOSED

    val accentColor = when {
        isFailed -> MaterialTheme.colorScheme.error
        isConnected -> MaterialTheme.colorScheme.tertiary
        isConnecting -> MaterialTheme.colorScheme.primary
        state.targetWifiDevice != null -> MaterialTheme.colorScheme.primary
        state.targetMassStorageDevice != null -> MaterialTheme.colorScheme.secondary
        else -> MaterialTheme.colorScheme.outline
    }

    val fullSsidName = when {
        !snap.ssid.isNullOrBlank() -> snap.ssid
        qStatus is QuickConnectStatus.Connected -> qStatus.ssid
        state.openAuthAssocTargetSsid.isNotBlank() && isConnecting -> state.openAuthAssocTargetSsid.trim()
        else -> null
    }

    val vpnLabel = when (vpn.state) {
        VpnBridgeState.ACTIVE -> "VPN Active${vpn.tunAddress?.let { " ($it)" }.orEmpty()}"
        VpnBridgeState.STARTING -> "VPN Starting"
        VpnBridgeState.STOPPING -> "VPN Stopping"
        VpnBridgeState.FAIL_CLOSED -> "VPN Fail-Closed"
        VpnBridgeState.IDLE -> if (isConnected) "VPN Off (Session Only)" else "VPN Idle"
    }

    val stage1OnlyChip = state.driverAssessmentsByVidPid.values.firstOrNull {
        it.supportLevel == ChipDriverSupportLevel.STAGE1_STUB
    }

    GlassCard(
        modifier = modifier
            .fillMaxWidth()
            .testTag("home_connected_hero_card"),
        accentBorderColor = accentColor,
        accentBorderAlpha = if (isConnected || isFailed) 0.72f else 0.42f,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                GlassSurface(
                    shape = RoundedCornerShape(14.dp),
                    containerColor = accentColor.copy(alpha = 0.16f),
                    borderColor = accentColor.copy(alpha = 0.45f),
                ) {
                    Icon(
                        imageVector = when {
                            isConnected -> Icons.Rounded.Wifi
                            isConnecting -> Icons.Rounded.Sensors
                            state.targetWifiDevice != null || state.targetMassStorageDevice != null -> Icons.Rounded.Usb
                            else -> Icons.Rounded.WifiOff
                        },
                        contentDescription = null,
                        tint = accentColor,
                        modifier = Modifier
                            .padding(10.dp)
                            .size(24.dp),
                    )
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = when {
                            isConnected -> "CONNECTED VIA USB WI-FI"
                            isConnecting -> "ESTABLISHING USB WI-FI LINK"
                            state.targetWifiDevice != null -> "MT7601U WI-FI ADAPTER READY"
                            state.targetMassStorageDevice != null -> "DONGLE IN STORAGE MODE (148F:2878)"
                            stage1OnlyChip != null -> "${stage1OnlyChip.knownChip?.chipName ?: stage1OnlyChip.vidPid} (STAGE-1)"
                            else -> "NO USB WI-FI DONGLE CONNECTED"
                        },
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFontFamily),
                        fontWeight = FontWeight.Bold,
                        color = accentColor,
                    )

                    // Full connected SSID — NO truncation or ellipsis
                    val isSwitchingMassStorage = state.isQuickScanOrConnectRunning ||
                        state.phase is SwitchPhase.Switching ||
                        state.phase is SwitchPhase.AwaitingReenumeration
                    val safeWifiProduct = sanitizeUsbDescriptorText(state.targetWifiDevice?.productName)
                    val safeMassProduct = sanitizeUsbDescriptorText(state.targetMassStorageDevice?.productName)
                    Text(
                        text = when {
                            fullSsidName != null -> fullSsidName
                            state.targetWifiDevice != null -> safeWifiProduct ?: "MediaTek MT7601U (148F:7601)"
                            state.targetMassStorageDevice != null -> if (isSwitchingMassStorage) {
                                "Switching to Wi-Fi mode..."
                            } else {
                                safeMassProduct ?: "Tap Scan Wi-Fi to switch & scan"
                            }
                            stage1OnlyChip != null -> stage1OnlyChip.knownChip?.chipName ?: stage1OnlyChip.vidPid
                            else -> "Plug in MT7601U dongle via OTG"
                        },
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.testTag("home_hero_ssid_text"),
                    )

                    if (!isConnected && qStatus is QuickConnectStatus.Failed) {
                        Text(
                            text = qStatus.reason,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    } else if (isConnecting) {
                        Text(
                            text = snap.statusText.ifBlank { "Connecting..." },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }

                if (isConnected || isConnecting) {
                    OutlinedButton(
                        onClick = onDisconnectAll,
                        enabled = snap.state != SessionConnectionState.DISCONNECTING &&
                            vpn.state != VpnBridgeState.STOPPING,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("hero_disconnect_button"),
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.65f)),
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = MaterialTheme.colorScheme.error,
                        ),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(text = stringResource(R.string.action_quick_disconnect))
                    }
                }
            }

            if (isConnected || snap.leasedIp != null || snap.apRssiDbm != null) {
                val rssiValue = snap.apRssiDbm?.let { "$it dBm" } ?: "— dBm"
                val channelValue = snap.channel?.let { "Ch $it" } ?: "Ch —"
                val rateMbps = snap.currentTxRateMbps ?: telem.activeRateMbps
                val phyMode = snap.currentPhyMode ?: telem.activePhyLabel
                val linkValue = "$rateMbps Mbps · $phyMode"
                val ipValue = snap.leasedIp ?: vpn.tunAddress ?: "DHCP pending"

                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    HeroMetricPill(
                        icon = Icons.Rounded.SignalWifi4Bar,
                        label = "Signal",
                        value = rssiValue,
                        accent = if ((snap.apRssiDbm ?: -99) >= -70) {
                            MaterialTheme.colorScheme.tertiary
                        } else {
                            MaterialTheme.colorScheme.secondary
                        },
                    )
                    HeroMetricPill(
                        icon = Icons.Rounded.Sensors,
                        label = "Channel",
                        value = channelValue,
                        accent = MaterialTheme.colorScheme.primary,
                    )
                    HeroMetricPill(
                        icon = Icons.Rounded.Speed,
                        label = "Link / PHY",
                        value = linkValue,
                        accent = MaterialTheme.colorScheme.primary,
                    )
                    HeroMetricPill(
                        icon = Icons.Rounded.Lan,
                        label = "IP",
                        value = ipValue,
                        accent = MaterialTheme.colorScheme.onSurface,
                    )
                    HeroMetricPill(
                        icon = Icons.Rounded.VpnLock,
                        label = "VPN",
                        value = vpnLabel,
                        accent = if (vpn.state == VpnBridgeState.ACTIVE) {
                            MaterialTheme.colorScheme.tertiary
                        } else if (vpn.state == VpnBridgeState.FAIL_CLOSED) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.secondary
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun HeroMetricPill(
    icon: ImageVector,
    label: String,
    value: String,
    accent: Color,
) {
    GlassSurface(
        shape = RoundedCornerShape(10.dp),
        containerColor = GlassCardFill.copy(alpha = 0.56f),
        borderColor = accent.copy(alpha = 0.30f),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = accent,
                modifier = Modifier.size(14.dp),
            )
            Column {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = value,
                    style = MaterialTheme.typography.labelMedium.copy(fontFamily = JetBrainsMonoFontFamily),
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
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

    GlassCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("home_speed_card"),
        accentBorderColor = if (dongleVpnReady) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.primary,
        accentBorderAlpha = if (dongleVpnReady) 0.55f else 0.30f,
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
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                val linkBadge = if (dongleVpnReady) {
                    "Live · ${state.sessionSnapshot.currentTxRateMbps ?: 0} Mbps"
                } else {
                    "Idle"
                }
                GlassSurface(
                    shape = RoundedCornerShape(8.dp),
                    containerColor = if (dongleVpnReady) {
                        MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.65f)
                    } else {
                        GlassCardFill.copy(alpha = 0.5f)
                    },
                    borderColor = if (dongleVpnReady) {
                        MaterialTheme.colorScheme.tertiary.copy(alpha = 0.45f)
                    } else {
                        MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)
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

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                HomeSpeedTile(
                    label = "Download",
                    value = formatHomeMbps(telemetry.rxMbps),
                    sub = "Test: ${formatHomeMbps(telemetry.speedTestDownloadMbps)}",
                    modifier = Modifier.weight(1f),
                )
                HomeSpeedTile(
                    label = "Upload",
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
    GlassSurface(
        modifier = modifier,
        shape = RoundedCornerShape(12.dp),
        containerColor = GlassCardFill.copy(alpha = 0.52f),
        borderColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.28f),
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

@Composable
fun BringupMatrixOverlay(
    overlayState: BringupOverlayState,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
    onCopySummaryLogs: () -> Unit,
    modifier: Modifier = Modifier,
) {
    AnimatedVisibility(
        visible = overlayState.visible,
        enter = slideInVertically(
            animationSpec = spring(
                dampingRatio = 0.88f,
                stiffness = Spring.StiffnessMediumLow,
            ),
            initialOffsetY = { fullHeight -> fullHeight },
        ) + fadeIn(),
        exit = slideOutVertically(
            targetOffsetY = { fullHeight -> fullHeight },
        ) + fadeOut(),
        modifier = modifier,
    ) {
        val animationActive = overlayState.visible && !overlayState.completed && !overlayState.hasError
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xB8060D16))
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .testTag("bringup_matrix_overlay"),
            contentAlignment = Alignment.BottomCenter,
        ) {
            MatrixCodeRainBackground(
                running = animationActive,
                modifier = Modifier.fillMaxSize(),
            )

            GlassCard(
                modifier = Modifier
                    .widthIn(max = 560.dp)
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                shape = RoundedCornerShape(20.dp),
                accentBorderColor = if (overlayState.hasError) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.tertiary
                },
                accentBorderAlpha = 0.72f,
                containerColor = GlassCardFill.copy(alpha = 0.88f),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 560.dp)
                        .verticalScroll(rememberScrollState())
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Row(
                            modifier = Modifier.weight(1f),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Usb,
                                contentDescription = null,
                                tint = if (overlayState.hasError) {
                                    MaterialTheme.colorScheme.error
                                } else {
                                    MaterialTheme.colorScheme.tertiary
                                },
                                modifier = Modifier.size(22.dp),
                            )
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = overlayState.title,
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    text = when {
                                        overlayState.hasError -> "Initialization stopped"
                                        overlayState.completed -> "Adapter ready"
                                        else -> "Running hardware startup steps..."
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        if (overlayState.hasError || overlayState.completed) {
                            IconButton(
                                onClick = onDismiss,
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .testTag("bringup_overlay_close_button"),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Close,
                                    contentDescription = "Close startup overlay",
                                )
                            }
                        }
                    }

                    overlayState.steps.forEach { step ->
                        AnimatedVisibility(
                            visible = true,
                            enter = slideInVertically(
                                animationSpec = spring(
                                    dampingRatio = 0.86f,
                                    stiffness = Spring.StiffnessMediumLow,
                                ),
                                initialOffsetY = { h -> h / 2 + 24 },
                            ) + fadeIn(),
                        ) {
                            StartupStepCard(step = step)
                        }
                    }

                    if (overlayState.hasError) {
                        overlayState.errorReport?.let { report ->
                            FailureDiagnosticsCard(
                                report = report,
                                onCopySummary = onCopySummaryLogs,
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            if (overlayState.canRetry) {
                                Button(
                                    onClick = onRetry,
                                    modifier = Modifier
                                        .weight(1f)
                                        .minimumInteractiveComponentSize()
                                        .testTag("bringup_overlay_retry_button"),
                                    shape = RoundedCornerShape(12.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Refresh,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp),
                                    )
                                    Spacer(Modifier.width(6.dp))
                                    Text(text = stringResource(R.string.action_retry_step))
                                }
                            }
                            OutlinedButton(
                                onClick = onDismiss,
                                modifier = Modifier
                                    .weight(1f)
                                    .minimumInteractiveComponentSize()
                                    .testTag("bringup_overlay_dismiss_button"),
                                shape = RoundedCornerShape(12.dp),
                            ) {
                                Text(text = "Close")
                            }
                        }
                    }
                }
            }
        }
    }
}
