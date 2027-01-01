package com.example

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.ui.UsbSwitcherScreen
import com.example.ui.theme.UsbSwitcherTheme
import com.example.usb.UsbSwitcherViewModel

class MainActivity : ComponentActivity() {

    private val viewModel: UsbSwitcherViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(0xFF0A111D.toInt()),
            navigationBarStyle = SystemBarStyle.dark(0xFF0A111D.toInt()),
        )
        viewModel.onUsbIntentReceived(intent)

        setContent {
            UsbSwitcherTheme(darkTheme = true) {
                val state by viewModel.uiState.collectAsStateWithLifecycle()
                UsbSwitcherScreen(
                    state = state,
                    onRetryStartupInit = viewModel::retryStartupInit,
                    onDismissStartupToHome = viewModel::dismissStartupToHome,
                    onRefreshDevices = { viewModel.refreshDevices(silent = false) },
                    onRetryDongleLookup = viewModel::retryOnlineUsbLookup,
                    onDeleteHistoryItem = viewModel::deleteDongleHistoryItem,
                    onClearHistory = viewModel::clearDongleHistory,
                    onRunAll = viewModel::runAllSteps,
                    onStartStandardSwitch = viewModel::startStandardSwitch,
                    onInspectMt7601u = viewModel::inspectMt7601uAndReadRegisters,
                    onSendCustomMessage = viewModel::sendCustomMessage,
                    onSendBotReset = viewModel::sendBotReset,
                    onToggleAlternateComposer = viewModel::toggleAlternateComposer,
                    onSelectPreset = viewModel::selectPreset,
                    onUpdateCustomHex = viewModel::updateCustomHexInput,
                    onUpdateSecondaryHex = viewModel::updateSecondaryHexInput,
                    onUpdateFirmwareUrl = viewModel::updateFirmwareUrl,
                    onResetFirmwareUrl = viewModel::resetFirmwareUrlToDefault,
                    onDownloadFirmware = viewModel::downloadFirmwareFromUrl,
                    onDeleteCachedFirmware = viewModel::deleteCachedFirmware,
                    onImportFirmwareFromUri = viewModel::importFirmwareFromUri,
                    onUpdateFirmwareChunkSize = viewModel::updateFirmwareChunkSize,
                    onSetUseUsbRequestUrb = viewModel::setUseUsbRequestUrb,
                    onSetSkipVendorReset = viewModel::setSkipVendorReset,
                    onUploadFirmware = viewModel::uploadFirmwareToMt7601u,
                    onTest0x8000Boundary = viewModel::test0x8000BoundaryDiagnostic,
                    onTestSplitAt0x8000 = viewModel::testSplitAt0x8000,
                    onCheckFirmwareRunning = viewModel::checkFirmwareRunningStatus,
                    onReadEepromMac = viewModel::readEepromAndMac,
                    onRunMcuCommandTest = viewModel::runMcuCommandTest,
                    onInitMac = viewModel::initMac,
                    onRunBbpWcidInit = viewModel::runBbpCheckAndWcidInit,
                    onRunBbpInit = viewModel::runBbpInit,
                    onRunRfInit = viewModel::runRfInit,
                    onRunCalibration = viewModel::runCalibration,
                    onRunRxdcCalibration = viewModel::runRxdcCalibration,
                    onRunPassiveScan = viewModel::runPassiveScan,
                    onRunActiveScan = viewModel::runActiveScan,
                    onRunOpenAuthAssoc = viewModel::runOpenAuthAssoc,
                    onUpdateTargetSsid = viewModel::updateTargetSsid,
                    onRunWpa2CryptoSelfTest = viewModel::runWpa2CryptoSelfTest,
                    onRunWpa2Handshake = viewModel::runWpa2Handshake,
                    onUpdateWpa2Passphrase = viewModel::updateWpa2Passphrase,
                    onRunWpa2Complete = viewModel::runWpa2Complete,
                    onUpdateWpa2RouterIp = viewModel::updateWpa2RouterIp,
                    onUpdateWpa2ClientIp = viewModel::updateWpa2ClientIp,
                    onRunDhcpDiscover = viewModel::runDhcpDiscover,
                    onRunDhcpPing = viewModel::runDhcpPing,
                    onConnectSession = viewModel::connectSession,
                    onDisconnectSession = viewModel::disconnectSession,
                    onStartVpn = viewModel::startVpn,
                    onStopVpn = viewModel::stopVpn,
                    onSetSavePassphraseEncrypted = viewModel::setSavePassphraseEncrypted,
                    onScanWifi = viewModel::scanWifiNetworks,
                    onOneTapReady = viewModel::oneTapReady,
                    onSelectScannedNetwork = viewModel::selectScannedNetwork,
                    onOpenPasswordPrompt = viewModel::openPasswordPromptForSelected,
                    onDismissPasswordPrompt = viewModel::dismissPasswordPrompt,
                    onSubmitPasswordPrompt = viewModel::submitPasswordPrompt,
                    onQuickConnectAll = viewModel::connectFullSequence,
                    onQuickDisconnectAll = viewModel::disconnectFullSequence,
                    onReportQuickConnectFailure = viewModel::reportQuickConnectFailure,
                    onClearLogs = viewModel::clearLogs,
                    onBuildCopySummaryLogs = viewModel::buildCopySummaryLogs,
                    onBuildEssentialLogs = viewModel::buildEssentialLogs,
                    onBuildLastLogs = { viewModel.buildPlainTextLogs(lastN = 40) },
                    onBuildPlainLogs = { viewModel.buildPlainTextLogs() },
                    onSaveLogsToUri = viewModel::saveLogsToUri,
                    onOpenUpdateDialog = viewModel::setUpdateDialogVisible,
                    onCheckUpdatesNow = { viewModel.checkForAppUpdates(manual = true) },
                    onSetAutoUpdate = viewModel::setAutoUpdateEnabled,
                    onMarkUpdateDownloadOpened = viewModel::markUpdateDownloadOpened,
                    onDownloadAndInstallUpdate = viewModel::downloadAndInstallUpdate,
                    onInstallDownloadedApk = viewModel::installDownloadedApk,
                    onOpenSystemInstaller = viewModel::openSystemInstallerForDownloadedApk,
                    onOpenUnknownSourcesSettings = viewModel::openUnknownSourcesSettings,
                    onDismissFailureReport = viewModel::dismissFailureReport,
                    onDismissExitNotice = viewModel::dismissExitNotice,
                    onRequestDriverStage1Probe = viewModel::requestUsbPermissionAndProbeDriver,
                    onSetKeepRunningInBackground = viewModel::setKeepRunningInBackground,
                    onSetFloatingSignalBubbleEnabled = viewModel::setFloatingSignalBubbleEnabled,
                    onSetFloatingBubbleSizeDp = viewModel::setFloatingBubbleSizeDp,
                    onSetFloatingBubbleStyle = viewModel::setFloatingBubbleStyle,
                    onSetFloatingBubbleVisibilityMode = viewModel::setFloatingBubbleVisibilityMode,
                    onSetFloatingBubbleShowSpeed = viewModel::setFloatingBubbleShowSpeed,
                    onSetFloatingBubbleSpeedMode = viewModel::setFloatingBubbleSpeedMode,
                    onSetFloatingBubbleSpeedTextSize = viewModel::setFloatingBubbleSpeedTextSize,
                    onRandomiseDongleMac = viewModel::randomiseDongleMac,
                    onRestoreOriginalDongleMac = viewModel::restoreOriginalDongleMac,
                    onSetChangeMacOnEveryConnect = viewModel::setChangeMacOnEveryConnect,
                    onSetWpsEnabled = viewModel::setWpsEnabled,
                    onToggleAppBlocked = viewModel::toggleAppBlocked,
                    onUnblockAllApps = viewModel::unblockAllApps,
                    onRefreshAppsTraffic = viewModel::refreshAppsTraffic,
                    onSetVpnRoutingMode = viewModel::setVpnRoutingMode,
                    onToggleAppVpnRouting = viewModel::setAppRoutedThroughDongle,
                    onResetVpnRouting = viewModel::resetVpnAppRouting,
                    onReconnectToApplyRouting = viewModel::reconnectToApplyVpnRouting,
                    onClearUpdateApkCache = viewModel::clearUpdateApkCache,
                    onDismissUpdateNotice = viewModel::dismissUpdateNotice,
                    onDismissUpdatedBanner = viewModel::dismissUpdatedBanner,
                    onRetryBringupOverlay = viewModel::retryBringupOverlay,
                    onDismissBringupOverlay = viewModel::dismissBringupOverlay,
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshInstallPermissionState()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        viewModel.onUsbIntentReceived(intent)
    }
}
