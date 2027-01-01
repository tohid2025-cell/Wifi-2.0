package com.example.ui

import android.graphics.Paint
import android.graphics.Typeface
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
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowForwardIos
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Lan
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Sensors
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.SignalWifi4Bar
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material.icons.rounded.Troubleshoot
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Usb
import androidx.compose.material.icons.rounded.VpnLock
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material.icons.rounded.WifiOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import com.example.usb.ErrorCategory
import com.example.usb.PlainErrorFormatter
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalDensity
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
import com.example.ui.theme.GlassTopCard
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.MatrixCodeBg
import com.example.ui.theme.MatrixCodeBright
import com.example.ui.theme.MatrixCodeTail
import com.example.update.UpdateCooldownStateMachine
import com.example.update.UpdateErrorKind
import com.example.update.UpdateUiState
import com.example.usb.BringupOverlayState
import com.example.usb.ChipDriverSupportLevel
import com.example.usb.DiagnosticDomain
import com.example.usb.ExitReasonNotice
import com.example.usb.FailureDiagnosticInput
import com.example.usb.FailureDiagnosticsEngine
import com.example.usb.QuickConnectStatus
import com.example.usb.ScannedWifiNetwork
import com.example.usb.SessionConnectionState
import com.example.usb.SpeedDebugController
import com.example.usb.StartupInitState
import com.example.usb.StartupInitStep
import com.example.usb.StartupStepStatus
import com.example.usb.SwitchPhase
import com.example.usb.UsbSwitcherUiState
import com.example.usb.VpnAppRoutingMode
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
    val visibleSteps = remember(startupState.steps) {
        startupState.steps.filterIndexed { index, step ->
            index == 0 ||
                step.status != StartupStepStatus.PENDING ||
                startupState.steps.getOrNull(index - 1)?.status == StartupStepStatus.DONE ||
                startupState.steps.getOrNull(index - 1)?.status == StartupStepStatus.ERROR
        }
    }
    val stepListState = rememberLazyListState()
    val targetScrollIdx = remember(visibleSteps) {
        val activeOrFailed = visibleSteps.indexOfLast {
            it.status == StartupStepStatus.RUNNING || it.status == StartupStepStatus.ERROR
        }
        if (activeOrFailed >= 0) activeOrFailed else (visibleSteps.size - 1).coerceAtLeast(0)
    }

    LaunchedEffect(
        visibleSteps.size,
        targetScrollIdx,
        visibleSteps.lastOrNull()?.status,
    ) {
        if (visibleSteps.isNotEmpty()) {
            stepListState.animateScrollToItem(targetScrollIdx)
        }
    }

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
                .fillMaxSize()
                .padding(horizontal = 20.dp, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            GlassTopCard(
                shape = RoundedCornerShape(18.dp),
                accentBorderColor = MaterialTheme.colorScheme.tertiary,
                accentBorderAlpha = 0.58f,
                containerColor = GlassCardFill.copy(alpha = 0.80f),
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

            LazyColumn(
                state = stepListState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .testTag("startup_step_list"),
                contentPadding = PaddingValues(vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                itemsIndexed(
                    items = visibleSteps,
                    key = { _, step -> step.id },
                ) { _, step ->
                    AnimatedVisibility(
                        visible = true,
                        enter = slideInVertically(
                            animationSpec = spring(
                                dampingRatio = 0.86f,
                                stiffness = Spring.StiffnessMediumLow,
                            ),
                            initialOffsetY = { fullHeight -> fullHeight / 2 + 32 },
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
        StartupStepStatus.ERROR -> Color(0xFF33141E).copy(alpha = 0.84f)
        StartupStepStatus.DONE -> GlassCardFill.copy(alpha = 0.80f)
        else -> GlassCardFill.copy(alpha = 0.72f)
    }

    GlassTopCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("startup_step_${step.id}"),
        shape = RoundedCornerShape(14.dp),
        accentBorderColor = borderColor,
        accentBorderAlpha = if (step.status == StartupStepStatus.PENDING) 0.28f else 0.72f,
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
    onOneTapReady: () -> Unit = onScanWifi,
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
    onOpenUpdateDetails: () -> Unit = {},
    onDismissUpdatedBanner: () -> Unit = {},
    onOpenFastComError: (String) -> Unit = {},
    onCopySummaryLogs: () -> Unit = {},
    onDismissFailureReport: () -> Unit = {},
    onDismissExitNotice: () -> Unit = {},
    onCopyExitDetails: (ExitReasonNotice) -> Unit = {},
    onOpenSpeedPage: () -> Unit = {},
    onOpenVpnModePage: () -> Unit = {},
    onOpenAppsPage: () -> Unit = {},
    onOpenDiagnosticsPage: () -> Unit = {},
    onOpenDongleInfoPage: () -> Unit = {},
    onOpenSettingsPage: () -> Unit = {},
    onOpenDriverLabPage: () -> Unit = {},
    onOpenSpeedDebugPage: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // Always-visible pinned connection state bar above scrollable content
        HomePinnedConnectionBar(
            state = state,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 6.dp),
        )

        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 720.dp)
                    .fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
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

                // Previous abnormal exit reason card (shown after crash / ANR / LMK / stuck stage)
                state.lastExitNotice?.let { notice ->
                    HomeExitReasonCard(
                        notice = notice,
                        onDismiss = onDismissExitNotice,
                        onCopyDetails = { onCopyExitDetails(notice) },
                    )
                }

                // 1. Wi-Fi Networks & One Tap Ready Card directly under the pinned connection bar
                Mt7601uQuickConnectCard(
                    state = state,
                    isOtherUsbBusy = isBaseOtherUsbBusy,
                    onScanWifi = onScanWifi,
                    onOneTapReady = onOneTapReady,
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

                // Optional active update/failure banners
                HomeCompactUpdateCard(
                    updateState = state.updateState,
                    onPrimaryAction = onDownloadUpdate,
                    onOpenDetails = onOpenUpdateDetails,
                    onDismissUpdated = onDismissUpdatedBanner,
                    onCopySummary = onCopySummaryLogs,
                )

                state.latestFailureReport?.let { report ->
                    FailureDiagnosticsCard(
                        report = report,
                        onCopySummary = onCopySummaryLogs,
                        onDismiss = onDismissFailureReport,
                    )
                }

                // 2. Dongle & Wi-Fi Status Hero Card
                HomeConnectedHeroCard(
                    state = state,
                    onDisconnectAll = onQuickDisconnectAll,
                )

                // 3. Compact Live Dongle Speed Meter (tap opens full SpeedPage)
                HomeSpeedCard(
                    state = state,
                    onOpenSpeedPage = onOpenSpeedPage,
                )

                // 4. App-Style Frosted Tile Grid (Speed, Apps, Diagnostics, Update, Dongle Info, Settings, Driver Lab, Speed Debug)
                HomeAppTilesGrid(
                    state = state,
                    onOpenSpeedPage = onOpenSpeedPage,
                    onOpenVpnModePage = onOpenVpnModePage,
                    onOpenAppsPage = onOpenAppsPage,
                    onOpenDiagnosticsPage = onOpenDiagnosticsPage,
                    onOpenUpdate = onOpenUpdateDetails,
                    onOpenDongleInfoPage = onOpenDongleInfoPage,
                    onOpenSettingsPage = onOpenSettingsPage,
                    onOpenDriverLabPage = onOpenDriverLabPage,
                    onOpenSpeedDebugPage = onOpenSpeedDebugPage,
                )

                Spacer(Modifier.height(6.dp))
        }
        }
    }
}

@Composable
private fun HomePinnedConnectionBar(
    state: UsbSwitcherUiState,
    modifier: Modifier = Modifier,
) {
    val sState = state.sessionSnapshot.state
    val vState = state.vpnSnapshot.state
    val qStatus = state.quickConnectStatus

    val isConnected = sState == SessionConnectionState.CONNECTED && vState == VpnBridgeState.ACTIVE
    val isConnecting = sState == SessionConnectionState.CONNECTING ||
        sState == SessionConnectionState.RECONNECTING ||
        vState == VpnBridgeState.STARTING ||
        qStatus is QuickConnectStatus.Connecting ||
        qStatus is QuickConnectStatus.Scanning ||
        state.isQuickScanOrConnectRunning

    val label = when {
        isConnected -> "Connected"
        isConnecting -> "Connecting"
        else -> "Disconnected"
    }
    val stageText = when {
        isConnected -> state.sessionSnapshot.ssid?.takeIf { it.isNotBlank() }?.let { "$it · VPN active" }
            ?: "VPN active"
        qStatus is QuickConnectStatus.Connecting -> qStatus.detail
        qStatus is QuickConnectStatus.Scanning -> qStatus.detail
        vState == VpnBridgeState.STARTING -> "Starting VPN tunnel..."
        sState == SessionConnectionState.CONNECTING || sState == SessionConnectionState.RECONNECTING ->
            state.sessionSnapshot.statusText.ifBlank { "Connecting to Wi-Fi..." }
        state.showRestartScanHint -> "App restarted, tap Scan Wi-Fi"
        state.targetWifiDevice != null -> "Dongle ready · tap a network"
        else -> "Plug in MT7601U dongle"
    }
    val dotColor = when {
        isConnected -> MaterialTheme.colorScheme.tertiary
        isConnecting -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.error.copy(alpha = 0.85f)
    }

    Box(
        modifier = modifier.fillMaxWidth(),
        contentAlignment = Alignment.Center,
    ) {
        GlassSurface(
            modifier = Modifier
                .widthIn(max = 720.dp)
                .fillMaxWidth()
                .testTag("home_pinned_connection_bar"),
            shape = RoundedCornerShape(12.dp),
            containerColor = dotColor.copy(alpha = 0.14f),
            borderColor = dotColor.copy(alpha = 0.48f),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(9.dp)
                        .clip(CircleShape)
                        .background(dotColor),
                )
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    color = dotColor,
                    maxLines = 1,
                )
                Text(
                    text = "·",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = stageText,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun HomeExitReasonCard(
    notice: ExitReasonNotice,
    onDismiss: () -> Unit,
    onCopyDetails: () -> Unit,
) {
    GlassCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("home_exit_reason_card"),
        shape = RoundedCornerShape(14.dp),
        accentBorderColor = MaterialTheme.colorScheme.error,
        accentBorderAlpha = 0.55f,
        containerColor = Color(0xFF28121B).copy(alpha = 0.68f),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.ErrorOutline,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = notice.formatBannerText(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(
                    onClick = onCopyDetails,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("home_exit_copy_button"),
                ) {
                    Text("Copy details", style = MaterialTheme.typography.labelSmall)
                }
                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("home_exit_dismiss_button"),
                ) {
                    Text("Dismiss", style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}

private data class HomeTileItem(
    val id: String,
    val title: String,
    val subtitle: String,
    val icon: ImageVector,
    val accent: Color,
    val highlightBadge: Boolean = false,
    val onClick: () -> Unit,
)

@Composable
private fun HomeAppTilesGrid(
    state: UsbSwitcherUiState,
    onOpenSpeedPage: () -> Unit,
    onOpenVpnModePage: () -> Unit,
    onOpenAppsPage: () -> Unit,
    onOpenDiagnosticsPage: () -> Unit,
    onOpenUpdate: () -> Unit,
    onOpenDongleInfoPage: () -> Unit,
    onOpenSettingsPage: () -> Unit,
    onOpenDriverLabPage: () -> Unit,
    onOpenSpeedDebugPage: () -> Unit,
) {
    val speedSettings by SpeedDebugController.settings.collectAsStateWithLifecycle()
    val speedTelemetry by SpeedDebugController.telemetry.collectAsStateWithLifecycle()
    val standaloneSnap by com.example.usb.StandaloneVpnController.snapshot.collectAsStateWithLifecycle()
    val domainFilterSnap by com.example.usb.DomainFilter.snapshot.collectAsStateWithLifecycle()
    val isConnected = state.sessionSnapshot.state == SessionConnectionState.CONNECTED ||
        state.quickConnectStatus is QuickConnectStatus.Connected

    val vpnModeSubtitle = when {
        standaloneSnap.running && domainFilterSnap.enabled -> "Standalone ON · Blocking ON (${standaloneSnap.blockedCount})"
        standaloneSnap.running -> "Standalone ON · Blocking OFF"
        domainFilterSnap.enabled -> "Blocking ON · ${domainFilterSnap.blockedToday} today"
        else -> "Blocking OFF"
    }

    val appsSubtitle = when (state.vpnAppRouting.mode) {
        VpnAppRoutingMode.ALL_APPS -> {
            val bypassed = state.vpnAppRouting.bypassedPackages.size
            if (bypassed > 0) "All apps · $bypassed bypassed" else "All apps via dongle"
        }
        VpnAppRoutingMode.SELECTED_APPS_ONLY -> {
            "${state.vpnAppRouting.selectedPackages.size} selected for dongle"
        }
    }

    val dongleSubtitle = when {
        state.targetWifiDevice != null -> "MT7601U · 148F:7601"
        state.targetMassStorageDevice != null -> "Storage · 148F:2878"
        state.connectedDevices.isNotEmpty() -> "${state.connectedDevices.size} USB detected"
        else -> "No adapter attached"
    }

    val updateSubtitle = when {
        state.updateState.updateAvailable ->
            "New v${state.updateState.cleanVersionLabel ?: state.updateState.releaseTag ?: "release"}"
        state.updateState.isDownloadingApk -> "${state.updateState.downloadProgressPercent}% downloading"
        else -> "v${BuildConfig.VERSION_NAME} (Up to date)"
    }

    val tiles = listOf(
        HomeTileItem(
            id = "speed",
            title = stringResource(R.string.tile_speed),
            subtitle = "↓${formatShortMbps(speedTelemetry.rxMbps)} / ↑${formatShortMbps(speedTelemetry.txMbps)} Mbps",
            icon = Icons.Rounded.Speed,
            accent = MaterialTheme.colorScheme.primary,
            onClick = onOpenSpeedPage,
        ),
        HomeTileItem(
            id = "vpn_mode",
            title = stringResource(R.string.tile_vpn_mode),
            subtitle = vpnModeSubtitle,
            icon = Icons.Rounded.Shield,
            accent = when {
                standaloneSnap.running || domainFilterSnap.enabled -> MaterialTheme.colorScheme.tertiary
                else -> MaterialTheme.colorScheme.secondary
            },
            highlightBadge = standaloneSnap.running || domainFilterSnap.enabled,
            onClick = onOpenVpnModePage,
        ),
        HomeTileItem(
            id = "apps",
            title = stringResource(R.string.tile_apps),
            subtitle = appsSubtitle,
            icon = Icons.Rounded.Apps,
            accent = MaterialTheme.colorScheme.secondary,
            highlightBadge = state.vpnAppRouting.needsReconnectToApply,
            onClick = onOpenAppsPage,
        ),
        HomeTileItem(
            id = "diagnostics",
            title = stringResource(R.string.tile_diagnostics),
            subtitle = if (isConnected) "Ping, DNS & HTTP" else "Health & counters",
            icon = Icons.Rounded.Troubleshoot,
            accent = MaterialTheme.colorScheme.tertiary,
            onClick = onOpenDiagnosticsPage,
        ),
        HomeTileItem(
            id = "update",
            title = stringResource(R.string.tile_update),
            subtitle = updateSubtitle,
            icon = Icons.Rounded.SystemUpdate,
            accent = if (state.updateState.updateAvailable) {
                MaterialTheme.colorScheme.tertiary
            } else {
                MaterialTheme.colorScheme.primary
            },
            highlightBadge = state.updateState.updateAvailable,
            onClick = onOpenUpdate,
        ),
        HomeTileItem(
            id = "dongle_info",
            title = stringResource(R.string.tile_dongle_info),
            subtitle = dongleSubtitle,
            icon = Icons.Rounded.Memory,
            accent = MaterialTheme.colorScheme.primary,
            onClick = onOpenDongleInfoPage,
        ),
        HomeTileItem(
            id = "settings",
            title = stringResource(R.string.tile_settings),
            subtitle = if (state.floatingSignalBubbleEnabled) "Bubble ON · Background" else "Background · Cache",
            icon = Icons.Rounded.Settings,
            accent = MaterialTheme.colorScheme.secondary,
            onClick = onOpenSettingsPage,
        ),
        HomeTileItem(
            id = "driver_lab",
            title = stringResource(R.string.tile_driver_lab),
            subtitle = "Steps 1–17 & Logs",
            icon = Icons.Rounded.Tune,
            accent = MaterialTheme.colorScheme.tertiary,
            onClick = onOpenDriverLabPage,
        ),
        HomeTileItem(
            id = "speed_debug",
            title = stringResource(R.string.tile_speed_debug),
            subtitle = "MTU ${speedSettings.activeMtu} · ${if (speedSettings.htRatesEnabled) "HT" else "OFDM"}",
            icon = Icons.Rounded.Sensors,
            accent = MaterialTheme.colorScheme.primary,
            onClick = onOpenSpeedDebugPage,
        ),
    )

    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val columnCount = if (maxWidth >= 560.dp) 4 else 2
        val rows = tiles.chunked(columnCount)
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            rows.forEach { rowTiles ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    rowTiles.forEach { tile ->
                        HomeAppTileCard(
                            tile = tile,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    repeat(columnCount - rowTiles.size) {
                        Spacer(Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

@Composable
private fun HomeAppTileCard(
    tile: HomeTileItem,
    modifier: Modifier = Modifier,
) {
    GlassTopCard(
        modifier = modifier
            .minimumInteractiveComponentSize()
            .testTag("home_tile_${tile.id}"),
        shape = RoundedCornerShape(18.dp),
        accentBorderColor = tile.accent,
        accentBorderAlpha = if (tile.highlightBadge) 0.72f else 0.36f,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = tile.onClick)
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top,
            ) {
                GlassSurface(
                    shape = RoundedCornerShape(12.dp),
                    containerColor = tile.accent.copy(alpha = 0.18f),
                    borderColor = tile.accent.copy(alpha = 0.45f),
                ) {
                    Icon(
                        imageVector = tile.icon,
                        contentDescription = tile.title,
                        tint = tile.accent,
                        modifier = Modifier
                            .padding(8.dp)
                            .size(20.dp),
                    )
                }
                if (tile.highlightBadge) {
                    Box(
                        modifier = Modifier
                            .size(9.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.tertiary),
                    )
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = tile.title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = tile.subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun HomeCompactUpdateCard(
    updateState: UpdateUiState,
    onPrimaryAction: () -> Unit,
    onOpenDetails: () -> Unit,
    onDismissUpdated: () -> Unit,
    onCopySummary: () -> Unit,
) {
    val hasActiveInstallOrManualError = updateState.errorKind != UpdateErrorKind.NONE &&
        (updateState.lastErrorWasManual ||
            updateState.errorKind == UpdateErrorKind.INSTALLER_PERMISSION ||
            updateState.errorKind == UpdateErrorKind.DOWNLOAD_FAILED ||
            updateState.errorKind == UpdateErrorKind.PRECHECK_FAILED ||
            updateState.errorKind == UpdateErrorKind.INSTALL_FAILED)
    val showUpdatedSuccess = !updateState.updateAvailable &&
        !updateState.isDownloadingApk &&
        !updateState.isInstallingApk &&
        updateState.errorKind == UpdateErrorKind.NONE &&
        !updateState.updatedToVersionLabel.isNullOrBlank()
    val shouldShow = updateState.updateAvailable ||
        updateState.isDownloadingApk ||
        updateState.isInstallingApk ||
        updateState.isRateLimited ||
        hasActiveInstallOrManualError ||
        showUpdatedSuccess
    if (!shouldShow) return

    val failureReport = if (hasActiveInstallOrManualError && updateState.errorKind != UpdateErrorKind.NONE) {
        updateState.installFailureReport ?: updateState.statusMessage?.let { msg ->
            val errDomain = when (updateState.errorKind) {
                UpdateErrorKind.INSTALLER_PERMISSION,
                UpdateErrorKind.DOWNLOAD_FAILED,
                UpdateErrorKind.PRECHECK_FAILED,
                UpdateErrorKind.INSTALL_FAILED,
                -> DiagnosticDomain.APK_INSTALL
                else -> DiagnosticDomain.UPDATE_CHECK
            }
            FailureDiagnosticsEngine.analyze(
                FailureDiagnosticInput(
                    failingItem = if (errDomain == DiagnosticDomain.APK_INSTALL) "APK Update Install" else "GitHub Releases Update",
                    errorText = msg,
                    domain = errDomain,
                    httpStatusCode = updateState.lastHttpStatusCode,
                    rateLimitRemaining = updateState.rateLimitRemaining,
                    canRequestPackageInstalls = !updateState.needsUnknownSourcesPermission,
                ),
            )
        }
    } else {
        null
    }

    val accentColor = when {
        hasActiveInstallOrManualError -> MaterialTheme.colorScheme.error
        updateState.isRateLimited && !updateState.updateAvailable -> Color(0xFFFFC107)
        updateState.updateAvailable || showUpdatedSuccess -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.primary
    }
    val containerColor = when {
        hasActiveInstallOrManualError -> Color(0xFF28121B).copy(alpha = 0.72f)
        updateState.isRateLimited && !updateState.updateAvailable -> Color(0xFF262010).copy(alpha = 0.72f)
        updateState.updateAvailable || showUpdatedSuccess -> MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.50f)
        else -> GlassCardFill.copy(alpha = 0.70f)
    }

    GlassCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("home_compact_update_card"),
        shape = RoundedCornerShape(14.dp),
        accentBorderColor = accentColor,
        accentBorderAlpha = 0.62f,
        containerColor = containerColor,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = when {
                        hasActiveInstallOrManualError -> Icons.Rounded.ErrorOutline
                        showUpdatedSuccess -> Icons.Rounded.CheckCircle
                        else -> Icons.Rounded.SystemUpdate
                    },
                    contentDescription = null,
                    tint = accentColor,
                    modifier = Modifier.size(18.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                    val isComingSoon = updateState.updateAvailable &&
                        (updateState.isUpdateComingSoon || !updateState.assetReady)
                    val versionLabel = updateState.cleanVersionLabel?.let { "v$it" }
                        ?: updateState.releaseTag
                        ?: "Latest"
                    val countdownText = UpdateCooldownStateMachine.formatCountdown(updateState.comingSoonRemainingSec)
                    Text(
                        text = when {
                            showUpdatedSuccess -> "Updated to ${updateState.updatedToVersionLabel}"
                            updateState.isDownloadingApk -> "Downloading $versionLabel (${updateState.downloadProgressPercent}%)"
                            updateState.isInstallingApk -> "Installing $versionLabel..."
                            isComingSoon -> "Update coming soon"
                            updateState.updateAvailable -> "Update available $versionLabel"
                            updateState.isRateLimited -> "Update check paused"
                            hasActiveInstallOrManualError -> "Update problem"
                            else -> "App Update"
                        },
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val updateErrCategory = when (updateState.errorKind) {
                        UpdateErrorKind.INSTALL_FAILED,
                        UpdateErrorKind.INSTALLER_PERMISSION,
                        UpdateErrorKind.PRECHECK_FAILED,
                        -> ErrorCategory.APK_INSTALL
                        else -> ErrorCategory.UPDATE_CHECK
                    }
                    val subtitle = when {
                        hasActiveInstallOrManualError -> PlainErrorFormatter.toPlainMessage(updateState.statusMessage, updateErrCategory)
                        updateState.isRateLimited -> {
                            val mins = com.example.update.GitHubRepoConfig.formatRateLimitRemainingMinutes(updateState.rateLimitResetUntilMs)
                            if (mins > 0L) "Too many checks. Will check again in $mins min" else updateState.statusMessage.orEmpty()
                        }
                        showUpdatedSuccess -> "Signed updates from ${updateState.sourceRepo ?: "tohid2025-cell/Wifi-"}"
                        isComingSoon -> {
                            val wf = updateState.workflowRunStatus?.let { " · build: $it" }.orEmpty()
                            "Rechecking in $countdownText$wf"
                        }
                        !updateState.certWarningMessage.isNullOrBlank() -> updateState.certWarningMessage
                        else -> listOfNotNull(
                            updateState.sourceRepo ?: "tohid2025-cell/Wifi-",
                            updateState.parsedVersionCode?.let { "code $it" },
                        ).joinToString(" · ")
                    }
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = when {
                            hasActiveInstallOrManualError -> MaterialTheme.colorScheme.error
                            updateState.isRateLimited -> Color(0xFFFFC107)
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                if (showUpdatedSuccess) {
                    IconButton(
                        onClick = onDismissUpdated,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("home_dismiss_updated_badge_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "Dismiss updated banner",
                            modifier = Modifier.size(16.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else {
                    val isComingSoonBtn = updateState.updateAvailable &&
                        (updateState.isUpdateComingSoon || !updateState.assetReady)
                    if (updateState.updateAvailable || hasActiveInstallOrManualError) {
                        OutlinedButton(
                            onClick = onOpenDetails,
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .testTag("home_update_details_button"),
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        ) {
                            Text("Details", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                    if (updateState.updateAvailable) {
                        Button(
                            onClick = onPrimaryAction,
                            enabled = !updateState.isDownloadingApk && !updateState.isInstallingApk && !isComingSoonBtn,
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .testTag("banner_download_update_button"),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                            shape = RoundedCornerShape(10.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.tertiary,
                                contentColor = MaterialTheme.colorScheme.onTertiary,
                            ),
                        ) {
                            if (updateState.isDownloadingApk || updateState.isInstallingApk) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(14.dp),
                                    strokeWidth = 2.dp,
                                    color = MaterialTheme.colorScheme.onTertiary,
                                )
                            } else {
                                Icon(
                                    imageVector = Icons.Rounded.Download,
                                    contentDescription = null,
                                    modifier = Modifier.size(14.dp),
                                )
                            }
                            Spacer(Modifier.width(4.dp))
                            Text(
                                text = when {
                                    updateState.isDownloadingApk -> "${updateState.downloadProgressPercent}%"
                                    updateState.isInstallingApk -> "Installing"
                                    isComingSoonBtn -> UpdateCooldownStateMachine.formatCountdown(updateState.comingSoonRemainingSec)
                                    updateState.needsUnknownSourcesPermission -> stringResource(R.string.action_allow_unknown_apps)
                                    updateState.downloadedApkPath != null -> stringResource(R.string.action_install_apk)
                                    updateState.hasDirectApkAsset -> stringResource(R.string.action_download_install_update)
                                    else -> "View"
                                },
                                style = MaterialTheme.typography.labelSmall,
                            )
                        }
                    }
                }
            }

            if (updateState.isDownloadingApk) {
                LinearProgressIndicator(
                    progress = { (updateState.downloadProgressPercent / 100f).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                    color = MaterialTheme.colorScheme.tertiary,
                )
            } else if (updateState.isInstallingApk) {
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth(),
                    color = MaterialTheme.colorScheme.primary,
                )
            }

            if (failureReport != null && failureReport.rankedCauses.isNotEmpty()) {
                val topCause = failureReport.rankedCauses.first()
                GlassSurface(
                    shape = RoundedCornerShape(10.dp),
                    containerColor = GlassCardFill.copy(alpha = 0.6f),
                    borderColor = MaterialTheme.colorScheme.error.copy(alpha = 0.38f),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("home_update_failure_cause_preview"),
                ) {
                    Column(
                        modifier = Modifier.padding(8.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Text(
                            text = "#1 [${topCause.likelihood.label}] ${topCause.title}",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = "Fix: ${topCause.suggestedFix}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (failureReport.rankedCauses.size > 1) {
                            Text(
                                text = "Tap Details to see all ${failureReport.rankedCauses.size} ranked causes or Copy Summary.",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }
            }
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
    val domainFilterSnap by com.example.usb.DomainFilter.snapshot.collectAsStateWithLifecycle()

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

    GlassTopCard(
        modifier = modifier
            .fillMaxWidth()
            .testTag("home_connected_hero_card"),
        accentBorderColor = accentColor,
        accentBorderAlpha = if (isConnected || isFailed) 0.72f else 0.44f,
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
                    val connectionLabelRes = when {
                        isConnected -> R.string.status_connected
                        isConnecting -> R.string.status_connecting
                        else -> R.string.status_disconnected
                    }
                    val connectionStateColor = when {
                        isConnected -> MaterialTheme.colorScheme.tertiary
                        isConnecting -> MaterialTheme.colorScheme.primary
                        else -> MaterialTheme.colorScheme.error
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        GlassSurface(
                            shape = RoundedCornerShape(999.dp),
                            containerColor = connectionStateColor.copy(alpha = 0.16f),
                            borderColor = connectionStateColor.copy(alpha = 0.55f),
                            modifier = Modifier.testTag("home_connection_state_badge"),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(7.dp)
                                        .background(connectionStateColor, CircleShape),
                                )
                                Text(
                                    text = stringResource(connectionLabelRes),
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = connectionStateColor,
                                )
                            }
                        }
                        Text(
                            text = when {
                                isConnected -> "USB Wi-Fi"
                                isConnecting -> "USB Wi-Fi Link"
                                state.targetWifiDevice != null -> "MT7601U Ready"
                                state.targetMassStorageDevice != null -> "Storage Mode (148F:2878)"
                                stage1OnlyChip != null -> "${stage1OnlyChip.knownChip?.chipName ?: stage1OnlyChip.vidPid} (STAGE-1)"
                                else -> "No Dongle"
                            },
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFontFamily),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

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
                            text = PlainErrorFormatter.toPlainMessage(qStatus.reason, ErrorCategory.WIFI),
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
                        accent = when (vpn.state) {
                            VpnBridgeState.ACTIVE -> MaterialTheme.colorScheme.tertiary
                            VpnBridgeState.FAIL_CLOSED -> MaterialTheme.colorScheme.error
                            else -> MaterialTheme.colorScheme.secondary
                        },
                    )
                    HeroMetricPill(
                        icon = Icons.Rounded.Shield,
                        label = "Safe DNS",
                        value = if (domainFilterSnap.enabled) {
                            "ON · ${domainFilterSnap.blockedToday} blocked"
                        } else {
                            "OFF"
                        },
                        accent = if (domainFilterSnap.enabled) {
                            MaterialTheme.colorScheme.tertiary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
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

/**
 * Compact live "Dongle speed" meter on Home. Measures traffic routed through the dongle only;
 * tapping opens the dedicated full SpeedPage (test, history, debug toggles).
 */
@Composable
fun HomeSpeedCard(
    state: UsbSwitcherUiState,
    onOpenSpeedPage: () -> Unit = {},
) {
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
            .minimumInteractiveComponentSize()
            .clickable(onClick = onOpenSpeedPage)
            .testTag("home_speed_card"),
        accentBorderColor = if (dongleVpnReady) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.primary,
        accentBorderAlpha = if (dongleVpnReady) 0.55f else 0.34f,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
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
                    Column {
                        Text(
                            text = stringResource(R.string.title_dongle_speed),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = if (dongleVpnReady) {
                                "Live · ${state.sessionSnapshot.currentTxRateMbps ?: telemetry.activeRateMbps} Mbps PHY"
                            } else {
                                "Dongle VPN standby · tap for speed test"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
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
                            text = if (telemetry.speedTestRunning) "Testing..." else if (dongleVpnReady) "Live" else "Idle",
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFontFamily),
                            color = if (dongleVpnReady) {
                                MaterialTheme.colorScheme.onTertiaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                    }
                    Icon(
                        imageVector = Icons.Rounded.ArrowForwardIos,
                        contentDescription = "Open Dongle Speed page",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(14.dp),
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                HomeSpeedTile(
                    icon = Icons.Rounded.ArrowDownward,
                    label = "Download",
                    value = formatHomeMbps(telemetry.rxMbps),
                    sub = "Peak ${formatShortMbps(telemetry.peakRxMbps)} Mbps",
                    accentColor = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.weight(1f),
                )
                HomeSpeedTile(
                    icon = Icons.Rounded.ArrowUpward,
                    label = "Upload",
                    value = formatHomeMbps(telemetry.txMbps),
                    sub = "Peak ${formatShortMbps(telemetry.peakTxMbps)} Mbps",
                    accentColor = MaterialTheme.colorScheme.tertiary,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun HomeSpeedTile(
    icon: ImageVector,
    label: String,
    value: String,
    sub: String,
    accentColor: Color,
    modifier: Modifier = Modifier,
) {
    GlassSurface(
        modifier = modifier,
        shape = RoundedCornerShape(12.dp),
        containerColor = GlassCardFill.copy(alpha = 0.52f),
        borderColor = accentColor.copy(alpha = 0.28f),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = accentColor,
                    modifier = Modifier.size(14.dp),
                )
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                text = value,
                style = MaterialTheme.typography.titleMedium.copy(fontFamily = JetBrainsMonoFontFamily),
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = sub,
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFontFamily),
                color = accentColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private fun formatShortMbps(value: Double): String =
    String.format(Locale.US, "%.1f", value)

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
        val stepListState = rememberLazyListState()
        val targetScrollIdx = remember(overlayState.steps) {
            val activeOrErr = overlayState.steps.indexOfLast {
                it.status == StartupStepStatus.RUNNING || it.status == StartupStepStatus.ERROR
            }
            if (activeOrErr >= 0) activeOrErr else (overlayState.steps.size - 1).coerceAtLeast(0)
        }

        LaunchedEffect(
            overlayState.steps.size,
            targetScrollIdx,
            overlayState.steps.lastOrNull()?.status,
            overlayState.hasError,
        ) {
            if (overlayState.steps.isNotEmpty()) {
                val extra = if (overlayState.hasError && overlayState.errorReport != null) 1 else 0
                stepListState.animateScrollToItem((targetScrollIdx + extra).coerceAtLeast(0))
            }
        }

        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xB8060D16))
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .testTag("bringup_matrix_overlay"),
            contentAlignment = Alignment.BottomCenter,
        ) {
            val maxCardHeight = (maxHeight * 0.82f).coerceAtLeast(280.dp)

            MatrixCodeRainBackground(
                running = animationActive,
                modifier = Modifier.fillMaxSize(),
            )

            GlassTopCard(
                modifier = Modifier
                    .widthIn(max = 560.dp)
                    .fillMaxWidth()
                    .heightIn(max = maxCardHeight)
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                shape = RoundedCornerShape(22.dp),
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

                    LazyColumn(
                        state = stepListState,
                        modifier = Modifier
                            .weight(1f, fill = false)
                            .fillMaxWidth()
                            .testTag("bringup_overlay_step_list"),
                        contentPadding = PaddingValues(vertical = 2.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.Bottom),
                    ) {
                        itemsIndexed(
                            items = overlayState.steps,
                            key = { _, step -> step.id },
                        ) { _, step ->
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
                                item(key = "overlay_error_report") {
                                    FailureDiagnosticsCard(
                                        report = report,
                                        onCopySummary = onCopySummaryLogs,
                                    )
                                }
                            }
                        }
                    }

                    if (overlayState.hasError) {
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
