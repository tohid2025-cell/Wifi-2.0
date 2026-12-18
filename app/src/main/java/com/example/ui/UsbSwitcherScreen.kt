package com.example.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material.icons.rounded.SaveAlt
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Upload
import androidx.compose.material.icons.rounded.Usb
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarDefaults
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.BuildConfig
import com.example.R
import com.example.ui.theme.FailureDiagnosticsCard
import com.example.ui.theme.GlassCard
import com.example.ui.theme.GlassCardElevatedFill
import com.example.ui.theme.GlassCardFill
import com.example.ui.theme.GlassMeshBackground
import com.example.ui.theme.GlassSurface
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.update.GitHubRepoConfig
import com.example.update.UpdateErrorKind
import com.example.update.UpdateUiState
import com.example.usb.DiagnosticDomain
import com.example.usb.FailureDiagnosticInput
import com.example.usb.FailureDiagnosticsEngine
import com.example.usb.FirmwareUiState
import com.example.usb.LogEntry
import com.example.usb.LogLevel
import com.example.usb.Mt7601uProbeResult
import com.example.usb.Mt7601uProtocol
import com.example.usb.RunAllState
import com.example.usb.ScannedWifiNetwork
import com.example.usb.ScsiBotProtocol
import com.example.usb.SessionConnectionState
import com.example.usb.StepRunStatus
import com.example.usb.SwitchMessagePreset
import com.example.usb.SwitchPhase
import com.example.usb.UsbDeviceSummary
import com.example.usb.UsbSwitcherUiState
import com.example.usb.UsbTargetConstants
import com.example.usb.VpnBridgeState
import java.util.Locale
import kotlinx.coroutines.launch

private enum class AppDestination {
    HOME,
    ADVANCED,
}

private enum class AdvancedSection {
    CONTROLS_AND_LOGS,
    DONGLE_INFO,
    APPS,
    SETTINGS,
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UsbSwitcherScreen(
    state: UsbSwitcherUiState,
    onRetryStartupInit: () -> Unit,
    onDismissStartupToHome: () -> Unit,
    onRefreshDevices: () -> Unit,
    onRetryDongleLookup: (String) -> Unit,
    onDeleteHistoryItem: (String) -> Unit,
    onClearHistory: () -> Unit,
    onRunAll: () -> Unit,
    onStartStandardSwitch: () -> Unit,
    onInspectMt7601u: () -> Unit,
    onSendCustomMessage: () -> Unit,
    onSendBotReset: () -> Unit,
    onToggleAlternateComposer: () -> Unit,
    onSelectPreset: (SwitchMessagePreset) -> Unit,
    onUpdateCustomHex: (String) -> Unit,
    onUpdateSecondaryHex: (String?) -> Unit,
    onUpdateFirmwareUrl: (String) -> Unit,
    onResetFirmwareUrl: () -> Unit,
    onDownloadFirmware: () -> Unit,
    onDeleteCachedFirmware: () -> Unit,
    onImportFirmwareFromUri: (Uri) -> Unit,
    onUpdateFirmwareChunkSize: (Int) -> Unit,
    onSetUseUsbRequestUrb: (Boolean) -> Unit,
    onSetSkipVendorReset: (Boolean) -> Unit,
    onUploadFirmware: () -> Unit,
    onTest0x8000Boundary: () -> Unit,
    onTestSplitAt0x8000: () -> Unit,
    onCheckFirmwareRunning: () -> Unit,
    onReadEepromMac: () -> Unit,
    onRunMcuCommandTest: () -> Unit,
    onInitMac: () -> Unit,
    onRunBbpWcidInit: () -> Unit,
    onRunBbpInit: () -> Unit,
    onRunRfInit: () -> Unit,
    onRunCalibration: () -> Unit,
    onRunRxdcCalibration: () -> Unit,
    onRunPassiveScan: () -> Unit,
    onRunActiveScan: () -> Unit,
    onRunOpenAuthAssoc: () -> Unit,
    onUpdateTargetSsid: (String) -> Unit,
    onRunWpa2CryptoSelfTest: () -> Unit,
    onRunWpa2Handshake: () -> Unit,
    onUpdateWpa2Passphrase: (String) -> Unit,
    onRunWpa2Complete: () -> Unit,
    onUpdateWpa2RouterIp: (String) -> Unit,
    onUpdateWpa2ClientIp: (String) -> Unit,
    onRunDhcpDiscover: () -> Unit,
    onRunDhcpPing: () -> Unit,
    onConnectSession: () -> Unit,
    onDisconnectSession: () -> Unit,
    onStartVpn: () -> Unit,
    onStopVpn: () -> Unit,
    onSetSavePassphraseEncrypted: (Boolean) -> Unit,
    onScanWifi: () -> Unit,
    onSelectScannedNetwork: (ScannedWifiNetwork) -> Unit,
    onOpenPasswordPrompt: () -> Unit,
    onDismissPasswordPrompt: () -> Unit,
    onSubmitPasswordPrompt: (String, String, Boolean, Boolean) -> Unit,
    onQuickConnectAll: () -> Unit,
    onQuickDisconnectAll: () -> Unit,
    onReportQuickConnectFailure: (String) -> Unit,
    onClearLogs: () -> Unit,
    onBuildCopySummaryLogs: () -> String,
    onBuildEssentialLogs: () -> String,
    onBuildLastLogs: () -> String,
    onBuildPlainLogs: () -> String,
    onSaveLogsToUri: (Uri, (Boolean, String) -> Unit) -> Unit,
    onOpenUpdateDialog: (Boolean) -> Unit,
    onCheckUpdatesNow: () -> Unit,
    onSetAutoUpdate: (Boolean) -> Unit,
    onMarkUpdateDownloadOpened: () -> Unit,
    onDownloadAndInstallUpdate: () -> Unit,
    onInstallDownloadedApk: () -> Unit,
    onOpenUnknownSourcesSettings: () -> Unit,
    onDismissFailureReport: () -> Unit,
    onRequestDriverStage1Probe: (String) -> Unit,
    onSetKeepRunningInBackground: (Boolean) -> Unit,
    onToggleAppBlocked: (String, Int, Boolean) -> Unit,
    onUnblockAllApps: () -> Unit,
    onRefreshAppsTraffic: () -> Unit,
    onDismissUpdateNotice: () -> Unit = {},
    onRetryBringupOverlay: () -> Unit = {},
    onDismissBringupOverlay: () -> Unit = {},
) {
    if (!state.startupInitState.completed) {
        StartupInitScreen(
            startupState = state.startupInitState,
            onRetry = onRetryStartupInit,
            onContinueToHome = onDismissStartupToHome,
        )
        return
    }

    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (!granted) {
            scope.launch {
                snackbarHostState.showSnackbar("Notification permission denied — enable it in Settings to view live background Wi-Fi status.")
            }
        }
    }

    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val status = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            )
            if (status != PackageManager.PERMISSION_GRANTED) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    val firmwarePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri != null) {
            onImportFirmwareFromUri(uri)
        }
    }

    val saveLogsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/plain"),
    ) { uri: Uri? ->
        if (uri != null) {
            onSaveLogsToUri(uri) { _, message ->
                scope.launch {
                    snackbarHostState.showSnackbar(message)
                }
            }
        }
    }

    val copyToClipboardWithNotice: (String, String) -> Unit = { label, text ->
        if (text.isBlank()) {
            scope.launch { snackbarHostState.showSnackbar("No logs to copy") }
        } else {
            clipboard.setText(AnnotatedString(text))
            val kb = text.length / 1024.0
            scope.launch {
                snackbarHostState.showSnackbar(
                    "Copied $label (${"%.1f".format(Locale.US, kb)} KB)",
                )
            }
        }
    }

    val copySummaryWithToast: () -> Unit = {
        val summaryText = onBuildCopySummaryLogs()
        if (summaryText.isBlank()) {
            Toast.makeText(context, "No summary to copy", Toast.LENGTH_SHORT).show()
        } else {
            clipboard.setText(AnnotatedString(summaryText))
            val lineCount = summaryText.lineSequence().count()
            Toast.makeText(context, "Copied summary ($lineCount lines)", Toast.LENGTH_SHORT).show()
        }
    }

    val openDownloadUrl: (String) -> Unit = { url ->
        runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            context.startActivity(intent)
            onMarkUpdateDownloadOpened()
        }.onFailure { err ->
            scope.launch {
                snackbarHostState.showSnackbar("Could not open link: ${err.message}")
            }
        }
    }

    var activeDestination by rememberSaveable { mutableStateOf(AppDestination.HOME) }
    var advancedSection by rememberSaveable { mutableStateOf(AdvancedSection.CONTROLS_AND_LOGS) }
    var showHiddenDebugSpeed by rememberSaveable { mutableStateOf(false) }
    var showDiagnosticsScreen by rememberSaveable { mutableStateOf(false) }
    var titleTapCount by remember { mutableIntStateOf(0) }
    var lastTitleTapMs by remember { mutableLongStateOf(0L) }
    val titleTapInteraction = remember { MutableInteractionSource() }

    val isBaseOtherUsbBusy = state.runAllState.isRunning ||
        state.phase is SwitchPhase.UploadingFirmware ||
        state.phase is SwitchPhase.InspectingMt7601u ||
        state.phase is SwitchPhase.RequestingPermission ||
        state.phase is SwitchPhase.Switching ||
        state.phase is SwitchPhase.ReadingEeprom ||
        state.phase is SwitchPhase.TestingMcu ||
        state.phase is SwitchPhase.InitializingMac ||
        state.phase is SwitchPhase.CheckingBbpWcid ||
        state.phase is SwitchPhase.InitializingBbp ||
        state.phase is SwitchPhase.InitializingRf ||
        state.phase is SwitchPhase.Calibrating ||
        state.phase is SwitchPhase.RunningRxdcCal ||
        state.phase is SwitchPhase.ScanningPassive ||
        state.phase is SwitchPhase.ScanningActive ||
        state.phase is SwitchPhase.RunningOpenAuthAssoc ||
        state.phase is SwitchPhase.RunningWpa2Handshake ||
        state.phase is SwitchPhase.RunningWpa2Complete ||
        state.phase is SwitchPhase.RunningDhcpDiscover ||
        state.phase is SwitchPhase.RunningDhcpPing ||
        state.isReadingEeprom ||
        state.isTestingMcu ||
        state.isInitializingMac ||
        state.isCheckingBbpWcid ||
        state.isInitializingBbp ||
        state.isInitializingRf ||
        state.isCalibrating ||
        state.isRunningRxdcCal ||
        state.isRunningPassiveScan ||
        state.isRunningActiveScan ||
        state.isRunningOpenAuthAssoc ||
        state.isRunningWpa2Handshake ||
        state.isRunningWpa2Complete ||
        state.isRunningDhcpDiscover ||
        state.isRunningDhcpPing ||
        state.firmwareState.isDownloading ||
        state.firmwareState.isUploading

    BackHandler(
        enabled = !showHiddenDebugSpeed && !showDiagnosticsScreen &&
            (activeDestination != AppDestination.HOME || advancedSection != AdvancedSection.CONTROLS_AND_LOGS),
    ) {
        if (activeDestination == AppDestination.ADVANCED && advancedSection != AdvancedSection.CONTROLS_AND_LOGS) {
            advancedSection = AdvancedSection.CONTROLS_AND_LOGS
        } else {
            activeDestination = AppDestination.HOME
        }
    }

    val copyUsbIdWithNotice: (String) -> Unit = { usbId ->
        clipboard.setText(AnnotatedString(usbId))
        scope.launch {
            snackbarHostState.showSnackbar("Copied USB ID: $usbId")
        }
    }

    if (showDiagnosticsScreen) {
        DiagnosticsScreen(
            sessionSnapshot = state.sessionSnapshot,
            vpnSnapshot = state.vpnSnapshot,
            onClose = { showDiagnosticsScreen = false },
        )
    } else if (showHiddenDebugSpeed) {
        DebugSpeedScreen(
            onClose = { showHiddenDebugSpeed = false },
        )
    } else {
        if (state.updateState.showUpdateDialog) {
            GitHubUpdateDialog(
                updateState = state.updateState,
                onDismiss = { onOpenUpdateDialog(false) },
                onCheckNow = onCheckUpdatesNow,
                onToggleAutoCheck = onSetAutoUpdate,
                onDownloadAndInstall = onDownloadAndInstallUpdate,
                onInstallDownloadedApk = onInstallDownloadedApk,
                onOpenUnknownSourcesSettings = onOpenUnknownSourcesSettings,
                onOpenReleasePage = { openDownloadUrl(state.updateState.downloadUrl) },
                onCopySummaryLogs = copySummaryWithToast,
            )
        }

        GlassMeshBackground {
            BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                val isWide = maxWidth >= 760.dp

                Scaffold(
                    modifier = Modifier.fillMaxSize(),
                    contentWindowInsets = WindowInsets.safeDrawing,
                    containerColor = Color.Transparent,
                    snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
                    bottomBar = {
                        if (!isWide) {
                            NavigationBar(
                                windowInsets = NavigationBarDefaults.windowInsets,
                                containerColor = GlassCardFill.copy(alpha = 0.72f),
                            ) {
                                NavigationBarItem(
                                    selected = activeDestination == AppDestination.HOME,
                                    onClick = { activeDestination = AppDestination.HOME },
                                    icon = {
                                        Icon(
                                            imageVector = Icons.Rounded.Home,
                                            contentDescription = stringResource(R.string.nav_home),
                                        )
                                    },
                                    label = { Text(stringResource(R.string.nav_home)) },
                                    modifier = Modifier.testTag("nav_home_tab"),
                                )
                                NavigationBarItem(
                                    selected = activeDestination == AppDestination.ADVANCED,
                                    onClick = { activeDestination = AppDestination.ADVANCED },
                                    icon = {
                                        BadgedBox(
                                            badge = {
                                                val blockedCount = state.appsSnapshot.blockedPackages.size
                                                if (blockedCount > 0) {
                                                    Badge(containerColor = MaterialTheme.colorScheme.error) {
                                                        Text("$blockedCount")
                                                    }
                                                }
                                            },
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.Tune,
                                                contentDescription = stringResource(R.string.nav_advanced),
                                            )
                                        }
                                    },
                                    label = { Text(stringResource(R.string.nav_advanced)) },
                                    modifier = Modifier.testTag("nav_advanced_tab"),
                                )
                            }
                        }
                    },
                    topBar = {
                        TopAppBar(
                            title = {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    modifier = Modifier
                                        .clickable(
                                            interactionSource = titleTapInteraction,
                                            indication = null,
                                        ) {
                                            val now = System.currentTimeMillis()
                                            titleTapCount = if (now - lastTitleTapMs > 1200L) 1 else titleTapCount + 1
                                            lastTitleTapMs = now
                                            if (titleTapCount >= 5) {
                                                titleTapCount = 0
                                                showHiddenDebugSpeed = true
                                            }
                                        }
                                        .testTag("top_bar_title_area"),
                                ) {
                                    GlassSurface(
                                        shape = RoundedCornerShape(10.dp),
                                        containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f),
                                        borderColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.45f),
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.Usb,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier
                                                .padding(7.dp)
                                                .size(20.dp),
                                        )
                                    }
                                    Column {
                                        Text(
                                            text = stringResource(R.string.app_name),
                                            style = MaterialTheme.typography.titleMedium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = if (activeDestination == AppDestination.HOME) {
                                                "MT7601U · v${BuildConfig.VERSION_NAME}"
                                            } else {
                                                "Advanced · 148F:2878 -> 148F:7601"
                                            },
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            },
                            actions = {
                                if (activeDestination == AppDestination.ADVANCED) {
                                    IconButton(
                                        onClick = { showDiagnosticsScreen = true },
                                        modifier = Modifier
                                            .minimumInteractiveComponentSize()
                                            .testTag("speed_diagnosis_button"),
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.Speed,
                                            contentDescription = stringResource(R.string.action_speed_diagnosis),
                                        )
                                    }
                                }
                                IconButton(
                                    onClick = { onOpenUpdateDialog(true) },
                                    modifier = Modifier
                                        .minimumInteractiveComponentSize()
                                        .testTag("update_dialog_button"),
                                ) {
                                    BadgedBox(
                                        badge = {
                                            if (state.updateState.updateAvailable) {
                                                Badge(containerColor = MaterialTheme.colorScheme.tertiary)
                                            }
                                        },
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.SystemUpdate,
                                            contentDescription = stringResource(R.string.action_updates),
                                        )
                                    }
                                }
                                IconButton(
                                    onClick = onRefreshDevices,
                                    modifier = Modifier
                                        .minimumInteractiveComponentSize()
                                        .testTag("refresh_devices_button"),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Refresh,
                                        contentDescription = stringResource(R.string.action_refresh),
                                    )
                                }
                                if (activeDestination == AppDestination.ADVANCED &&
                                    advancedSection == AdvancedSection.CONTROLS_AND_LOGS
                                ) {
                                    IconButton(
                                        onClick = onClearLogs,
                                        modifier = Modifier
                                            .minimumInteractiveComponentSize()
                                            .testTag("clear_logs_button"),
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.DeleteSweep,
                                            contentDescription = stringResource(R.string.action_clear_logs),
                                        )
                                    }
                                }
                            },
                            colors = TopAppBarDefaults.topAppBarColors(
                                containerColor = GlassCardFill.copy(alpha = 0.56f),
                                titleContentColor = MaterialTheme.colorScheme.onBackground,
                            ),
                        )
                    },
                ) { innerPadding ->
                    Row(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(innerPadding),
                    ) {
                        if (isWide) {
                            NavigationRail(containerColor = GlassCardFill.copy(alpha = 0.68f)) {
                                NavigationRailItem(
                                    selected = activeDestination == AppDestination.HOME,
                                    onClick = { activeDestination = AppDestination.HOME },
                                    icon = {
                                        Icon(
                                            imageVector = Icons.Rounded.Home,
                                            contentDescription = stringResource(R.string.nav_home),
                                        )
                                    },
                                    label = { Text(stringResource(R.string.nav_home)) },
                                    modifier = Modifier.testTag("rail_home_tab"),
                                )
                                NavigationRailItem(
                                    selected = activeDestination == AppDestination.ADVANCED,
                                    onClick = { activeDestination = AppDestination.ADVANCED },
                                    icon = {
                                        Icon(
                                            imageVector = Icons.Rounded.Tune,
                                            contentDescription = stringResource(R.string.nav_advanced),
                                        )
                                    },
                                    label = { Text(stringResource(R.string.nav_advanced)) },
                                    modifier = Modifier.testTag("rail_advanced_tab"),
                                )
                            }
                        }

                        if (activeDestination == AppDestination.HOME) {
                            val handleBannerUpdateClick: () -> Unit = {
                                when {
                                    state.updateState.downloadedApkPath != null -> onInstallDownloadedApk()
                                    state.updateState.hasDirectApkAsset -> onDownloadAndInstallUpdate()
                                    else -> onOpenUpdateDialog(true)
                                }
                            }
                            HomeScreenContent(
                                state = state,
                                isBaseOtherUsbBusy = isBaseOtherUsbBusy,
                                onScanWifi = onScanWifi,
                                onSelectNetwork = onSelectScannedNetwork,
                                onOpenPasswordPrompt = onOpenPasswordPrompt,
                                onDismissPasswordPrompt = onDismissPasswordPrompt,
                                onSubmitPasswordPrompt = onSubmitPasswordPrompt,
                                onUpdateTargetSsid = onUpdateTargetSsid,
                                onUpdateWpa2Passphrase = onUpdateWpa2Passphrase,
                                onSetSavePassphraseEncrypted = onSetSavePassphraseEncrypted,
                                onQuickConnectAll = onQuickConnectAll,
                                onQuickDisconnectAll = onQuickDisconnectAll,
                                onReportQuickConnectFailure = onReportQuickConnectFailure,
                                onDownloadUpdate = handleBannerUpdateClick,
                                onOpenFastComError = { msg -> scope.launch { snackbarHostState.showSnackbar(msg) } },
                                onCopySummaryLogs = copySummaryWithToast,
                                onDismissFailureReport = onDismissFailureReport,
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight(),
                            )
                        } else {
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight(),
                            ) {
                                AdvancedSectionBar(
                                    currentSection = advancedSection,
                                    connectedDeviceCount = state.connectedDevices.size,
                                    blockedAppCount = state.appsSnapshot.blockedPackages.size,
                                    onSelectSection = { section ->
                                        advancedSection = section
                                        when (section) {
                                            AdvancedSection.APPS -> onRefreshAppsTraffic()
                                            AdvancedSection.DONGLE_INFO -> onRefreshDevices()
                                            else -> Unit
                                        }
                                    },
                                    onOpenDiagnostics = { showDiagnosticsScreen = true },
                                    onOpenSpeedDebug = { showHiddenDebugSpeed = true },
                                )

                                when (advancedSection) {
                                    AdvancedSection.APPS -> Mt7601uAppsTab(
                                        snapshot = state.appsSnapshot,
                                        onToggleBlockApp = onToggleAppBlocked,
                                        onUnblockAll = onUnblockAllApps,
                                        modifier = Modifier
                                            .weight(1f)
                                            .fillMaxWidth(),
                                    )
                                    AdvancedSection.DONGLE_INFO -> DongleInfoScreen(
                                        state = state,
                                        onRefreshDevices = onRefreshDevices,
                                        onRetryOnlineLookup = onRetryDongleLookup,
                                        onCopyVidPid = copyUsbIdWithNotice,
                                        onCopyReport = copyToClipboardWithNotice,
                                        onDeleteHistoryItem = onDeleteHistoryItem,
                                        onClearHistory = onClearHistory,
                                        onRequestStage1Probe = onRequestDriverStage1Probe,
                                        onCopySummaryLogs = copySummaryWithToast,
                                        modifier = Modifier
                                            .weight(1f)
                                            .fillMaxWidth(),
                                    )
                                    AdvancedSection.SETTINGS -> SettingsScreen(
                                        keepRunningInBackground = state.keepRunningInBackground,
                                        onSetKeepRunningInBackground = onSetKeepRunningInBackground,
                                        onShowMessage = { msg -> scope.launch { snackbarHostState.showSnackbar(msg) } },
                                        updateState = state.updateState,
                                        onCheckUpdatesNow = onCheckUpdatesNow,
                                        onSetAutoUpdate = onSetAutoUpdate,
                                        onOpenUpdateDialog = { onOpenUpdateDialog(true) },
                                        onDismissUpdateNotice = onDismissUpdateNotice,
                                        modifier = Modifier
                                            .weight(1f)
                                            .fillMaxWidth(),
                                    )
                                    AdvancedSection.CONTROLS_AND_LOGS -> {
                                        if (isWide) {
                                            Row(
                                                modifier = Modifier
                                                    .weight(1f)
                                                    .fillMaxWidth()
                                                    .padding(horizontal = 16.dp, vertical = 10.dp),
                                                horizontalArrangement = Arrangement.spacedBy(16.dp),
                                            ) {
                                                Column(
                                                    modifier = Modifier
                                                        .weight(0.46f)
                                                        .fillMaxHeight()
                                                        .verticalScroll(rememberScrollState()),
                                                    verticalArrangement = Arrangement.spacedBy(12.dp),
                                                ) {
                                                ControlPaneContent(
                                                    state = state,
                                                    onRunAll = onRunAll,
                                                    onStartStandardSwitch = onStartStandardSwitch,
                                                    onInspectMt7601u = onInspectMt7601u,
                                                    onSendCustomMessage = onSendCustomMessage,
                                                    onSendBotReset = onSendBotReset,
                                                    onToggleAlternateComposer = onToggleAlternateComposer,
                                                    onSelectPreset = onSelectPreset,
                                                    onUpdateCustomHex = onUpdateCustomHex,
                                                    onUpdateSecondaryHex = onUpdateSecondaryHex,
                                                    onUpdateFirmwareUrl = onUpdateFirmwareUrl,
                                                    onResetFirmwareUrl = onResetFirmwareUrl,
                                                    onDownloadFirmware = onDownloadFirmware,
                                                    onDeleteCachedFirmware = onDeleteCachedFirmware,
                                                    onPickFirmwareFile = { firmwarePickerLauncher.launch(arrayOf("*/*")) },
                                                    onUpdateFirmwareChunkSize = onUpdateFirmwareChunkSize,
                                                    onSetUseUsbRequestUrb = onSetUseUsbRequestUrb,
                                                    onSetSkipVendorReset = onSetSkipVendorReset,
                                                    onUploadFirmware = onUploadFirmware,
                                                    onTest0x8000Boundary = onTest0x8000Boundary,
                                                    onTestSplitAt0x8000 = onTestSplitAt0x8000,
                                                    onCheckFirmwareRunning = onCheckFirmwareRunning,
                                                    onReadEepromMac = onReadEepromMac,
                                                    onRunMcuCommandTest = onRunMcuCommandTest,
                                                    onInitMac = onInitMac,
                                                    onRunBbpWcidInit = onRunBbpWcidInit,
                                                    onRunBbpInit = onRunBbpInit,
                                                    onRunRfInit = onRunRfInit,
                                                    onRunCalibration = onRunCalibration,
                                                    onRunRxdcCalibration = onRunRxdcCalibration,
                                                    onRunPassiveScan = onRunPassiveScan,
                                                    onRunActiveScan = onRunActiveScan,
                                                    onRunOpenAuthAssoc = onRunOpenAuthAssoc,
                                                    onUpdateTargetSsid = onUpdateTargetSsid,
                                                    onRunWpa2CryptoSelfTest = onRunWpa2CryptoSelfTest,
                                                    onRunWpa2Handshake = onRunWpa2Handshake,
                                                    onUpdateWpa2Passphrase = onUpdateWpa2Passphrase,
                                                    onRunWpa2Complete = onRunWpa2Complete,
                                                    onUpdateWpa2RouterIp = onUpdateWpa2RouterIp,
                                                    onUpdateWpa2ClientIp = onUpdateWpa2ClientIp,
                                                    onRunDhcpDiscover = onRunDhcpDiscover,
                                                    onRunDhcpPing = onRunDhcpPing,
                                                    onConnectSession = onConnectSession,
                                                    onDisconnectSession = onDisconnectSession,
                                                    onStartVpn = onStartVpn,
                                                    onStopVpn = onStopVpn,
                                                    onSetSavePassphraseEncrypted = onSetSavePassphraseEncrypted,
                                                    onDownloadUpdate = {
                                                        when {
                                                            state.updateState.downloadedApkPath != null -> onInstallDownloadedApk()
                                                            state.updateState.hasDirectApkAsset -> onDownloadAndInstallUpdate()
                                                            else -> onOpenUpdateDialog(true)
                                                        }
                                                    },
                                                    onCopySummaryLogs = copySummaryWithToast,
                                                    onDismissFailureReport = onDismissFailureReport,
                                                )
                                            }

                                            LiveLogPanel(
                                                logs = state.logs,
                                                onCopySummary = copySummaryWithToast,
                                                onCopyKeyLogs = { copyToClipboardWithNotice("key summary", onBuildEssentialLogs()) },
                                                onCopyLastLogs = { copyToClipboardWithNotice("last 40 logs", onBuildLastLogs()) },
                                                onCopyAllLogs = { copyToClipboardWithNotice("all ${state.logs.size} logs", onBuildPlainLogs()) },
                                                onSaveLogs = {
                                                    saveLogsLauncher.launch("mt7601u_log_v${BuildConfig.VERSION_NAME}.txt")
                                                },
                                                onCopySingleEntry = { entry ->
                                                    val line = if (entry.detail.isNullOrBlank()) {
                                                        "[${entry.timestamp}] [${entry.level.name}] ${entry.title}"
                                                    } else {
                                                        "[${entry.timestamp}] [${entry.level.name}] ${entry.title}\n${entry.detail}"
                                                    }
                                                    copyToClipboardWithNotice("1 log entry", line)
                                                },
                                                modifier = Modifier
                                                    .weight(0.54f)
                                                    .fillMaxHeight(),
                                            )
                                        }
                                    } else {
                                        Column(
                                            modifier = Modifier
                                                .widthIn(max = 680.dp)
                                                .align(Alignment.CenterHorizontally)
                                                .weight(1f)
                                                .fillMaxWidth()
                                                .padding(horizontal = 16.dp, vertical = 8.dp),
                                            verticalArrangement = Arrangement.spacedBy(12.dp),
                                        ) {
                                            Column(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .heightIn(max = 420.dp)
                                                    .verticalScroll(rememberScrollState()),
                                                verticalArrangement = Arrangement.spacedBy(12.dp),
                                            ) {
                                                ControlPaneContent(
                                                    state = state,
                                                    onRunAll = onRunAll,
                                                    onStartStandardSwitch = onStartStandardSwitch,
                                                    onInspectMt7601u = onInspectMt7601u,
                                                    onSendCustomMessage = onSendCustomMessage,
                                                    onSendBotReset = onSendBotReset,
                                                    onToggleAlternateComposer = onToggleAlternateComposer,
                                                    onSelectPreset = onSelectPreset,
                                                    onUpdateCustomHex = onUpdateCustomHex,
                                                    onUpdateSecondaryHex = onUpdateSecondaryHex,
                                                    onUpdateFirmwareUrl = onUpdateFirmwareUrl,
                                                    onResetFirmwareUrl = onResetFirmwareUrl,
                                                    onDownloadFirmware = onDownloadFirmware,
                                                    onDeleteCachedFirmware = onDeleteCachedFirmware,
                                                    onPickFirmwareFile = { firmwarePickerLauncher.launch(arrayOf("*/*")) },
                                                    onUpdateFirmwareChunkSize = onUpdateFirmwareChunkSize,
                                                    onSetUseUsbRequestUrb = onSetUseUsbRequestUrb,
                                                    onSetSkipVendorReset = onSetSkipVendorReset,
                                                    onUploadFirmware = onUploadFirmware,
                                                    onTest0x8000Boundary = onTest0x8000Boundary,
                                                    onTestSplitAt0x8000 = onTestSplitAt0x8000,
                                                    onCheckFirmwareRunning = onCheckFirmwareRunning,
                                                    onReadEepromMac = onReadEepromMac,
                                                    onRunMcuCommandTest = onRunMcuCommandTest,
                                                    onInitMac = onInitMac,
                                                    onRunBbpWcidInit = onRunBbpWcidInit,
                                                    onRunBbpInit = onRunBbpInit,
                                                    onRunRfInit = onRunRfInit,
                                                    onRunCalibration = onRunCalibration,
                                                    onRunRxdcCalibration = onRunRxdcCalibration,
                                                    onRunPassiveScan = onRunPassiveScan,
                                                    onRunActiveScan = onRunActiveScan,
                                                    onRunOpenAuthAssoc = onRunOpenAuthAssoc,
                                                    onUpdateTargetSsid = onUpdateTargetSsid,
                                                    onRunWpa2CryptoSelfTest = onRunWpa2CryptoSelfTest,
                                                    onRunWpa2Handshake = onRunWpa2Handshake,
                                                    onUpdateWpa2Passphrase = onUpdateWpa2Passphrase,
                                                    onRunWpa2Complete = onRunWpa2Complete,
                                                    onUpdateWpa2RouterIp = onUpdateWpa2RouterIp,
                                                    onUpdateWpa2ClientIp = onUpdateWpa2ClientIp,
                                                    onRunDhcpDiscover = onRunDhcpDiscover,
                                                    onRunDhcpPing = onRunDhcpPing,
                                                    onConnectSession = onConnectSession,
                                                    onDisconnectSession = onDisconnectSession,
                                                    onStartVpn = onStartVpn,
                                                    onStopVpn = onStopVpn,
                                                    onSetSavePassphraseEncrypted = onSetSavePassphraseEncrypted,
                                                    onDownloadUpdate = {
                                                        when {
                                                            state.updateState.downloadedApkPath != null -> onInstallDownloadedApk()
                                                            state.updateState.hasDirectApkAsset -> onDownloadAndInstallUpdate()
                                                            else -> onOpenUpdateDialog(true)
                                                        }
                                                    },
                                                    onCopySummaryLogs = copySummaryWithToast,
                                                    onDismissFailureReport = onDismissFailureReport,
                                                )
                                            }

                                            LiveLogPanel(
                                                logs = state.logs,
                                                onCopySummary = copySummaryWithToast,
                                                onCopyKeyLogs = { copyToClipboardWithNotice("key summary", onBuildEssentialLogs()) },
                                                onCopyLastLogs = { copyToClipboardWithNotice("last 40 logs", onBuildLastLogs()) },
                                                onCopyAllLogs = { copyToClipboardWithNotice("all ${state.logs.size} logs", onBuildPlainLogs()) },
                                                onSaveLogs = {
                                                    saveLogsLauncher.launch("mt7601u_log_v${BuildConfig.VERSION_NAME}.txt")
                                                },
                                                onCopySingleEntry = { entry ->
                                                    val line = if (entry.detail.isNullOrBlank()) {
                                                        "[${entry.timestamp}] [${entry.level.name}] ${entry.title}"
                                                    } else {
                                                        "[${entry.timestamp}] [${entry.level.name}] ${entry.title}\n${entry.detail}"
                                                    }
                                                    copyToClipboardWithNotice("1 log entry", line)
                                                },
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .weight(1f)
                                                    .heightIn(min = 200.dp),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        }
                    }
                }
                BringupMatrixOverlay(
                    overlayState = state.bringupOverlay,
                    onRetry = onRetryBringupOverlay,
                    onDismiss = onDismissBringupOverlay,
                    onCopySummaryLogs = copySummaryWithToast,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }
}

@Composable
private fun AdvancedSectionBar(
    currentSection: AdvancedSection,
    connectedDeviceCount: Int,
    blockedAppCount: Int,
    onSelectSection: (AdvancedSection) -> Unit,
    onOpenDiagnostics: () -> Unit,
    onOpenSpeedDebug: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FilterChip(
            selected = currentSection == AdvancedSection.CONTROLS_AND_LOGS,
            onClick = { onSelectSection(AdvancedSection.CONTROLS_AND_LOGS) },
            label = { Text("Controls & Logs") },
            modifier = Modifier
                .minimumInteractiveComponentSize()
                .testTag("adv_controls_chip"),
        )
        FilterChip(
            selected = false,
            onClick = onOpenDiagnostics,
            label = { Text("Diagnostics") },
            leadingIcon = {
                Icon(
                    imageVector = Icons.Rounded.Speed,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
            },
            modifier = Modifier
                .minimumInteractiveComponentSize()
                .testTag("adv_diagnostics_chip"),
        )
        FilterChip(
            selected = false,
            onClick = onOpenSpeedDebug,
            label = { Text("Speed Debug") },
            leadingIcon = {
                Icon(
                    imageVector = Icons.Rounded.Tune,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
            },
            modifier = Modifier
                .minimumInteractiveComponentSize()
                .testTag("adv_speed_debug_chip"),
        )
        FilterChip(
            selected = currentSection == AdvancedSection.DONGLE_INFO,
            onClick = { onSelectSection(AdvancedSection.DONGLE_INFO) },
            label = {
                Text(
                    if (connectedDeviceCount > 0) "Dongle Info ($connectedDeviceCount)" else "Dongle Info",
                )
            },
            leadingIcon = {
                Icon(
                    imageVector = Icons.Rounded.Memory,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
            },
            modifier = Modifier
                .minimumInteractiveComponentSize()
                .testTag("adv_dongle_info_chip"),
        )
        FilterChip(
            selected = currentSection == AdvancedSection.APPS,
            onClick = { onSelectSection(AdvancedSection.APPS) },
            label = {
                Text(
                    if (blockedAppCount > 0) "Apps ($blockedAppCount)" else "Apps",
                )
            },
            leadingIcon = {
                Icon(
                    imageVector = Icons.Rounded.Apps,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
            },
            modifier = Modifier
                .minimumInteractiveComponentSize()
                .testTag("adv_apps_chip"),
        )
        FilterChip(
            selected = currentSection == AdvancedSection.SETTINGS,
            onClick = { onSelectSection(AdvancedSection.SETTINGS) },
            label = { Text("Settings") },
            leadingIcon = {
                Icon(
                    imageVector = Icons.Rounded.Settings,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
            },
            modifier = Modifier
                .minimumInteractiveComponentSize()
                .testTag("adv_settings_chip"),
        )
    }
}

@Composable
private fun ControlPaneContent(
    state: UsbSwitcherUiState,
    onRunAll: () -> Unit,
    onStartStandardSwitch: () -> Unit,
    onInspectMt7601u: () -> Unit,
    onSendCustomMessage: () -> Unit,
    onSendBotReset: () -> Unit,
    onToggleAlternateComposer: () -> Unit,
    onSelectPreset: (SwitchMessagePreset) -> Unit,
    onUpdateCustomHex: (String) -> Unit,
    onUpdateSecondaryHex: (String?) -> Unit,
    onUpdateFirmwareUrl: (String) -> Unit,
    onResetFirmwareUrl: () -> Unit,
    onDownloadFirmware: () -> Unit,
    onDeleteCachedFirmware: () -> Unit,
    onPickFirmwareFile: () -> Unit,
    onUpdateFirmwareChunkSize: (Int) -> Unit,
    onSetUseUsbRequestUrb: (Boolean) -> Unit,
    onSetSkipVendorReset: (Boolean) -> Unit,
    onUploadFirmware: () -> Unit,
    onTest0x8000Boundary: () -> Unit,
    onTestSplitAt0x8000: () -> Unit,
    onCheckFirmwareRunning: () -> Unit,
    onReadEepromMac: () -> Unit,
    onRunMcuCommandTest: () -> Unit,
    onInitMac: () -> Unit,
    onRunBbpWcidInit: () -> Unit,
    onRunBbpInit: () -> Unit,
    onRunRfInit: () -> Unit,
    onRunCalibration: () -> Unit,
    onRunRxdcCalibration: () -> Unit,
    onRunPassiveScan: () -> Unit,
    onRunActiveScan: () -> Unit,
    onRunOpenAuthAssoc: () -> Unit,
    onUpdateTargetSsid: (String) -> Unit,
    onRunWpa2CryptoSelfTest: () -> Unit,
    onRunWpa2Handshake: () -> Unit,
    onUpdateWpa2Passphrase: (String) -> Unit,
    onRunWpa2Complete: () -> Unit,
    onUpdateWpa2RouterIp: (String) -> Unit,
    onUpdateWpa2ClientIp: (String) -> Unit,
    onRunDhcpDiscover: () -> Unit,
    onRunDhcpPing: () -> Unit,
    onConnectSession: () -> Unit,
    onDisconnectSession: () -> Unit,
    onStartVpn: () -> Unit,
    onStopVpn: () -> Unit,
    onSetSavePassphraseEncrypted: (Boolean) -> Unit,
    onDownloadUpdate: () -> Unit,
    onCopySummaryLogs: () -> Unit,
    onDismissFailureReport: () -> Unit,
) {
    val isBaseOtherUsbBusy = state.runAllState.isRunning ||
        state.phase is SwitchPhase.UploadingFirmware ||
        state.phase is SwitchPhase.InspectingMt7601u ||
        state.phase is SwitchPhase.RequestingPermission ||
        state.phase is SwitchPhase.Switching ||
        state.phase is SwitchPhase.ReadingEeprom ||
        state.phase is SwitchPhase.TestingMcu ||
        state.phase is SwitchPhase.InitializingMac ||
        state.phase is SwitchPhase.CheckingBbpWcid ||
        state.phase is SwitchPhase.InitializingBbp ||
        state.phase is SwitchPhase.InitializingRf ||
        state.phase is SwitchPhase.Calibrating ||
        state.phase is SwitchPhase.RunningRxdcCal ||
        state.phase is SwitchPhase.ScanningPassive ||
        state.phase is SwitchPhase.ScanningActive ||
        state.phase is SwitchPhase.RunningOpenAuthAssoc ||
        state.phase is SwitchPhase.RunningWpa2Handshake ||
        state.phase is SwitchPhase.RunningWpa2Complete ||
        state.phase is SwitchPhase.RunningDhcpDiscover ||
        state.phase is SwitchPhase.RunningDhcpPing ||
        state.isReadingEeprom ||
        state.isTestingMcu ||
        state.isInitializingMac ||
        state.isCheckingBbpWcid ||
        state.isInitializingBbp ||
        state.isInitializingRf ||
        state.isCalibrating ||
        state.isRunningRxdcCal ||
        state.isRunningPassiveScan ||
        state.isRunningActiveScan ||
        state.isRunningOpenAuthAssoc ||
        state.isRunningWpa2Handshake ||
        state.isRunningWpa2Complete ||
        state.isRunningDhcpDiscover ||
        state.isRunningDhcpPing ||
        state.firmwareState.isDownloading ||
        state.firmwareState.isUploading

    val isOtherUsbBusy = isBaseOtherUsbBusy || state.isQuickScanOrConnectRunning

    val isUsbBusy = isOtherUsbBusy ||
        state.sessionSnapshot.state != SessionConnectionState.IDLE ||
        state.phase is SwitchPhase.SessionConnecting ||
        state.phase is SwitchPhase.SessionConnected

    if (state.updateState.updateAvailable) {
        UpdateAvailableBanner(
            updateState = state.updateState,
            onDownload = onDownloadUpdate,
        )
    }

    if (!state.isUsbHostSupported) {
        Surface(
            color = MaterialTheme.colorScheme.secondaryContainer,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                text = stringResource(R.string.usb_host_unsupported),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.padding(12.dp),
            )
        }
    }

        Text(
            text = "Advanced Hardware Controls & Manual Steps",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

    RunAllControlAndSummaryCard(
        runAllState = state.runAllState,
        firmwareState = state.firmwareState,
        isOtherUsbBusy = !state.runAllState.isRunning && isUsbBusy,
        onRunAll = onRunAll,
        onDownloadFirmware = onDownloadFirmware,
        onPickFirmwareFile = onPickFirmwareFile,
    )

    DeviceStatusCard(state = state)

    if (state.phase is SwitchPhase.Failed) {
        ErrorBanner(phase = state.phase)
    }

    state.latestFailureReport?.let { report ->
        FailureDiagnosticsCard(
            report = report,
            onCopySummary = onCopySummaryLogs,
            onDismiss = onDismissFailureReport,
        )
    }

    PrimaryActionControls(
        state = state,
        onStartStandardSwitch = onStartStandardSwitch,
        onInspectMt7601u = onInspectMt7601u,
        onToggleAlternateComposer = onToggleAlternateComposer,
        onSendBotReset = onSendBotReset,
    )

    Mt7601uFirmwareCard(
        firmwareState = state.firmwareState,
        isWifiDeviceConnected = state.targetWifiDevice != null,
        isUsbBusy = isUsbBusy,
        onUpdateUrl = onUpdateFirmwareUrl,
        onResetUrl = onResetFirmwareUrl,
        onDownload = onDownloadFirmware,
        onDeleteCached = onDeleteCachedFirmware,
        onPickFile = onPickFirmwareFile,
        onUpdateChunkSize = onUpdateFirmwareChunkSize,
        onSetUseUsbRequestUrb = onSetUseUsbRequestUrb,
        onSetSkipVendorReset = onSetSkipVendorReset,
        onUpload = onUploadFirmware,
        onTest0x8000Boundary = onTest0x8000Boundary,
        onTestSplitAt0x8000 = onTestSplitAt0x8000,
        onCheckRunning = onCheckFirmwareRunning,
    )

    Mt7601uEepromCard(
        state = state,
        isBusy = isUsbBusy || state.firmwareState.isUploading,
        onReadEepromMac = onReadEepromMac,
    )

    Mt7601uMcuTestCard(
        state = state,
        isBusy = isUsbBusy || state.firmwareState.isUploading,
        onRunMcuCommandTest = onRunMcuCommandTest,
    )

    Mt7601uMacInitCard(
        state = state,
        isBusy = isUsbBusy || state.firmwareState.isUploading,
        onInitMac = onInitMac,
    )

    Mt7601uBbpWcidCard(
        state = state,
        isBusy = isUsbBusy || state.firmwareState.isUploading,
        onRunBbpWcidInit = onRunBbpWcidInit,
    )

    Mt7601uBbpInitCard(
        state = state,
        isBusy = isUsbBusy || state.firmwareState.isUploading,
        onRunBbpInit = onRunBbpInit,
    )

    Mt7601uRfInitCard(
        state = state,
        isBusy = isUsbBusy || state.firmwareState.isUploading,
        onRunRfInit = onRunRfInit,
    )

    Mt7601uCalCard(
        state = state,
        isBusy = isUsbBusy || state.firmwareState.isUploading,
        onRunCalibration = onRunCalibration,
    )

    Mt7601uRxdcCalCard(
        state = state,
        isBusy = isUsbBusy || state.firmwareState.isUploading,
        onRunRxdcCalibration = onRunRxdcCalibration,
    )

    Mt7601uPassiveScanCard(
        state = state,
        isBusy = isUsbBusy || state.firmwareState.isUploading,
        onRunPassiveScan = onRunPassiveScan,
    )

    Mt7601uActiveScanCard(
        state = state,
        isBusy = isUsbBusy || state.firmwareState.isUploading,
        onRunActiveScan = onRunActiveScan,
    )

    Mt7601uOpenAuthAssocCard(
        state = state,
        isBusy = isUsbBusy || state.firmwareState.isUploading,
        onRunOpenAuthAssoc = onRunOpenAuthAssoc,
        onUpdateTargetSsid = onUpdateTargetSsid,
    )

    Mt7601uWpa2CryptoCard(
        state = state,
        onRunWpa2CryptoSelfTest = onRunWpa2CryptoSelfTest,
    )

    Mt7601uWpa2HandshakeCard(
        state = state,
        isBusy = isUsbBusy || state.firmwareState.isUploading,
        onRunWpa2Handshake = onRunWpa2Handshake,
        onUpdateTargetSsid = onUpdateTargetSsid,
        onUpdateWpa2Passphrase = onUpdateWpa2Passphrase,
    )

    Mt7601uWpa2CompleteCard(
        state = state,
        isBusy = isUsbBusy || state.firmwareState.isUploading,
        onRunWpa2Complete = onRunWpa2Complete,
        onUpdateTargetSsid = onUpdateTargetSsid,
        onUpdateWpa2Passphrase = onUpdateWpa2Passphrase,
        onUpdateWpa2RouterIp = onUpdateWpa2RouterIp,
        onUpdateWpa2ClientIp = onUpdateWpa2ClientIp,
    )

    Mt7601uDhcpCard(
        state = state,
        isBusy = isUsbBusy || state.firmwareState.isUploading,
        onRunDhcpDiscover = onRunDhcpDiscover,
        onUpdateTargetSsid = onUpdateTargetSsid,
        onUpdateWpa2Passphrase = onUpdateWpa2Passphrase,
    )

    Mt7601uDhcpPingCard(
        state = state,
        isBusy = isUsbBusy || state.firmwareState.isUploading,
        onRunDhcpPing = onRunDhcpPing,
        onUpdateTargetSsid = onUpdateTargetSsid,
        onUpdateWpa2Passphrase = onUpdateWpa2Passphrase,
    )

    Mt7601uSessionCard(
        state = state,
        isOtherUsbBusy = isOtherUsbBusy,
        onConnectSession = onConnectSession,
        onDisconnectSession = onDisconnectSession,
        onUpdateTargetSsid = onUpdateTargetSsid,
        onUpdateWpa2Passphrase = onUpdateWpa2Passphrase,
        onSetSavePassphraseEncrypted = onSetSavePassphraseEncrypted,
    )

    Mt7601uVpnCard(
        state = state,
        onStartVpn = onStartVpn,
        onStopVpn = onStopVpn,
    )

    AnimatedVisibility(visible = state.showAlternateComposer && state.targetWifiDevice == null) {
        AlternateMessageComposer(
            state = state,
            onSelectPreset = onSelectPreset,
            onUpdateCustomHex = onUpdateCustomHex,
            onUpdateSecondaryHex = onUpdateSecondaryHex,
            onSendCustomMessage = onSendCustomMessage,
        )
    }
}

@Composable
internal fun UpdateAvailableBanner(
    updateState: UpdateUiState,
    onDownload: () -> Unit,
) {
    val versionDisplay = updateState.cleanVersionLabel?.let { "v$it" }
        ?: updateState.releaseTag
        ?: updateState.commitShaShort
        ?: "Latest"

    GlassCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("update_available_banner"),
        shape = RoundedCornerShape(14.dp),
        accentBorderColor = MaterialTheme.colorScheme.tertiary,
        accentBorderAlpha = 0.65f,
        containerColor = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.56f),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Update available $versionDisplay",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                    )
                    val repoLine = listOfNotNull(
                        updateState.sourceRepo,
                        updateState.parsedVersionCode?.let { "build $it" },
                    ).joinToString(" · ")
                    Text(
                        text = if (repoLine.isNotBlank()) repoLine else "New GitHub Release ready",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onTertiaryContainer.copy(alpha = 0.86f),
                    )
                }
                Spacer(Modifier.width(8.dp))
                Button(
                    onClick = onDownload,
                    enabled = !updateState.isDownloadingApk,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("banner_download_update_button"),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.tertiary,
                        contentColor = MaterialTheme.colorScheme.onTertiary,
                    ),
                ) {
                    if (updateState.isDownloadingApk) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onTertiary,
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.Download,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = when {
                            updateState.isDownloadingApk -> "${updateState.downloadProgressPercent}%"
                            updateState.downloadedApkPath != null -> stringResource(R.string.action_install_apk)
                            updateState.needsUnknownSourcesPermission -> stringResource(R.string.action_allow_unknown_apps)
                            updateState.hasDirectApkAsset -> stringResource(R.string.action_download_install_update)
                            else -> "View Release"
                        },
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
            if (updateState.isDownloadingApk) {
                LinearProgressIndicator(
                    progress = { (updateState.downloadProgressPercent / 100f).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                    color = MaterialTheme.colorScheme.tertiary,
                )
            }
        }
    }
}

@Composable
private fun DeviceStatusCard(state: UsbSwitcherUiState) {
    val wifiDevice = state.targetWifiDevice
    val massDevice = state.targetMassStorageDevice
    val isBusy = state.runAllState.isRunning ||
        state.phase is SwitchPhase.Switching ||
        state.phase is SwitchPhase.RequestingPermission ||
        state.phase is SwitchPhase.AwaitingReenumeration ||
        state.phase is SwitchPhase.InspectingMt7601u ||
        state.phase is SwitchPhase.UploadingFirmware ||
        state.phase is SwitchPhase.ReadingEeprom ||
        state.phase is SwitchPhase.TestingMcu ||
        state.phase is SwitchPhase.InitializingMac ||
        state.phase is SwitchPhase.CheckingBbpWcid ||
        state.phase is SwitchPhase.InitializingBbp ||
        state.phase is SwitchPhase.InitializingRf ||
        state.phase is SwitchPhase.Calibrating ||
        state.phase is SwitchPhase.RunningRxdcCal ||
        state.phase is SwitchPhase.ScanningPassive ||
        state.phase is SwitchPhase.ScanningActive ||
        state.phase is SwitchPhase.RunningOpenAuthAssoc ||
        state.phase is SwitchPhase.RunningWpa2Handshake ||
        state.phase is SwitchPhase.RunningWpa2Complete ||
        state.phase is SwitchPhase.RunningDhcpDiscover ||
        state.phase is SwitchPhase.RunningDhcpPing ||
        state.phase is SwitchPhase.SessionConnecting ||
        state.sessionSnapshot.state == SessionConnectionState.CONNECTING ||
        state.sessionSnapshot.state == SessionConnectionState.RECONNECTING ||
        state.sessionSnapshot.state == SessionConnectionState.DISCONNECTING ||
        state.vpnSnapshot.state == VpnBridgeState.STARTING ||
        state.vpnSnapshot.state == VpnBridgeState.STOPPING

    val accentColor by animateColorAsState(
        targetValue = when {
            state.phase is SwitchPhase.Failed || state.vpnSnapshot.state == VpnBridgeState.FAIL_CLOSED ->
                MaterialTheme.colorScheme.error
            wifiDevice != null -> MaterialTheme.colorScheme.tertiary
            massDevice != null -> MaterialTheme.colorScheme.secondary
            else -> MaterialTheme.colorScheme.outline
        },
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
        label = "status_accent",
    )

    GlassCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("device_status_card"),
        shape = RoundedCornerShape(16.dp),
        accentBorderColor = accentColor,
        accentBorderAlpha = 0.55f,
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
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(12.dp)
                            .clip(CircleShape)
                            .background(accentColor),
                    )
                    Text(
                        text = when {
                            state.vpnSnapshot.state == VpnBridgeState.STOPPING ->
                                "Stopping Step 17b VPN & Session..."
                            state.vpnSnapshot.state == VpnBridgeState.FAIL_CLOSED ->
                                "VPN Fail-Closed (17a Down · Dropping TX)"
                            state.vpnSnapshot.state == VpnBridgeState.ACTIVE ->
                                "VPN Active (${state.vpnSnapshot.tunAddress ?: "TUN"} · TX=${state.vpnSnapshot.txPackets}p RX=${state.vpnSnapshot.rxPackets}p)"
                            state.vpnSnapshot.state == VpnBridgeState.STARTING ->
                                "Starting Step 17b VPN..."
                            state.phase is SwitchPhase.VpnCompleted -> state.phase.result.summaryHeadline
                            state.sessionSnapshot.state == SessionConnectionState.DISCONNECTING ->
                                "Disconnecting Step 17a Session..."
                            state.sessionSnapshot.state == SessionConnectionState.CONNECTED ->
                                "Session Connected (${state.sessionSnapshot.leasedIp ?: "DHCP"}, ${state.sessionSnapshot.currentTxRateMbps ?: 54} Mbps)"
                            state.sessionSnapshot.state == SessionConnectionState.CONNECTING ||
                                state.sessionSnapshot.state == SessionConnectionState.RECONNECTING ->
                                "Connecting Step 17a Session..."
                            state.phase is SwitchPhase.SessionCompleted -> state.phase.result.summaryHeadline
                            state.phase is SwitchPhase.RunningDhcpPing -> "Running DHCP Lease + Ping (Step 16b+16c)..."
                            state.phase is SwitchPhase.DhcpPingCompleted -> state.phase.result.summaryHeadline
                            state.phase is SwitchPhase.RunningDhcpDiscover -> "Running DHCP Discover / Offer (Step 16a)..."
                            state.phase is SwitchPhase.DhcpDiscoverCompleted -> state.phase.result.summaryHeadline
                            state.phase is SwitchPhase.RunningOpenAuthAssoc -> "Open Auth + Assoc with \"Tawhid\" (Step 14)..."
                            state.phase is SwitchPhase.OpenAuthAssocCompleted -> state.phase.result.summaryHeadline
                            state.phase is SwitchPhase.ScanningActive -> "Active Scanning (Step 13, 1 probe/ch)..."
                            state.phase is SwitchPhase.ActiveScanCompleted -> state.phase.result.summaryHeadline
                            state.phase is SwitchPhase.ScanningPassive -> "Passive Scanning (Step 12, RX-only)..."
                            state.phase is SwitchPhase.PassiveScanCompleted -> state.phase.result.summaryHeadline
                            state.phase is SwitchPhase.RunningRxdcCal -> "Running RXDC Cal (Step 11)..."
                            state.phase is SwitchPhase.RxdcCalibrated -> state.phase.result.summaryHeadline
                            state.phase is SwitchPhase.Calibrating -> "Calibrating (Step 10)..."
                            state.phase is SwitchPhase.Calibrated -> state.phase.result.summaryHeadline
                            state.phase is SwitchPhase.InitializingRf -> "Initializing RF (Step 9)..."
                            state.phase is SwitchPhase.RfInitialized -> state.phase.result.summaryHeadline
                            state.phase is SwitchPhase.InitializingBbp -> "Initializing BBP (Step 8)..."
                            state.phase is SwitchPhase.BbpInitialized -> state.phase.result.summaryHeadline
                            state.phase is SwitchPhase.CheckingBbpWcid -> "Checking BBP R0 & Clearing WCID..."
                            state.phase is SwitchPhase.BbpWcidInitialized -> state.phase.result.summaryHeadline
                            state.phase is SwitchPhase.InitializingMac -> "Initializing MAC & RX EP 0x84..."
                            state.phase is SwitchPhase.MacInitialized ->
                                "${state.phase.result.summaryHeadline} (${state.phase.result.macAddress})"
                            state.phase is SwitchPhase.TestingMcu -> "Testing MCU Command (EP 0x08 / 0x85)..."
                            state.phase is SwitchPhase.McuTested -> state.phase.result.summaryHeadline
                            state.phase is SwitchPhase.ReadingEeprom -> "Reading EEPROM / MAC..."
                            state.phase is SwitchPhase.EepromRead ->
                                "EEPROM Ready (${state.phase.result.macAddress})"
                            state.phase is SwitchPhase.UploadingFirmware -> "Uploading Firmware to MT7601U..."
                            state.phase is SwitchPhase.FirmwareLoaded && state.phase.running ->
                                "MT7601U Firmware Running"
                            state.phase is SwitchPhase.FirmwareLoaded ->
                                "Firmware Uploaded (Not Running)"
                            state.phase is SwitchPhase.InspectingMt7601u -> "Reading MT7601U Registers..."
                            state.phase is SwitchPhase.Mt7601uInspected -> "MT7601U Verified (148F:7601)"
                            wifiDevice != null -> "MT7601U Ready (148F:7601)"
                            state.phase is SwitchPhase.AwaitingReenumeration -> "Re-enumerating..."
                            state.phase is SwitchPhase.Switching -> "Sending SCSI Eject..."
                            state.phase is SwitchPhase.RequestingPermission -> "Awaiting Permission..."
                            massDevice != null -> "Mass Storage Ready (148F:2878)"
                            else -> "Waiting for 148F:2878 or 148F:7601"
                        },
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }

                if (isBusy) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.primary,
                    )
                } else if (wifiDevice != null) {
                    Icon(
                        imageVector = Icons.Rounded.Wifi,
                        contentDescription = "MT7601U attached",
                        tint = MaterialTheme.colorScheme.tertiary,
                    )
                }
            }

            when {
                wifiDevice != null -> {
                    DeviceDetailBlock(device = wifiDevice, isWifiMode = true)
                    state.mt7601uProbeResult?.let { probe ->
                        Mt7601uProbeSummaryBlock(probe = probe)
                    }
                }

                massDevice != null -> {
                    DeviceDetailBlock(device = massDevice, isWifiMode = false)
                }

                else -> {
                    Text(
                        text = "Connect 148F:2878 (Step 1) or 148F:7601 (Step 2) via USB OTG. Connected USB devices: ${state.connectedDevices.size}.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            if (state.lastDetachedVidPid != null || state.lastAttachedVidPid != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    state.lastDetachedVidPid?.let { vidPid ->
                        EventBadge(
                            label = "DETACH $vidPid",
                            containerColor = MaterialTheme.colorScheme.secondaryContainer,
                            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        )
                    }
                    state.lastAttachedVidPid?.let { vidPid ->
                        EventBadge(
                            label = "ATTACH $vidPid",
                            containerColor = if (vidPid == "148F:7601") {
                                MaterialTheme.colorScheme.tertiaryContainer
                            } else {
                                MaterialTheme.colorScheme.primaryContainer
                            },
                            contentColor = if (vidPid == "148F:7601") {
                                MaterialTheme.colorScheme.onTertiaryContainer
                            } else {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            },
                        )
                    }
                }
            }

            val otherDevices = state.connectedDevices.filterNot {
                it.isMassStorageTarget || it.isWifiTarget
            }
            if (otherDevices.isNotEmpty()) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.4f))
                Text(
                    text = "Other USB devices (${otherDevices.size}): " +
                        otherDevices.joinToString(", ") { "${it.vidPidHex()} (${it.productName ?: "USB"})" },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun DeviceDetailBlock(device: UsbDeviceSummary, isWifiMode: Boolean) {
    val if0 = device.interfaces.firstOrNull()
    val epOut = if0?.endpoints?.firstOrNull { it.address == UsbTargetConstants.EXPECTED_EP_OUT_ADDR }
        ?: if0?.endpoints?.firstOrNull()
    val epIn = if0?.endpoints?.firstOrNull { it.address == UsbTargetConstants.EXPECTED_EP_IN_ADDR }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = "${device.vidPidHex()} · ${device.productName ?: device.manufacturerName ?: "MediaTek MT7601U"} · ${device.deviceName}",
            style = MaterialTheme.typography.labelMedium,
            color = if (isWifiMode) {
                MaterialTheme.colorScheme.tertiary
            } else {
                MaterialTheme.colorScheme.primary
            },
        )
        if (isWifiMode) {
            val ifaceSummary = device.interfaces.joinToString(" | ") { intf ->
                "if${intf.id}:${intf.tripleHex()} (${intf.endpoints.size} ep)"
            }
            Text(
                text = "$ifaceSummary · perm=${if (device.hasPermission) "GRANTED" else "NEEDED"}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else if (if0 != null) {
            val epInfo = buildString {
                append("if0 ${if0.tripleHex()}")
                if (epOut != null) append(" · OUT ${epOut.addressHex()} (${epOut.maxPacketSize}B)")
                if (epIn != null) append(" · IN ${epIn.addressHex()} (${epIn.maxPacketSize}B)")
            }
            Text(
                text = "$epInfo · perm=${if (device.hasPermission) "GRANTED" else "NEEDED"}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Mt7601uProbeSummaryBlock(probe: Mt7601uProbeResult) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.6f)),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("mt7601u_probe_summary"),
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = "MT_ASIC_VERSION (0x0000): ${probe.asicRead.valueHex()}  [raw: ${probe.asicRead.rawHex()}]",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.tertiary,
            )
            Text(
                text = "MT_MAC_CSR0 (0x1000):     ${probe.macRead.valueHex()}  [raw: ${probe.macRead.rawHex()}]",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                probe.endpoints.forEach { ep ->
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = MaterialTheme.colorScheme.background.copy(alpha = 0.7f),
                    ) {
                        Text(
                            text = "${ep.addressHex()} ${ep.directionLabel()} ${ep.typeLabel()} ${ep.maxPacketSize}B",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun EventBadge(
    label: String,
    containerColor: Color,
    contentColor: Color,
) {
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = containerColor,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = contentColor,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
        )
    }
}

@Composable
private fun ErrorBanner(phase: SwitchPhase.Failed) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("error_banner"),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.errorContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.6f)),
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Icon(
                imageVector = Icons.Rounded.ErrorOutline,
                contentDescription = "Error",
                tint = MaterialTheme.colorScheme.error,
                modifier = Modifier.size(20.dp),
            )
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = phase.message,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
                if (!phase.detail.isNullOrBlank()) {
                    Text(
                        text = phase.detail,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.9f),
                    )
                }
            }
        }
    }
}

@Composable
private fun PrimaryActionControls(
    state: UsbSwitcherUiState,
    onStartStandardSwitch: () -> Unit,
    onInspectMt7601u: () -> Unit,
    onToggleAlternateComposer: () -> Unit,
    onSendBotReset: () -> Unit,
) {
    val isBusy = state.runAllState.isRunning ||
        state.phase is SwitchPhase.Switching ||
        state.phase is SwitchPhase.RequestingPermission ||
        state.phase is SwitchPhase.InspectingMt7601u ||
        state.phase is SwitchPhase.UploadingFirmware ||
        state.phase is SwitchPhase.ReadingEeprom ||
        state.phase is SwitchPhase.TestingMcu ||
        state.phase is SwitchPhase.InitializingMac ||
        state.phase is SwitchPhase.CheckingBbpWcid ||
        state.phase is SwitchPhase.InitializingBbp ||
        state.phase is SwitchPhase.InitializingRf ||
        state.phase is SwitchPhase.Calibrating ||
        state.phase is SwitchPhase.RunningRxdcCal ||
        state.phase is SwitchPhase.ScanningPassive
    val wifiDevice = state.targetWifiDevice
    val massDevice = state.targetMassStorageDevice

    if (wifiDevice != null) {
        Button(
            onClick = onInspectMt7601u,
            enabled = !isBusy,
            modifier = Modifier
                .fillMaxWidth()
                .minimumInteractiveComponentSize()
                .testTag("inspect_mt7601u_button"),
            shape = RoundedCornerShape(12.dp),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.tertiary,
                contentColor = MaterialTheme.colorScheme.onTertiary,
            ),
        ) {
            if (isBusy) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.onTertiary,
                )
                Spacer(Modifier.width(10.dp))
            } else {
                Icon(
                    imageVector = Icons.Rounded.Memory,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(8.dp))
            }
            Text(
                text = if (wifiDevice.hasPermission) {
                    stringResource(R.string.action_inspect_mt7601u)
                } else {
                    stringResource(R.string.action_grant_and_inspect)
                },
                style = MaterialTheme.typography.labelLarge,
            )
        }
        return
    }

    val hasPermission = massDevice?.hasPermission == true
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(
            onClick = onStartStandardSwitch,
            enabled = !isBusy,
            modifier = Modifier
                .fillMaxWidth()
                .minimumInteractiveComponentSize()
                .testTag("switch_mode_button"),
            shape = RoundedCornerShape(12.dp),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
            ),
        ) {
            if (isBusy) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.onPrimary,
                )
                Spacer(Modifier.width(10.dp))
            } else {
                Icon(
                    imageVector = Icons.Rounded.Usb,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(8.dp))
            }
            Text(
                text = if (massDevice != null && !hasPermission) {
                    stringResource(R.string.action_grant_and_switch)
                } else {
                    stringResource(R.string.action_switch_mode)
                },
                style = MaterialTheme.typography.labelLarge,
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(
                onClick = onToggleAlternateComposer,
                modifier = Modifier
                    .weight(1f)
                    .minimumInteractiveComponentSize()
                    .testTag("toggle_alternate_button"),
                shape = RoundedCornerShape(10.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Tune,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = stringResource(R.string.action_try_different),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.width(4.dp))
                Icon(
                    imageVector = if (state.showAlternateComposer) {
                        Icons.Rounded.ExpandLess
                    } else {
                        Icons.Rounded.ExpandMore
                    },
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
            }

            OutlinedButton(
                onClick = onSendBotReset,
                enabled = massDevice != null && !isBusy,
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .testTag("bot_reset_button"),
                shape = RoundedCornerShape(10.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.RestartAlt,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text(text = stringResource(R.string.action_bot_reset))
            }
        }
    }
}

@Composable
private fun AlternateMessageComposer(
    state: UsbSwitcherUiState,
    onSelectPreset: (SwitchMessagePreset) -> Unit,
    onUpdateCustomHex: (String) -> Unit,
    onUpdateSecondaryHex: (String?) -> Unit,
    onSendCustomMessage: () -> Unit,
) {
    val parsedPrimary by remember(state.customHexInput) {
        derivedStateOf { ScsiBotProtocol.parseHexString(state.customHexInput) }
    }
    val cbwPreview by remember(parsedPrimary) {
        derivedStateOf {
            parsedPrimary.getOrNull()?.let { bytes ->
                ScsiBotProtocol.describeCbwIfValid(bytes) ?: "Raw payload (${bytes.size} bytes)"
            }
        }
    }
    val isBusy = state.phase is SwitchPhase.Switching ||
        state.phase is SwitchPhase.RequestingPermission

    GlassCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("alternate_composer_card"),
        shape = RoundedCornerShape(14.dp),
        containerColor = GlassCardElevatedFill.copy(alpha = 0.65f),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = "Alternate / Custom Bulk OUT (0x08) Message",
                style = MaterialTheme.typography.titleSmall,
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ScsiBotProtocol.DEFAULT_PRESETS.forEach { preset ->
                    FilterChip(
                        selected = state.selectedPresetId == preset.id,
                        onClick = { onSelectPreset(preset) },
                        label = {
                            Text(
                                text = preset.name,
                                style = MaterialTheme.typography.labelSmall,
                            )
                        },
                        modifier = Modifier.testTag("preset_${preset.id}"),
                    )
                }
            }

            OutlinedTextField(
                value = state.customHexInput,
                onValueChange = onUpdateCustomHex,
                label = { Text("Primary Hex Payload (OUT 0x08)") },
                textStyle = MaterialTheme.typography.labelMedium.copy(
                    fontFamily = JetBrainsMonoFontFamily,
                ),
                isError = parsedPrimary.isFailure,
                supportingText = {
                    val text = if (parsedPrimary.isSuccess) {
                        cbwPreview ?: ""
                    } else {
                        parsedPrimary.exceptionOrNull()?.message ?: "Invalid hex"
                    }
                    Text(
                        text = text,
                        style = MaterialTheme.typography.labelSmall,
                    )
                },
                minLines = 2,
                maxLines = 4,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("custom_hex_input"),
            )

            if (state.secondaryHexInput != null) {
                OutlinedTextField(
                    value = state.secondaryHexInput,
                    onValueChange = { onUpdateSecondaryHex(it) },
                    label = { Text("Step 2 Hex Payload (optional)") },
                    textStyle = MaterialTheme.typography.labelMedium.copy(
                        fontFamily = JetBrainsMonoFontFamily,
                    ),
                    minLines = 2,
                    maxLines = 3,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("secondary_hex_input"),
                )
            }

            Button(
                onClick = onSendCustomMessage,
                enabled = !isBusy && parsedPrimary.isSuccess,
                modifier = Modifier
                    .fillMaxWidth()
                    .minimumInteractiveComponentSize()
                    .testTag("send_custom_button"),
                shape = RoundedCornerShape(10.dp),
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.Send,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(text = stringResource(R.string.action_send_custom))
            }
        }
    }
}

@Composable
private fun Mt7601uFirmwareCard(
    firmwareState: FirmwareUiState,
    isWifiDeviceConnected: Boolean,
    isUsbBusy: Boolean,
    onUpdateUrl: (String) -> Unit,
    onResetUrl: () -> Unit,
    onDownload: () -> Unit,
    onDeleteCached: () -> Unit,
    onPickFile: () -> Unit,
    onUpdateChunkSize: (Int) -> Unit,
    onSetUseUsbRequestUrb: (Boolean) -> Unit,
    onSetSkipVendorReset: (Boolean) -> Unit,
    onUpload: () -> Unit,
    onTest0x8000Boundary: () -> Unit,
    onTestSplitAt0x8000: () -> Unit,
    onCheckRunning: () -> Unit,
) {
    val cached = firmwareState.cachedFirmware
    val isBusyAny = firmwareState.isDownloading || firmwareState.isUploading || isUsbBusy

    GlassCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("firmware_card"),
        shape = RoundedCornerShape(16.dp),
        accentBorderColor = if (firmwareState.firmwareRunning == true) {
            MaterialTheme.colorScheme.tertiary
        } else {
            MaterialTheme.colorScheme.outline
        },
        accentBorderAlpha = 0.6f,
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
                        imageVector = Icons.Rounded.CloudDownload,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = "Step 3: MT7601U Firmware (mt7601u.bin)",
                        style = MaterialTheme.typography.titleSmall,
                    )
                }

                firmwareState.firmwareRunning?.let { running ->
                    val regHex = firmwareState.lastComReg0Value?.let {
                        Mt7601uProtocol.formatU32Hex(it)
                    } ?: "N/A"
                    EventBadge(
                        label = if (running) "FW RUNNING ($regHex)" else "NOT RUNNING ($regHex)",
                        containerColor = if (running) {
                            MaterialTheme.colorScheme.tertiaryContainer
                        } else {
                            MaterialTheme.colorScheme.errorContainer
                        },
                        contentColor = if (running) {
                            MaterialTheme.colorScheme.onTertiaryContainer
                        } else {
                            MaterialTheme.colorScheme.onErrorContainer
                        },
                    )
                }
            }

            OutlinedTextField(
                value = firmwareState.downloadUrl,
                onValueChange = onUpdateUrl,
                label = { Text("Firmware URL (editable)") },
                textStyle = MaterialTheme.typography.labelSmall.copy(
                    fontFamily = JetBrainsMonoFontFamily,
                ),
                trailingIcon = {
                    IconButton(
                        onClick = onResetUrl,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("reset_firmware_url_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Restore,
                            contentDescription = stringResource(R.string.action_reset_firmware_url),
                            modifier = Modifier.size(18.dp),
                        )
                    }
                },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("firmware_url_input"),
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = onDownload,
                    enabled = !firmwareState.isDownloading && !firmwareState.isUploading,
                    modifier = Modifier
                        .weight(1f)
                        .minimumInteractiveComponentSize()
                        .testTag("download_firmware_button"),
                    shape = RoundedCornerShape(10.dp),
                ) {
                    if (firmwareState.isDownloading) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onPrimary,
                        )
                        Spacer(Modifier.width(8.dp))
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.Download,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                    }
                    Text(
                        text = stringResource(R.string.action_download_firmware),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                OutlinedButton(
                    onClick = onPickFile,
                    enabled = !firmwareState.isDownloading && !firmwareState.isUploading,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("pick_firmware_button"),
                    shape = RoundedCornerShape(10.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.FolderOpen,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(text = stringResource(R.string.action_pick_firmware))
                }
            }

            if (cached != null) {
                var showBundledLicense by remember { mutableStateOf(false) }
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("cached_firmware_summary"),
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            val srcTitle = if (firmwareState.isBundled) {
                                "Bundled in APK (assets/mt7601u.bin): ${cached.image.totalSize} B"
                            } else {
                                "Override (${cached.sourceLabel}): ${cached.image.totalSize} B"
                            }
                            Text(
                                text = "$srcTitle · ILM=${cached.image.ilmLen} B, DLM=${cached.image.dlmLen} B",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.tertiary,
                                modifier = Modifier.weight(1f),
                            )
                            if (!firmwareState.isBundled) {
                                IconButton(
                                    onClick = onDeleteCached,
                                    enabled = !isBusyAny,
                                    modifier = Modifier
                                        .minimumInteractiveComponentSize()
                                        .testTag("delete_cached_firmware_button"),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.DeleteOutline,
                                        contentDescription = stringResource(R.string.action_delete_cached_firmware),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                        }
                        Text(
                            text = "fw_ver=0x%04X · build_ver=0x%04X · build_time='%s'".format(
                                cached.image.fwVer,
                                cached.image.buildVer,
                                cached.image.buildTime,
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = "First bytes: ${cached.image.firstBytesHex}",
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontFamily = JetBrainsMonoFontFamily,
                            ),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (firmwareState.bundledLicenseText.isNotBlank()) {
                            TextButton(
                                onClick = { showBundledLicense = !showBundledLicense },
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .testTag("toggle_firmware_license_button"),
                                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
                            ) {
                                Text(
                                    text = if (showBundledLicense) {
                                        "Hide ${stringResource(R.string.title_bundled_firmware_license)}"
                                    } else {
                                        "View ${stringResource(R.string.title_bundled_firmware_license)}"
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            }
                            AnimatedVisibility(visible = showBundledLicense) {
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = MaterialTheme.colorScheme.background.copy(alpha = 0.7f),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(
                                        text = firmwareState.bundledLicenseText,
                                        style = MaterialTheme.typography.labelSmall.copy(
                                            fontFamily = JetBrainsMonoFontFamily,
                                        ),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(8.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            } else if (!firmwareState.statusNote.isNullOrBlank()) {
                Text(
                    text = firmwareState.statusNote,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = "DMA chunk payload (mcu.c max 0x3800 = 14336 B)",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Mt7601uProtocol.FW_CHUNK_SIZE_OPTIONS.forEach { sizeBytes ->
                        val label = if (sizeBytes == Mt7601uProtocol.MCU_FW_URB_MAX_PAYLOAD) {
                            "${sizeBytes}B (0x3800)"
                        } else {
                            "${sizeBytes / 1024}KB (UNSURE)"
                        }
                        FilterChip(
                            selected = firmwareState.chunkPayloadBytes == sizeBytes,
                            onClick = { onUpdateChunkSize(sizeBytes) },
                            enabled = !isBusyAny,
                            label = {
                                Text(
                                    text = label,
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            },
                            modifier = Modifier.testTag("fw_chunk_${sizeBytes}_chip"),
                        )
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilterChip(
                        selected = firmwareState.useUsbRequestUrb,
                        onClick = { onSetUseUsbRequestUrb(!firmwareState.useUsbRequestUrb) },
                        enabled = !isBusyAny,
                        label = {
                            Text(
                                text = stringResource(R.string.toggle_usb_request_urb),
                                style = MaterialTheme.typography.labelSmall,
                            )
                        },
                        modifier = Modifier.testTag("toggle_usb_request_urb_chip"),
                    )
                    FilterChip(
                        selected = firmwareState.skipVendorReset,
                        onClick = { onSetSkipVendorReset(!firmwareState.skipVendorReset) },
                        enabled = !isBusyAny,
                        label = {
                            Text(
                                text = stringResource(R.string.toggle_skip_vendor_reset),
                                style = MaterialTheme.typography.labelSmall,
                            )
                        },
                        modifier = Modifier.testTag("toggle_skip_vendor_reset_chip"),
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = onUpload,
                    enabled = isWifiDeviceConnected && cached != null && !isBusyAny,
                    modifier = Modifier
                        .weight(1f)
                        .minimumInteractiveComponentSize()
                        .testTag("upload_firmware_button"),
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.tertiary,
                        contentColor = MaterialTheme.colorScheme.onTertiary,
                    ),
                ) {
                    if (firmwareState.isUploading) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onTertiary,
                        )
                        Spacer(Modifier.width(8.dp))
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.Upload,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                    }
                    Text(
                        text = stringResource(R.string.action_upload_firmware),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                OutlinedButton(
                    onClick = onCheckRunning,
                    enabled = isWifiDeviceConnected && !isBusyAny,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("check_fw_running_button"),
                    shape = RoundedCornerShape(10.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.CheckCircle,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(text = stringResource(R.string.action_check_fw_running))
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = onTest0x8000Boundary,
                    enabled = isWifiDeviceConnected && cached != null && !isBusyAny,
                    modifier = Modifier
                        .weight(1f)
                        .minimumInteractiveComponentSize()
                        .testTag("test_0x8000_boundary_button"),
                    shape = RoundedCornerShape(10.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Tune,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.action_test_0x8000_boundary),
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                OutlinedButton(
                    onClick = onTestSplitAt0x8000,
                    enabled = isWifiDeviceConnected && cached != null && !isBusyAny,
                    modifier = Modifier
                        .weight(1f)
                        .minimumInteractiveComponentSize()
                        .testTag("split_test_0x8000_button"),
                    shape = RoundedCornerShape(10.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Tune,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.action_split_test_0x8000),
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun Mt7601uEepromCard(
    state: UsbSwitcherUiState,
    isBusy: Boolean,
    onReadEepromMac: () -> Unit,
) {
    val isFwRunning = state.firmwareState.lastComReg0Value == 1
    val eepromResult = state.mt7601uEepromResult

    GlassCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("eeprom_card"),
        shape = RoundedCornerShape(16.dp),
        accentBorderColor = if (eepromResult != null) {
            MaterialTheme.colorScheme.tertiary
        } else {
            MaterialTheme.colorScheme.outline
        },
        accentBorderAlpha = 0.6f,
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
                        imageVector = Icons.Rounded.Memory,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = "Step 4: EEPROM & MAC",
                        style = MaterialTheme.typography.titleSmall,
                    )
                }

                EventBadge(
                    label = if (isFwRunning) "COM_REG0 == 1" else "RUN STEP 3 FIRST",
                    containerColor = if (isFwRunning) {
                        MaterialTheme.colorScheme.tertiaryContainer
                    } else {
                        MaterialTheme.colorScheme.secondaryContainer
                    },
                    contentColor = if (isFwRunning) {
                        MaterialTheme.colorScheme.onTertiaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSecondaryContainer
                    },
                )
            }

            Button(
                onClick = onReadEepromMac,
                enabled = !isBusy,
                modifier = Modifier
                    .fillMaxWidth()
                    .minimumInteractiveComponentSize()
                    .testTag("read_eeprom_mac_button"),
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
                if (state.isReadingEeprom) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary,
                    )
                    Spacer(Modifier.width(8.dp))
                } else {
                    Icon(
                        imageVector = Icons.Rounded.Memory,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                }
                Text(
                    text = stringResource(R.string.action_read_eeprom_mac),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            if (!state.eepromStatusNote.isNullOrBlank()) {
                Text(
                    text = state.eepromStatusNote,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (eepromResult != null) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("eeprom_result_summary"),
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = "MAC Address: ${eepromResult.macAddress}",
                            style = MaterialTheme.typography.labelLarge.copy(
                                fontFamily = JetBrainsMonoFontFamily,
                            ),
                            color = MaterialTheme.colorScheme.tertiary,
                        )
                        Text(
                            text = "EEPROM ver: 0x%02X · FAE: 0x%02X · Chip ID: 0x%04X · eFuse SEL=${if (eepromResult.efuseSelPresent) 1 else 0}".format(
                                eepromResult.eepromVersion,
                                eepromResult.faeVersion,
                                eepromResult.chipId,
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = "First 64 bytes (raw dump):\n${eepromResult.first64HexDump()}",
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontFamily = JetBrainsMonoFontFamily,
                            ),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun GitHubUpdateDialog(
    updateState: UpdateUiState,
    onDismiss: () -> Unit,
    onCheckNow: () -> Unit,
    onToggleAutoCheck: (Boolean) -> Unit,
    onDownloadAndInstall: () -> Unit,
    onInstallDownloadedApk: () -> Unit,
    onOpenUnknownSourcesSettings: () -> Unit,
    onOpenReleasePage: () -> Unit,
    onCopySummaryLogs: () -> Unit,
) {
    val showUpdateDiagnostics = updateState.errorKind != UpdateErrorKind.NONE &&
        !updateState.statusMessage.isNullOrBlank() &&
        (updateState.lastErrorWasManual ||
            updateState.errorKind == UpdateErrorKind.INSTALLER_PERMISSION ||
            updateState.errorKind == UpdateErrorKind.DOWNLOAD_FAILED)
    val updateErrorReport = remember(
        showUpdateDiagnostics,
        updateState.errorKind,
        updateState.statusMessage,
        updateState.lastHttpStatusCode,
        updateState.rateLimitRemaining,
    ) {
        if (showUpdateDiagnostics) {
            val errDomain = when (updateState.errorKind) {
                UpdateErrorKind.INSTALLER_PERMISSION,
                UpdateErrorKind.DOWNLOAD_FAILED,
                -> DiagnosticDomain.APK_INSTALL
                else -> DiagnosticDomain.UPDATE_CHECK
            }
            FailureDiagnosticsEngine.analyze(
                FailureDiagnosticInput(
                    failingItem = if (errDomain == DiagnosticDomain.APK_INSTALL) {
                        "APK Update Install"
                    } else {
                        "GitHub Releases Update"
                    },
                    errorText = updateState.statusMessage!!,
                    domain = errDomain,
                    httpStatusCode = updateState.lastHttpStatusCode,
                    rateLimitRemaining = updateState.rateLimitRemaining,
                ),
            )
        } else {
            null
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = GlassCardFill.copy(alpha = 0.94f),
        title = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.SystemUpdate,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = stringResource(R.string.title_app_updates),
                    style = MaterialTheme.typography.titleMedium,
                )
            }
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "Tracked repos: ${GitHubRepoConfig.TRACKED_REPOS.joinToString(" & ")}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = "Installed: v${BuildConfig.VERSION_NAME} (code ${BuildConfig.VERSION_CODE})",
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (updateState.releaseTag != null) {
                    val vLabel = updateState.cleanVersionLabel?.let { "v$it" } ?: updateState.releaseTag
                    val codePart = updateState.parsedVersionCode?.let { " (code $it)" }.orEmpty()
                    val repoPart = updateState.sourceRepo?.let { " from $it" }.orEmpty()
                    Text(
                        text = if (updateState.updateAvailable) {
                            "Update available $vLabel$codePart$repoPart"
                        } else {
                            "Newest release: $vLabel$codePart$repoPart"
                        },
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = if (updateState.updateAvailable) {
                            MaterialTheme.colorScheme.tertiary
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        },
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.label_auto_update_enabled),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f).padding(end = 8.dp),
                    )
                    Switch(
                        checked = updateState.autoCheckEnabled,
                        onCheckedChange = onToggleAutoCheck,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("auto_update_switch"),
                    )
                }

                GlassSurface(
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = updateState.statusMessage ?: "Tap Check Now to query both GitHub Release APIs.",
                            style = MaterialTheme.typography.labelMedium,
                            color = when {
                                updateState.errorKind != UpdateErrorKind.NONE -> MaterialTheme.colorScheme.error
                                updateState.updateAvailable -> MaterialTheme.colorScheme.tertiary
                                else -> MaterialTheme.colorScheme.onSurface
                            },
                        )
                        if (updateState.apkSizeBytes > 0L) {
                            Text(
                                text = "APK size: ${"%.2f".format(Locale.US, updateState.apkSizeBytes / (1024.0 * 1024.0))} MB",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (!updateState.commitMessage.isNullOrBlank()) {
                            Text(
                                text = updateState.commitMessage,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (!updateState.publishedAt.isNullOrBlank()) {
                            Text(
                                text = "Published: ${updateState.publishedAt}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (updateState.isDownloadingApk) {
                            LinearProgressIndicator(
                                progress = { (updateState.downloadProgressPercent / 100f).coerceIn(0f, 1f) },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 4.dp),
                            )
                            Text(
                                text = "Downloading APK: ${updateState.downloadProgressPercent}%",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }

                if (updateErrorReport != null) {
                    FailureDiagnosticsCard(
                        report = updateErrorReport,
                        onCopySummary = onCopySummaryLogs,
                    )
                }

                if (updateState.updateAvailable && updateState.needsUnknownSourcesPermission) {
                    OutlinedButton(
                        onClick = onOpenUnknownSourcesSettings,
                        modifier = Modifier
                            .fillMaxWidth()
                            .minimumInteractiveComponentSize()
                            .testTag("dialog_allow_install_apps_button"),
                    ) {
                        Text(stringResource(R.string.action_allow_unknown_apps))
                    }
                }

                if (updateState.updateAvailable) {
                    OutlinedButton(
                        onClick = onOpenReleasePage,
                        modifier = Modifier
                            .fillMaxWidth()
                            .minimumInteractiveComponentSize()
                            .testTag("dialog_open_release_page_button"),
                    ) {
                        Text("Open Release in Browser")
                    }
                }
            }
        },
        confirmButton = {
            if (updateState.updateAvailable) {
                Button(
                    onClick = {
                        when {
                            updateState.downloadedApkPath != null -> onInstallDownloadedApk()
                            updateState.needsUnknownSourcesPermission -> onOpenUnknownSourcesSettings()
                            updateState.hasDirectApkAsset -> onDownloadAndInstall()
                            else -> onOpenReleasePage()
                        }
                    },
                    enabled = !updateState.isDownloadingApk,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("dialog_download_apk_button"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Download,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        when {
                            updateState.isDownloadingApk -> "Downloading ${updateState.downloadProgressPercent}%"
                            updateState.downloadedApkPath != null -> stringResource(R.string.action_install_apk)
                            updateState.needsUnknownSourcesPermission -> stringResource(R.string.action_allow_unknown_apps)
                            updateState.hasDirectApkAsset -> stringResource(R.string.action_download_install_update)
                            else -> "Open Release"
                        },
                    )
                }
            } else {
                Button(
                    onClick = onCheckNow,
                    enabled = !updateState.isChecking,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("dialog_check_update_button"),
                ) {
                    if (updateState.isChecking) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(14.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onPrimary,
                        )
                        Spacer(Modifier.width(6.dp))
                    }
                    Text("Check Now")
                }
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (updateState.updateAvailable) {
                    TextButton(
                        onClick = onCheckNow,
                        enabled = !updateState.isChecking && !updateState.isDownloadingApk,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("dialog_check_update_button"),
                    ) {
                        Text("Recheck")
                    }
                }
                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier.minimumInteractiveComponentSize(),
                ) {
                    Text("Close")
                }
            }
        },
    )
}

@Composable
private fun LiveLogPanel(
    logs: List<LogEntry>,
    onCopySummary: () -> Unit,
    onCopyKeyLogs: () -> Unit,
    onCopyLastLogs: () -> Unit,
    onCopyAllLogs: () -> Unit,
    onSaveLogs: () -> Unit,
    onCopySingleEntry: (LogEntry) -> Unit,
    modifier: Modifier = Modifier,
) {
    val listState = rememberLazyListState()

    LaunchedEffect(logs.size) {
        if (logs.isNotEmpty()) {
            listState.scrollToItem(logs.lastIndex)
        }
    }

    GlassCard(
        modifier = modifier.testTag("live_log_panel"),
        shape = RoundedCornerShape(16.dp),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 14.dp, end = 12.dp, top = 10.dp, bottom = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "Live Execution Log",
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                    ) {
                        Text(
                            text = "${logs.size}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                }

                Text(
                    text = "Tap any row to copy 1",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Button(
                    onClick = onCopySummary,
                    enabled = logs.isNotEmpty(),
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("copy_summary_button"),
                    shape = RoundedCornerShape(10.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.ContentCopy,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.action_copy_summary),
                        style = MaterialTheme.typography.labelMedium,
                    )
                }

                Button(
                    onClick = onCopyKeyLogs,
                    enabled = logs.isNotEmpty(),
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("copy_key_logs_button"),
                    shape = RoundedCornerShape(10.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.ContentCopy,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.action_copy_key_logs),
                        style = MaterialTheme.typography.labelMedium,
                    )
                }

                OutlinedButton(
                    onClick = onCopyLastLogs,
                    enabled = logs.isNotEmpty(),
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("copy_last_logs_button"),
                    shape = RoundedCornerShape(10.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    Text(
                        text = stringResource(R.string.action_copy_last_logs),
                        style = MaterialTheme.typography.labelMedium,
                    )
                }

                OutlinedButton(
                    onClick = onCopyAllLogs,
                    enabled = logs.isNotEmpty(),
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("copy_logs_button"),
                    shape = RoundedCornerShape(10.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    Text(
                        text = stringResource(R.string.action_copy_all_logs),
                        style = MaterialTheme.typography.labelMedium,
                    )
                }

                OutlinedButton(
                    onClick = onSaveLogs,
                    enabled = logs.isNotEmpty(),
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("save_logs_button"),
                    shape = RoundedCornerShape(10.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.SaveAlt,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp),
                    )
                    Spacer(Modifier.width(5.dp))
                    Text(
                        text = stringResource(R.string.action_save_logs_file),
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.5f))

            if (logs.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "No USB events recorded yet.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(logs, key = { it.id }) { entry ->
                        LogEntryRow(
                            entry = entry,
                            onClick = { onCopySingleEntry(entry) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun LogEntryRow(
    entry: LogEntry,
    onClick: () -> Unit,
) {
    val (badgeBg, badgeFg, titleColor) = when (entry.level) {
        LogLevel.STEP -> Triple(
            MaterialTheme.colorScheme.primaryContainer,
            MaterialTheme.colorScheme.onPrimaryContainer,
            MaterialTheme.colorScheme.primary,
        )
        LogLevel.TX -> Triple(
            MaterialTheme.colorScheme.secondaryContainer,
            MaterialTheme.colorScheme.onSecondaryContainer,
            MaterialTheme.colorScheme.secondary,
        )
        LogLevel.RX -> Triple(
            MaterialTheme.colorScheme.primaryContainer,
            MaterialTheme.colorScheme.primary,
            MaterialTheme.colorScheme.onSurface,
        )
        LogLevel.SUCCESS -> Triple(
            MaterialTheme.colorScheme.tertiaryContainer,
            MaterialTheme.colorScheme.onTertiaryContainer,
            MaterialTheme.colorScheme.tertiary,
        )
        LogLevel.WARN -> Triple(
            MaterialTheme.colorScheme.secondaryContainer,
            MaterialTheme.colorScheme.secondary,
            MaterialTheme.colorScheme.onSurface,
        )
        LogLevel.ERROR -> Triple(
            MaterialTheme.colorScheme.errorContainer,
            MaterialTheme.colorScheme.onErrorContainer,
            MaterialTheme.colorScheme.error,
        )
        LogLevel.INFO -> Triple(
            MaterialTheme.colorScheme.surfaceVariant,
            MaterialTheme.colorScheme.onSurfaceVariant,
            MaterialTheme.colorScheme.onSurface,
        )
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.background.copy(alpha = 0.55f))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = entry.timestamp,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Surface(
                shape = RoundedCornerShape(4.dp),
                color = badgeBg,
            ) {
                Text(
                    text = entry.level.name,
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                    color = badgeFg,
                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                )
            }
        }

        Text(
            text = entry.title,
            style = MaterialTheme.typography.labelMedium,
            color = titleColor,
        )

        if (!entry.detail.isNullOrBlank()) {
            Text(
                text = entry.detail,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RunAllControlAndSummaryCard(
    runAllState: RunAllState,
    firmwareState: FirmwareUiState,
    isOtherUsbBusy: Boolean,
    onRunAll: () -> Unit,
    onDownloadFirmware: () -> Unit,
    onPickFirmwareFile: () -> Unit,
) {
    val cached = firmwareState.cachedFirmware
    val borderColor = when {
        runAllState.allPassed -> MaterialTheme.colorScheme.tertiary.copy(alpha = 0.75f)
        runAllState.failedStep != null -> MaterialTheme.colorScheme.error.copy(alpha = 0.75f)
        runAllState.isRunning -> MaterialTheme.colorScheme.primary.copy(alpha = 0.75f)
        else -> MaterialTheme.colorScheme.outline.copy(alpha = 0.7f)
    }

    GlassCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("run_all_card"),
        shape = RoundedCornerShape(16.dp),
        accentBorderColor = borderColor,
        accentBorderAlpha = 0.65f,
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = if (cached != null) {
                    MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.65f)
                } else {
                    MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.65f)
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("firmware_cache_status_banner"),
            ) {
                Text(
                    text = if (cached != null) {
                        "Firmware cached: YES (size ${cached.image.totalSize} bytes)"
                    } else {
                        "Firmware cached: NO"
                    },
                    style = MaterialTheme.typography.labelLarge.copy(
                        fontFamily = JetBrainsMonoFontFamily,
                    ),
                    color = if (cached != null) {
                        MaterialTheme.colorScheme.onTertiaryContainer
                    } else {
                        MaterialTheme.colorScheme.onErrorContainer
                    },
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = onDownloadFirmware,
                    enabled = !firmwareState.isDownloading && !firmwareState.isUploading && !runAllState.isRunning,
                    modifier = Modifier
                        .weight(1f)
                        .minimumInteractiveComponentSize()
                        .testTag("top_download_firmware_button"),
                    shape = RoundedCornerShape(10.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                ) {
                    if (firmwareState.isDownloading) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                        )
                        Spacer(Modifier.width(6.dp))
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.Download,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                    }
                    Text(
                        text = stringResource(R.string.action_download_firmware),
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                OutlinedButton(
                    onClick = onPickFirmwareFile,
                    enabled = !firmwareState.isDownloading && !firmwareState.isUploading && !runAllState.isRunning,
                    modifier = Modifier
                        .weight(1f)
                        .minimumInteractiveComponentSize()
                        .testTag("top_import_firmware_button"),
                    shape = RoundedCornerShape(10.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.FolderOpen,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.action_import_firmware_file),
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            Button(
                onClick = onRunAll,
                enabled = !runAllState.isRunning && !isOtherUsbBusy,
                modifier = Modifier
                    .fillMaxWidth()
                    .minimumInteractiveComponentSize()
                    .testTag("run_all_button"),
                shape = RoundedCornerShape(12.dp),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                ),
            ) {
                if (runAllState.isRunning) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary,
                    )
                    Spacer(Modifier.width(10.dp))
                    val stepText = when (runAllState.currentStep) {
                        15 -> "15b"
                        16 -> "15c"
                        17 -> "16a"
                        18 -> "16b+16c"
                        else -> "${runAllState.currentStep ?: 1}/14"
                    }
                    Text(
                        text = "Running Step $stepText...",
                        style = MaterialTheme.typography.labelLarge,
                    )
                } else {
                    Icon(
                        imageVector = Icons.Rounded.PlayArrow,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.action_run_all),
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            }

            Text(
                text = "Offline RUN ALL · Skip vendor_reset ON · FW chunk 4096 B · Step 12 RX-only, Step 13 active probe (1/ch), Step 14 Open Auth+Assoc, Steps 15b/15c/16a/16b+16c WPA2 + ARP + DHCP + Ping (if passphrase entered)",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (runAllState.isRunning || runAllState.completed) {
                val stepLabels = listOf(
                    "1:Switch",
                    "2:Regs",
                    "3:FW",
                    "4:EEPROM",
                    "5:MCU",
                    "6:MAC",
                    "7:BBP/WCID",
                    "8:BBP Init",
                    "9:RF Init",
                    "10:Cal",
                    "11:RXDC",
                    "12:Scan",
                    "13:Active",
                    "14:Auth",
                )

                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    border = BorderStroke(1.dp, borderColor.copy(alpha = 0.5f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("run_all_summary_card"),
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = when {
                                    runAllState.allPassed -> {
                                        val extra = buildList {
                                            if (runAllState.step15bStatus == StepRunStatus.PASS) add("15b")
                                            if (runAllState.step15cStatus == StepRunStatus.PASS) add("15c")
                                            if (runAllState.step16aStatus == StepRunStatus.PASS) add("16a")
                                            if (runAllState.step16bcStatus == StepRunStatus.PASS) add("16b+16c")
                                        }
                                        val suffix = if (extra.isEmpty()) "" else " + ${extra.joinToString(" + ")}"
                                        "Final Summary: Steps 1–14$suffix PASS"
                                    }
                                    runAllState.failedStep == 0 ->
                                        "Stopped: ${runAllState.failedStepName ?: "Firmware not cached"}"
                                    runAllState.failedStep == 15 ->
                                        "Stopped at Step 15b: ${runAllState.failedStepName ?: "FAIL"}"
                                    runAllState.failedStep == 16 ->
                                        "Stopped at Step 15c: ${runAllState.failedStepName ?: "FAIL"}"
                                    runAllState.failedStep == 17 ->
                                        "Stopped at Step 16a: ${runAllState.failedStepName ?: "FAIL"}"
                                    runAllState.failedStep == 18 ->
                                        "Stopped at Step 16b+16c: ${runAllState.failedStepName ?: "FAIL"}"
                                    runAllState.failedStep != null ->
                                        "Stopped at Step ${runAllState.failedStep}: ${runAllState.failedStepName ?: "FAIL"}"
                                    runAllState.currentStep == 15 -> "Running Step 15b (WPA2)..."
                                    runAllState.currentStep == 16 -> "Running Step 15c (WPA2 + ARP)..."
                                    runAllState.currentStep == 17 -> "Running Step 16a (DHCP)..."
                                    runAllState.currentStep == 18 -> "Running Step 16b+16c (DHCP Lease + Ping)..."
                                    else -> "Running Step ${runAllState.currentStep ?: 1} of 14..."
                                },
                                style = MaterialTheme.typography.titleSmall,
                                color = when {
                                    runAllState.allPassed -> MaterialTheme.colorScheme.tertiary
                                    runAllState.failedStep != null -> MaterialTheme.colorScheme.error
                                    else -> MaterialTheme.colorScheme.primary
                                },
                            )
                            if (runAllState.allPassed) {
                                Icon(
                                    imageVector = Icons.Rounded.CheckCircle,
                                    contentDescription = "All 14 steps passed",
                                    tint = MaterialTheme.colorScheme.tertiary,
                                    modifier = Modifier.size(18.dp),
                                )
                            } else if (runAllState.failedStep != null) {
                                Icon(
                                    imageVector = Icons.Rounded.ErrorOutline,
                                    contentDescription = "Step failed",
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }

                        if (runAllState.failedStep != 0) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                runAllState.stepStatuses.forEachIndexed { idx, status ->
                                    val (bg, fg, statusText) = when (status) {
                                        StepRunStatus.PASS -> Triple(
                                            MaterialTheme.colorScheme.tertiaryContainer,
                                            MaterialTheme.colorScheme.onTertiaryContainer,
                                            "PASS",
                                        )
                                        StepRunStatus.FAIL -> Triple(
                                            MaterialTheme.colorScheme.errorContainer,
                                            MaterialTheme.colorScheme.onErrorContainer,
                                            "FAIL",
                                        )
                                        StepRunStatus.RUNNING -> Triple(
                                            MaterialTheme.colorScheme.primaryContainer,
                                            MaterialTheme.colorScheme.onPrimaryContainer,
                                            "RUN",
                                        )
                                        StepRunStatus.SKIPPED -> Triple(
                                            MaterialTheme.colorScheme.background,
                                            MaterialTheme.colorScheme.onSurfaceVariant,
                                            "SKIP",
                                        )
                                        StepRunStatus.PENDING -> Triple(
                                            MaterialTheme.colorScheme.background.copy(alpha = 0.6f),
                                            MaterialTheme.colorScheme.onSurfaceVariant,
                                            "WAIT",
                                        )
                                    }
                                    EventBadge(
                                        label = "${stepLabels.getOrElse(idx) { "S${idx + 1}" }} $statusText",
                                        containerColor = bg,
                                        contentColor = fg,
                                    )
                                }
                                runAllState.step15bStatus?.let { s15 ->
                                    val (bg, fg, statusText) = when (s15) {
                                        StepRunStatus.PASS -> Triple(
                                            MaterialTheme.colorScheme.tertiaryContainer,
                                            MaterialTheme.colorScheme.onTertiaryContainer,
                                            "PASS",
                                        )
                                        StepRunStatus.FAIL -> Triple(
                                            MaterialTheme.colorScheme.errorContainer,
                                            MaterialTheme.colorScheme.onErrorContainer,
                                            "FAIL",
                                        )
                                        StepRunStatus.RUNNING -> Triple(
                                            MaterialTheme.colorScheme.primaryContainer,
                                            MaterialTheme.colorScheme.onPrimaryContainer,
                                            "RUN",
                                        )
                                        StepRunStatus.SKIPPED -> Triple(
                                            MaterialTheme.colorScheme.background,
                                            MaterialTheme.colorScheme.onSurfaceVariant,
                                            "SKIP",
                                        )
                                        StepRunStatus.PENDING -> Triple(
                                            MaterialTheme.colorScheme.background.copy(alpha = 0.6f),
                                            MaterialTheme.colorScheme.onSurfaceVariant,
                                            "WAIT",
                                        )
                                    }
                                    EventBadge(
                                        label = "15b:WPA2 $statusText",
                                        containerColor = bg,
                                        contentColor = fg,
                                    )
                                }
                                runAllState.step15cStatus?.let { s15c ->
                                    val (bg, fg, statusText) = when (s15c) {
                                        StepRunStatus.PASS -> Triple(
                                            MaterialTheme.colorScheme.tertiaryContainer,
                                            MaterialTheme.colorScheme.onTertiaryContainer,
                                            "PASS",
                                        )
                                        StepRunStatus.FAIL -> Triple(
                                            MaterialTheme.colorScheme.errorContainer,
                                            MaterialTheme.colorScheme.onErrorContainer,
                                            "FAIL",
                                        )
                                        StepRunStatus.RUNNING -> Triple(
                                            MaterialTheme.colorScheme.primaryContainer,
                                            MaterialTheme.colorScheme.onPrimaryContainer,
                                            "RUN",
                                        )
                                        StepRunStatus.SKIPPED -> Triple(
                                            MaterialTheme.colorScheme.background,
                                            MaterialTheme.colorScheme.onSurfaceVariant,
                                            "SKIP",
                                        )
                                        StepRunStatus.PENDING -> Triple(
                                            MaterialTheme.colorScheme.background.copy(alpha = 0.6f),
                                            MaterialTheme.colorScheme.onSurfaceVariant,
                                            "WAIT",
                                        )
                                    }
                                    EventBadge(
                                        label = "15c:ARP $statusText",
                                        containerColor = bg,
                                        contentColor = fg,
                                    )
                                }
                                runAllState.step16aStatus?.let { s16a ->
                                    val (bg, fg, statusText) = when (s16a) {
                                        StepRunStatus.PASS -> Triple(
                                            MaterialTheme.colorScheme.tertiaryContainer,
                                            MaterialTheme.colorScheme.onTertiaryContainer,
                                            "PASS",
                                        )
                                        StepRunStatus.FAIL -> Triple(
                                            MaterialTheme.colorScheme.errorContainer,
                                            MaterialTheme.colorScheme.onErrorContainer,
                                            "FAIL",
                                        )
                                        StepRunStatus.RUNNING -> Triple(
                                            MaterialTheme.colorScheme.primaryContainer,
                                            MaterialTheme.colorScheme.onPrimaryContainer,
                                            "RUN",
                                        )
                                        StepRunStatus.SKIPPED -> Triple(
                                            MaterialTheme.colorScheme.background,
                                            MaterialTheme.colorScheme.onSurfaceVariant,
                                            "SKIP",
                                        )
                                        StepRunStatus.PENDING -> Triple(
                                            MaterialTheme.colorScheme.background.copy(alpha = 0.6f),
                                            MaterialTheme.colorScheme.onSurfaceVariant,
                                            "WAIT",
                                        )
                                    }
                                    EventBadge(
                                        label = "16a:DHCP $statusText",
                                        containerColor = bg,
                                        contentColor = fg,
                                    )
                                }
                                runAllState.step16bcStatus?.let { s16bc ->
                                    val (bg, fg, statusText) = when (s16bc) {
                                        StepRunStatus.PASS -> Triple(
                                            MaterialTheme.colorScheme.tertiaryContainer,
                                            MaterialTheme.colorScheme.onTertiaryContainer,
                                            "PASS",
                                        )
                                        StepRunStatus.FAIL -> Triple(
                                            MaterialTheme.colorScheme.errorContainer,
                                            MaterialTheme.colorScheme.onErrorContainer,
                                            "FAIL",
                                        )
                                        StepRunStatus.RUNNING -> Triple(
                                            MaterialTheme.colorScheme.primaryContainer,
                                            MaterialTheme.colorScheme.onPrimaryContainer,
                                            "RUN",
                                        )
                                        StepRunStatus.SKIPPED -> Triple(
                                            MaterialTheme.colorScheme.background,
                                            MaterialTheme.colorScheme.onSurfaceVariant,
                                            "SKIP",
                                        )
                                        StepRunStatus.PENDING -> Triple(
                                            MaterialTheme.colorScheme.background.copy(alpha = 0.6f),
                                            MaterialTheme.colorScheme.onSurfaceVariant,
                                            "WAIT",
                                        )
                                    }
                                    EventBadge(
                                        label = "16b+16c:Ping $statusText",
                                        containerColor = bg,
                                        contentColor = fg,
                                    )
                                }
                            }

                            val macDisplay = runAllState.macAddress ?: "N/A"
                            val bbpDisplay = runAllState.bbpR0Byte?.let { byteVal ->
                                "0x%02X (%s)".format(byteVal, runAllState.bbpModeUsed ?: "serial")
                            } ?: "N/A"
                            val bbpInitDisplay = runAllState.bbpRegsWritten?.let { written ->
                                val diffCount = runAllState.bbpMismatchesCount ?: 0
                                "   ·   BBP: ${written}w (${diffCount} diff)"
                            } ?: ""
                            val rfInitDisplay = runAllState.rfRegsWritten?.let { written ->
                                val diffCount = runAllState.rfMismatchesCount ?: 0
                                "   ·   RF: ${written}w (${diffCount} diff)"
                            } ?: ""
                            val calDisplay = runAllState.calItemsDone?.let { done ->
                                val tempPart = runAllState.calTemp?.let { " t=$it" } ?: ""
                                "   ·   Cal: $done/${com.example.usb.Mt7601uCalibrator.TOTAL_ACTIVE_ITEMS}$tempPart"
                            } ?: ""
                            val rxdcDisplay = runAllState.rxdcCallsRan?.let { calls ->
                                val pe = runAllState.rxdcPollsE?.let { "e=$it" } ?: ""
                                val pk = runAllState.rxdcPollsK?.let { "k=$it" } ?: ""
                                val polls = listOf(pe, pk).filter { it.isNotEmpty() }.joinToString(",")
                                "   ·   RXDC: $calls/2 ($polls)"
                            } ?: ""
                            val scanDisplay = runAllState.passiveScanNetworksFound?.let { nets ->
                                val frames = runAllState.passiveScanFramesTotal ?: 0
                                "   ·   Scan: ${nets}n/${frames}f"
                            } ?: ""
                            val activeDisplay = runAllState.activeScanRespondersFound?.let { resps ->
                                val probes = runAllState.activeScanProbesSent ?: 0
                                val rx = runAllState.activeScanResponsesReceived ?: 0
                                "   ·   Active: ${resps}u (${probes}tx/${rx}r)"
                            } ?: ""
                            val authAssocDisplay = runAllState.openAssocAid?.let { aid ->
                                val authSt = runAllState.openAuthStatusCode ?: -1
                                val assocSt = runAllState.openAssocStatusCode ?: -1
                                "   ·   AuthAssoc: auth=$authSt,assoc=$assocSt,AID=$aid"
                            } ?: ""
                            val wpa2Display = runAllState.wpa2M3MicStatus?.let { mic ->
                                "   ·   WPA2: M3 MIC $mic"
                            } ?: if (runAllState.step15bStatus == StepRunStatus.SKIPPED) {
                                "   ·   Step 15b: SKIP (no passphrase)"
                            } else {
                                ""
                            }
                            val wpa2CompleteDisplay = runAllState.wpa2CompleteSummary?.let { s ->
                                "   ·   Step 15c: $s"
                            } ?: if (runAllState.step15cStatus == StepRunStatus.SKIPPED) {
                                "   ·   Step 15c: SKIP"
                            } else {
                                ""
                            }
                            val dhcpDisplay = runAllState.dhcpSummary?.let { s ->
                                "   ·   Step 16a: $s"
                            } ?: if (runAllState.step16aStatus == StepRunStatus.SKIPPED) {
                                "   ·   Step 16a: SKIP"
                            } else {
                                ""
                            }
                            val dhcpPingDisplay = runAllState.dhcpPingSummary?.let { s ->
                                "   ·   Step 16b+16c: $s"
                            } ?: if (runAllState.step16bcStatus == StepRunStatus.SKIPPED) {
                                "   ·   Step 16b+16c: SKIP"
                            } else {
                                ""
                            }
                            Text(
                                text = "MAC: $macDisplay   ·   BBP R0: $bbpDisplay$bbpInitDisplay$rfInitDisplay$calDisplay$rxdcDisplay$scanDisplay$activeDisplay$authAssocDisplay$wpa2Display$wpa2CompleteDisplay$dhcpDisplay$dhcpPingDisplay",
                                style = MaterialTheme.typography.labelMedium.copy(
                                    fontFamily = JetBrainsMonoFontFamily,
                                ),
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }

                        if (runAllState.failedStep != null && !runAllState.failedSummary5Lines.isNullOrBlank()) {
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = MaterialTheme.colorScheme.errorContainer,
                                border = BorderStroke(
                                    1.dp,
                                    MaterialTheme.colorScheme.error.copy(alpha = 0.5f),
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("run_all_failure_summary"),
                            ) {
                                Text(
                                    text = runAllState.failedSummary5Lines,
                                    style = MaterialTheme.typography.labelSmall.copy(
                                        fontFamily = JetBrainsMonoFontFamily,
                                    ),
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                    modifier = Modifier.padding(8.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
